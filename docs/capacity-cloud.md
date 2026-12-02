# 云端容量实验报告（双机、云内网）

> 目标：在真实的两台云主机上，用同 VPC 的私有网络压测跳转路径，得到**可复现的容量曲线**，
> 找出真正的瓶颈并做有证据的优化。所有数字来自本轮实测，原始数据在 `benchmarks/cloud*/`。

---

## 1. 环境与拓扑

| 角色 | 配置 | 地址 | 说明 |
| --- | --- | --- | --- |
| 被测端 `smartlink-server` | 8 vCPU / 14 GiB / 40 GB，阿里云 u1 | 公网 <server-ip>，私有 <server-private-ip> | Ubuntu 24.04.5，Docker 29.10.1，Compose v5.8.1 |
| 发压端 `smartlink-load` | 4 vCPU / 7 GiB / 40 GB，阿里云 u1 | 公网 <load-ip>，私有 <load-private-ip> | Ubuntu 24.04.5，Docker 29.10.1，JDK 21（本轮安装） |
| 网络 | 同可用区 A，同 VPC | — | **ping RTT 0.32 ms**，跳转端到端 5.5 ms |

**端口暴露**：被测端只发布 `<server-private-ip>:8080`（私有地址）；PostgreSQL / Redis / Kafka **不发布任何端口**，
Jaeger 与 Prometheus 只绑 `127.0.0.1`。发压流量全部走私有 IP，公网不参与压测。

## 2. 部署方式（不碰本地环境）

- 用本地已构建的 jar + `Dockerfile.jar` 镜像，避免云端拉取 Maven 依赖；
- 独立的 `docker-compose.cloud.yml`：无 `build:`、独立 `.env`（随机生成的 DB 密码 / JWT / IP pepper）、
  独立数据卷，与本地 compose 完全隔离；
- 首次部署时遇到 Windows 检出的 **CRLF** 导致 `set -euo pipefail` 报错，服务端统一 `sed -i 's/\r$//'` 修正；
- 6 个容器全部 healthy，造数 60 次点击、PV 60、lag 0。

## 3. 工具选择

| 工具 | 状态 |
| --- | --- |
| **JMeter 5.6.3** | 官方源 `archive.apache.org` / `dlcdn` 在被测端不可达，改从**清华镜像**下载（87 MB），无 GUI 模式跑 `benchmarks/smartlink-redirect.jmx`，每档生成 HTML 报告 |
| `benchmarks/LoadRunner.java` | 用于交叉验证发压端上限（JDK 21 虚拟线程） |

**发压端自身上限（关键校准）**：

| 方式 | 结果 |
| --- | --- |
| LoadRunner，32 线程，打 `/actuator/health` | 6,502 req/s |
| JMeter，400 线程，打 `/actuator/health` | 6,668 req/s |
| JMeter **双进程** × 200 线程 | 6,495 req/s |

三种方式都停在 **6.5–6.7k req/s** → 发压端硬上限约 6.6k，超过这个数的结论不可用。

## 4. 发现：限流实现把跳转路径压成了 392 req/s

首轮全机制开启（跳转配额抬到 1e8/min 以允许测量），CAS 令牌桶实现下：

| 并发 | 吞吐 | p50 | p99 | app CPU |
| --- | --- | --- | --- | --- |
| 20 | 2,358 | 6 ms | 33 ms | 410% |
| 50 | 1,399 | 23 ms | 162 ms | 313% |
| 100 | 776 | 80 ms | 597 ms | 254% |
| 200 | 427 | 276 ms | 2338 ms | 223% |
| 400 | **392** | 852 ms | 2998 ms | 214% |

**吞吐随并发上升而下降**，这是退化不是饱和。定位过程：

1. 全部 302、0 错误，`lag` 恒为 0 → 不是错误也不是积压；
2. Redis 延迟 **0.09 ms**、CPU 26–82% → 不是 Redis 慢；
3. **SIGQUIT 线程栈**（150 并发时）：

```
197 / 202 个请求线程停在
  io.github.bucket4j.redis.lettuce.cas.LettuceBasedProxyManager.getFutureValue
  → AbstractCompareAndSwapBasedProxyManager.execute
  → CompletableFuture.get()   (WAITING, parking)
```

4. **MONITOR 统计**：每个跳转 **19.7 条 Redis 命令**（GET 7.9 / GETBIT 5.2 / EVAL 3.6 / HGET 1.5 …）。

