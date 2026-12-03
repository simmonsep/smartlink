<div align="center">

<img src="docs/assets/hero.svg" alt="SmartLink：请求走同步跳转，事件走异步统计" width="100%">

**短链服务，但每一句结论都有实测数据。**

长 URL → 短码 → `302` 跳转 → 异步统计落库；在此之上提供 MCP 只读工具与带证据引用的 AI 流量报告。


![Java](https://img.shields.io/badge/Java-21-orange?style=flat-square)
![Spring Boot](https://img.shields.io/badge/Spring_Boot-4.1-6DB33F?style=flat-square)
![Tests](https://img.shields.io/badge/tests-112_passing-brightgreen?style=flat-square)
![Storage](https://img.shields.io/badge/PostgreSQL%20%7C%20Redis%20%7C%20Kafka-ready-4169E1?style=flat-square)
![Compose](https://img.shields.io/badge/docker_compose-one_command-2496ED?style=flat-square)
![License](https://img.shields.io/badge/license-MIT-blue?style=flat-square)

</div>

---

## 这个项目在证明什么

短链这个业务很小，但它刚好能装下后端最容易出问题的四件事。每一项都不是"实现了"，而是"测过了，数字在这"：

| | 结论 | 出处 |
| --- | --- | --- |
| **缓存** | 缺失短码的数据库查询 **88,916 → 0**；30 并发冷突发回源 **15 → 1**（波动 132.7% → 0%） | [RESULTS](benchmarks/RESULTS.md) |
| **限流** | 400 并发档从 **392 → 5,734 req/s**（14.6×），P99 **2,998 → 123 ms** | [容量报告](docs/capacity-cloud.md) |
| **一致性** | 258 万次跳转：事件行数 = 去重 `event_id` 数 = 累计计数 = **2,576,483**，消费积压 0 | [对账](docs/evidence/cloud-data-integrity.txt) |
| **AI** | 数值由服务端算，模型只写叙述并引用证据 id；引用非法则整份作废、**事实保留** | [AI 证据](docs/evidence/ai-report-with-sql.txt) |

## 架构

```mermaid
flowchart TD
    A["GET /abc123"] --> B["RedirectController"]
    B --> C["UrlResolver<br/>形状校验 → 布隆 → 缓存"]
    C -->|未命中| D["Redisson 单飞锁<br/>锁内二次查缓存"]
    D --> E[("PostgreSQL")]
    D --> F[("Redis 缓存回填")]
    C -->|命中| G["302 Location"]
    E --> G
    B -.异步，不阻塞跳转.-> H["有界队列<br/>满了丢弃并计数"]
    H --> I[("Kafka")]
    I --> J["ClickEventConsumer<br/>唯一键幂等 · 提交后 ACK"]
    J --> E
```

跳转只负责"尽快把人送走"，统计完全异步。这条边界决定了后面所有一致性设计。

## 实测曲线

两台云主机、同 VPC 内网（RTT 0.32 ms）、JMeter 阶梯加压，每档 60 秒。发压端自身上限 6.5–6.7k req/s，所以下图高位是**压力机的天花板**，不是服务端极限：

| 吞吐 | P99 延迟 |
| :---: | :---: |
| ![吞吐](docs/assets/chart-throughput.svg) | ![P99](docs/assets/chart-p99.svg) |

曲线里真正值得看的是**令牌桶为什么会越压越慢**：Bucket4j 的 Lettuce 集成只有 CAS 代理，所有请求抢同一个 per-IP 桶，冲突即重试。150 并发时的线程栈显示 **197/202 个请求线程**停在 `LettuceBasedProxyManager.getFutureValue`，Redis `MONITOR` 数出**每个跳转 19.7 条命令**。换成一次原子 Lua 之后，同档位 392 → 5,734 req/s。

把应用限到 2 核，才测到服务端真正的拐点（2,136 req/s，约 1,070 每核）。缓存两项保护的对照：

| 保护前 / 后 |
| :---: |
| ![缓存](docs/assets/chart-cache.svg) |

## 快速开始

需要 JDK 21 与 Docker。

```bash
./mvnw -B -DskipTests package
docker compose -f docker-compose.yml -f docker-compose.local.yml up -d
bash scripts/seed.sh      # 造一个带 60 次点击的样例链接
bash scripts/demo.sh      # 依次演示 201 / 302 / 404 / 410 / 429
```

打开 **http://localhost:8080/** 有一个单页演示台：注册 → 创建 → 点「打开」走真实 302 → 看统计柱状图，页面底部逐条打印请求与状态码。

| 入口 | 地址 |
| --- | --- |
| 演示台 | `/` |
| 接口文档 | `/swagger-ui/index.html` |
| 指标 | `/actuator/prometheus` |

## 主要机制

| 问题 | 做法 | 关键点 |
| --- | --- | --- |
| 缓存穿透 | 布隆过滤器前置 | "说没有一定没有，说有不一定有"；误判只多查一次库 |
| 缓存击穿 | Redisson per-code 单飞锁 | 锁内二次查缓存；等不到锁则降级直读、**不回填**（避免覆盖新值） |
| Redis 整体故障 | 有界回源预算（默认 300/秒） | 预算耗尽返回 `503`，不让缓存故障放大成数据库故障 |
| 分布式限流 | 令牌桶 / 原子 Lua 固定窗口（可切换） | 一次 `EVALSHA` 完成 `INCR + PEXPIRE + PTTL`，key 带窗口起点 |
| 异步统计 | 有界队列 + Kafka + 唯一键幂等 | 提交后 ACK；坏消息逐条隔离进 DLT，不连累同批合法数据 |
| AI 报告 | 服务端算 `facts`/`evidence` | 模型只写叙述、只引用证据 id；超时或非法输出都保留事实 |
| MCP | 3 个只读工具 + JWT | 与报告接口共享业务能力，但调用者是外部 Agent |

## 测试

```bash
./mvnw -B verify     # 112 tests, 0 failures
```

20 个测试类，其中 11 个用 Testcontainers 起真实 PostgreSQL / Redis / Kafka——包括真实 Broker 的投递、同 `event_id` 重投去重、毒消息逐条隔离。

## 目录

```
src/main/java/io/github/simmonsep/smartlink/
  controller/   跳转、创建、统计、鉴权
  service/      业务编排、缓存读取、窗口统计
  cache/        有界回源预算、per-code 锁
  bloom/        布隆过滤器
  ratelimit/    过滤器、令牌桶、原子 Lua 固定窗口
  event/        有界队列、消费者、Kafka 配置
  ai/           模型网关、工具、报告契约
  mcp/          MCP 工具暴露
docs/           架构、演示、容量实验、原始证据
benchmarks/     压测脚本与结论（含云端原始样本）
```

## 文档

| 文档 | 内容 |
| --- | --- |
| [architecture.md](docs/architecture.md) | 模块关系、数据口径、故障边界、关键取舍 |
| [capacity-cloud.md](docs/capacity-cloud.md) | 双机压测全过程：环境、瓶颈定位、三条曲线、边界 |
| [demo.md](docs/demo.md) | 逐个场景的复现步骤与真实输出 |
| [interview.md](docs/interview.md) | 每个机制为什么这么实现 |
| [docs/evidence/](docs/evidence/) | 故障实验、对账、执行计划、JFR、trace 原始记录 |
| [benchmarks/RESULTS.md](benchmarks/RESULTS.md) | 缓存三场景对照（每配置 3 轮，含开关生效断言） |
| [docs/assets/gen-figures.py](docs/assets/gen-figures.py) | 本页所有图表由脚本从实验数据生成，改数据重跑即可 |

> 三轮本地压测的逐次原始数据约 500 MB，未随仓库发布；结论与复现方式都在 RESULTS.md。

## 设计取舍

- **统计是最终一致的**：跳转只入队、不等 Broker 确认，队列满则丢弃并计数。会**少记**（队列满、进程被杀、Broker 确认前退出），但不会**假记**（唯一键 + 按实际插入行数累加）。
- **限流保留两种实现**：令牌桶平滑突发，固定窗口边界会放行突发。默认令牌桶，配置切换。
- **AI 不保证结论正确**，只保证数值可验证、引用受约束：模型引用未下发的证据 id 就整份作废，但 `facts` 与 `evidence` 始终返回。
- **窗口聚合的函数索引只服务 HOUR 粒度**，DAY 仍会排序。

## 许可

MIT，见 [LICENSE](LICENSE)。