**根因**：Bucket4j 8.19 的 Lettuce 集成**只提供 CAS（compare-and-swap）代理**，没有原子脚本版本。
每个请求都要「读桶状态 → 本地重算 → 写回」，所有请求抢同一个 per-IP 桶 key；并发一高，CAS 冲突变成**重试循环**，
线程阻塞在 `CompletableFuture.get()`，Redis 命令数和 CPU 一起飙升，吞吐反而下降。

## 5. 修复：可配置的原子 Lua 固定窗口（默认行为不变）

- 新增 `app.rate-limit.redirect-strategy`：`bucket4j`（默认，保持历史行为）或 `fixed-window`；
- `fixed-window` 复用已经在创建档使用的原子 Lua 计数器：**一次往返完成"自增 + 过期 + 判断"**，无冲突重试；
- 语义差异：令牌桶平滑突发，固定窗口在窗口边界重置。这是**有意的取舍**，因此做成开关而不是直接替换；
- 回归：`RateLimitConcurrencyTest` 在默认策略下仍通过（20 并发对配额 3 → 恰好放行 3）。

## 6. 容量曲线

### 6.1 修复后（8 vCPU，全机制开启）

> **先明确口径**：下表的 5,734 req/s 是**固定窗口策略下、在发压端上限（6.5–6.7k）约束下测到的吞吐下界**，
> 不是 8 核服务端的容量极限（5.7k 时应用只用了 4.2/8 核，没有任何一项资源打满）。
> 而"14.6 倍"特指**单 IP 热点桶、400 并发**这一档的 A/B 对照（`bucket4j` 392 → `fixed-window` 5,734），
> 不能推广成"任意并发下都提升 14.6 倍"——低并发档位（20 线程）的差距只有 1.58 倍。

| 并发 | 吞吐 | p50 | p95 | p99 | app CPU | Redis | PG | 响应码 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 20 | 3,726 | 4 ms | 10 ms | 15 ms | 465% | 38% | 37% | 全 302 |
| ↑ 20 线程档：CAS 2,358 → 固定窗口 3,726，仅 1.58 倍 | | | | | | | | |
| 50 | 5,231 | 8 ms | 16 ms | 23 ms | 414% | 42% | 46% | 全 302 |
| 100 | 5,569 | 16 ms | 30 ms | 40 ms | 421% | 40% | 48% | 全 302 |
| 200 | 5,727 | 32 ms | 56 ms | 75 ms | 416% | 39% | 52% | 全 302 |
| 400 | **5,734** | 65 ms | 99 ms | 123 ms | 427% | 40% | 51% | 全 302 |

**同一 400 并发档位下 392 → 5,734 req/s，提升 14.6 倍**；p50 从 852 ms 降到 65 ms。
（该档位是"单 IP 热点桶"的最坏情形：所有请求抢同一个限流 key。低并发档位差距更小，见上表。）

### 6.2 服务端真实拐点（应用限 2 核）

因为发压端只能到 6.6k，8 核服务端会先撞客户端。把应用容器限到 2 核后：

| 并发 | 吞吐 | p50 | p99 | app CPU |
| --- | --- | --- | --- | --- |
| 50 | 1,925 | 9 ms | 83 ms | 172% |
| 100 | 2,031 | 25 ms | 98 ms | 175% |
| 200 | 2,099 | 97 ms | 187 ms | 176% |
| 400 | **2,136** | 194 ms | 291 ms | 164%（峰值 203% = 打满 2 核） |

**拐点出现在 2.0 核用满处：2.1k req/s，约 1,070 req/s 每核**，p50 从 9 ms 涨到 194 ms。

### 6.3 怎么读这两条曲线

- **8 核曲线是"下界"**：5.7k 时 app 只用了 4.2/8 核、Redis 40%、PG 50%，没有任何一项打满，而发压端已到 6.5k 上限
  → 真实服务端容量 **≥ 5.7k**，本轮**测不到上限**。写简历时必须写成"≥5.7k / 下界"，不能写成"服务端容量 5.7k"；
- **2 核曲线是"拐点"**：CPU 打满、吞吐平坦、延迟线性上升，是教科书式饱和；
- **不要混用**：5.7k 不能说成"8 核的容量上限"，2.1k 也不能说成"系统的容量"。

## 7. 数据完整性（约 208 万次跳转）

```
click_events 行数            = 2,084,428
distinct event_id            = 2,084,428
sum(urls.click_count)        = 2,084,428
热链 click_count             = 2,084,428
消费者 lag                   = 0
缓存命中率                   = 100.0000%（miss = 0）
```

异步统计在 5.7k req/s 持续压测下**零重复、零丢失**，与跳转次数完全对齐。

## 8. 限流本身仍然生效（默认配额验证）

容量实验把跳转配额抬高了，因此单独验证默认配额（100/min）：

```
150 次连续请求 → 100 × 302 + 50 × 429
```

即**限流精确**，不是被关掉。修复只是让"计数"从 CAS 重试变成一次原子往返。

## 9. 证据索引（全部在仓库内，释放实例后不丢失）

| 证据 | 路径 |
| --- | --- |
| 22 档压测原始样本（gzip 的 JMeter jtl，27 个文件） | `benchmarks/cloud/results*/`、`benchmarks/cloud/diagnostics/` |
| 每档起止时间（用于和服务端采样对齐） | `benchmarks/cloud/results*/steps.csv` |
| JMeter HTML 报告（四档） | `benchmarks/cloud/results-fw/report-step*/index.html` |
| 服务端 2 秒粒度采样（CPU / Redis / PG / Kafka / lag / 缓存） | `benchmarks/cloud-server/results/metrics-*.csv` |
| 线程栈（150 并发，定位 CAS 阻塞） | `benchmarks/cloud/diagnostics/thread-dump-150concurrent.txt.gz` |
| Redis MONITOR（10 秒负载，证明每请求命令数） | `benchmarks/cloud/diagnostics/redis-monitor-10s-load.txt.gz` |
| 汇总表（每档 QPS/分位/资源） | `docs/evidence/capacity-cloud-summary.txt` |
| 数据一致性对账 | `docs/evidence/cloud-data-integrity.txt` |

## 9.1 本轮的回归补充

容量实验选的 `fixed-window` 策略需要自己的回归，本轮补齐（本地执行，不依赖云）：

| 测试 | 覆盖 |
| --- | --- |
| `FixedWindowRateLimiterTest`（5 例） | 40 并发对配额 5 只放行 5（原子性）、窗口过期后配额恢复、两个实例共享同一 Redis 时配额共享、不同 subject 互不影响、存储不可用时抛异常而不是放行 |
| `DbFallbackBudgetTest`（4 例） | 降级预算按秒放行、0 预算永不放行、下一秒恢复、暴露配置值 |

顺带修掉一个**既有 flaky 用例**：`RedisOutageTest` 原先靠"6 个请求里至少出现一次 503"断言降级可见性，
但降级预算按**自然秒**重置（2/秒），6 个请求跨了 3 秒 → 每个请求都被放行 → 永远等不到 503。
现在该用例把预算钉为 0（确定性断言全部 503），预算本身的算术由 `DbFallbackBudgetTest` 覆盖。

## 10. 复现命令

```bash
# 被测端（已部署好，见 docker-compose.cloud.yml）
docker compose -f docker-compose.cloud.yml up -d
bash scripts/seed.sh http://<server-private-ip>:8080

# 服务端采样（一个窗口）
bash scripts/cloud/sampler.sh 620 results/metrics.csv

# 发压端（另一个窗口）
DURATION=60 RAMPUP=5 JMX=benchmarks/smartlink-redirect.jmx LOADRUNNER=benchmarks/LoadRunner.java \
  bash scripts/capacity-driver.sh <server-private-ip> 8080 <短码> results-fw 20 50 100 200 400

# 找服务端拐点
docker update --cpus=2 urlshortener-app
# 复测后解除：docker compose -f docker-compose.cloud.yml up -d --force-recreate app

# 策略对照：.env 里 REDIRECT_STRATEGY=bucket4j|fixed-window，force-recreate 后重跑
```

## 11. 结论与边界

1. **瓶颈是限流实现，不是服务本身**：CAS 令牌桶在大并发下退化为重试循环，400 并发只剩 392 req/s；
   换成原子 Lua 后同条件 5,734 req/s（14.6 倍）。
2. **容量有明确拐点**：约 1,070 req/s 每核；2 核 2.1k、8 核实测 ≥5.7k（发压端限制）。
3. **统计链路在压测下没有丢数据**：208 万事件零重复。
4. **没测到的**：8 核的真实上限（发压端只有 6.6k）、多实例、Broker/DB 故障下的容量、
   长稳压测（>1 分钟）与内存稳定性。
5. **没做的事**：没有创建/升级/释放云资源；没有调用付费模型（容器内 `AI_MODE=offline`，无 Key）；
   没有把数据库/中间件/管理端口暴露到公网；没有改本地开发环境。
