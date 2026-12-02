# A08 性能对照：三场景、开关验证、三轮中位数

## 工具与环境

- **压测器**：`benchmarks/LoadRunner.java`（JDK 21 虚拟线程 + `java.net.http`）。Apache JMeter 二进制在本机不可达
  （`dlcdn.apache.org` 被代理拒绝，GitHub Releases 只有源码），因此 **JMeter 未实跑**；`benchmarks/smartlink-redirect.jmx`
  保留为参考工作负载，输出 `.jtl` 与 JMeter CSV 列头一致，可导入 JMeter 生成报告器。
- **环境**：Windows 11 / 20C 8G，Docker Desktop，单机。PostgreSQL 16、Redis 7、Kafka 4 同机。
- **实例**：同一镜像起两个容器，除开关外完全一致：

| 实例 | 开关 |
| --- | --- |
| baseline | `APP_BLOOM_ENABLED=false`、`APP_CACHE_SINGLE_FLIGHT_ENABLED=false` |
| optimized | 默认配置（布隆启用、单飞锁启用，`lock-wait=500ms`） |

- **共同条件**：跳转限流统一抬到 `APP_RATELIMIT_REDIRECT_CAPACITY=10000000`；每轮前清空 `urlshortener:ratelimit:*`；
  同一短码、同一数据、同一请求脚本；**预热 10 秒由脚本单独完成**（不计入计数窗口，否则缓存命中率会超过 100%）。
- **轮次**：每个配置跑 **3 轮**，报告**中位数**与**轮次波动**；每轮的原始数据独立保存在
  `benchmarks/raw/<run id>/`，脚本**不会覆盖**历史结果。
- **开关必须生效**：脚本在每轮结束时断言"基线没有布隆拦截、优化版有"、"基线确实查库、优化版不查库"，
  断言不通过即以非零状态退出。

> 早期版本用 `APP_CACHE_LOCK_WAIT=0ms` 当基线，但那只让锁立即超时，仍会**尝试**加锁并走"受控回源"，不是真正的无锁基线。
> 现在基线用两个**真正的诊断开关**（`app.bloom.enabled`、`app.cache.single-flight-enabled`），并由断言验证开关生效。

## 计数口径

每轮在采样区间前后各读一次实例的 `/actuator/prometheus`，取增量，与采样窗口对齐：

- `urlshortener_db_lookups_total{result="found"|"not_found"}` —— 在 `UrlResolver#loadFromDatabase` 里、真正调用仓储的位置自增，等价于实际 SQL 执行次数；
- `urlshortener_cache_requests_total{result="miss"|"hit"|"lock_timeout_db"}` —— 缓存未命中、命中、锁等待超时降级；
- `urlshortener_bloom_lookups_total{result="blocked"}` —— 布隆拦截；
- `urlshortener_events_lag` —— 消费积压（gauge，读取 broker 失败时为 -1）。

## 场景一：不存在的短码（布隆是否挡住数据库）

请求 `/zzzznotexist`，两侧都应答 `404`。

| 配置 | 并发 | 完成请求（中位数） | QPS | P50 | P95 | P99 | 错误 | **DB 查询** | 布隆拦截 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| baseline | 10 | 88,916 | 2961.8 | 3 ms | 7 ms | 10 ms | 0 | **88,916** | 0 |
| optimized | 10 | 86,879 | 2895.1 | 3 ms | 7 ms | 10 ms | 0 | **0** | 97,812 |
| baseline | 20 | 75,160 | — | — | — | — | 0 | **75,160** | 0 |
| optimized | 20 | 64,869 | — | — | — | — | 0 | **0** | 79,661 |

**结论**：同一个"不存在的短码"场景，基线把**每一次**请求都变成一次 SQL（88,916 次查询对应 88,916 个请求），
优化版**一次都没查库**，布隆在 broker 侧拦下 97,812 次。延迟分布两边一致（3/7/10 ms），
因为瓶颈在请求路径的固定开销上，不在数据库上——这也说明**布隆的价值是保护数据库，不是提升延迟**。

## 场景二：热点短码缓存失效后重建（单飞锁是否合并回源）

缓存被清空后用 **30 并发、2 s** 的小突发制造冷启动，两侧都应答 `302`。每配置 3 轮。

| 配置 | DB 回源（中位数） | 轮次波动 | 缓存命中率 | QPS | P95 | P99 |
| --- | --- | --- | --- | --- | --- | --- |
| baseline（无锁） | **15** | **132.7 %** | 0.9936 | 286.3 | 697 ms | 725 ms |
| optimized（单飞锁 500 ms） | **1** | **0 %** | 0.9996 | 477.7 | 164 ms | 593 ms |

**结论**：单飞锁把冷突发的回源次数从 **15 压到 1**，而且是**确定的 1**（轮次波动 0%）。
基线的数字之所以波动大（132.7%），是因为它取决于"第一个缓存写入落地前有多少线程冲进数据库"——
这正是没有单飞锁时的真实形态：保护力度不可预测。

## 场景三：正常热缓存（回归保护）

同一已预热短码，10 并发 20 s，每配置 3 轮。

| 配置 | DB 回源 | 缓存命中率 | 消费积压 | 错误率 |
| --- | --- | --- | --- | --- |
| baseline | 0 | 1.0000 | 0 | 0 |
| optimized | 0 | 1.0000 | 0 | 0 |

**结论**：热路径下两侧都不回源、命中率 100%、积压为 0——布隆与单飞锁**没有给正常路径增加任何开销**。

## 执行计划

`docs/evidence/explain-window.txt`（`EXPLAIN (ANALYZE, BUFFERS)`）：

| 数据量 | 计划 | 实际耗时 |
| --- | --- | --- |
| 窗口内 782,355 行（压测热点码） | `Index Only Scan` + `GroupAggregate`，排序落盘 9 MB | **266 ms** |
| 窗口内 43 行（普通码） | 同上，无落盘 | **0.1 ms** |

索引 `idx_click_events_url_id_clicked_at` 被命中，没有全表扫描。**但**窗口聚合的成本与窗口内事件数线性相关：
单码 24 h 内 78 万事件时已达 266 ms 并溢写磁盘。这是本设计的已知上限——真实规模下需要按小时预聚合
（`click_events_hourly` 之类），本轮不在范围内，记录在案。

## 边界（不当作结论）

- **单机**：10 并发即触及压测机自身的并发上限（3 ms RTT 下理论上限约 3300 req/s），所以本报告不提供"服务端容量曲线"。
- **未跑 JMeter**：如上，工具不可达，已标注实际工具。
- **热缓存场景样本**：20 s 短轮次，仅用于回归对照，不适合作容量结论。
- **50 并发**：历史上一轮 50 并发把 Docker Desktop 打崩，本轮统一用 10/20/30，未复现该风险。

## 复现

```bash
./mvnw -B -DskipTests package
docker compose -f docker-compose.yml -f docker-compose.local.yml up -d --build
bash scripts/seed.sh                    # 造出 smartdemo

# 三场景 × 3 轮，原始数据写入 benchmarks/raw/<run id>/
ROUNDS=3 RUN_ID=final-sweep2 bash scripts/bench.sh

# 锁等待调参对照
OPT_LOCK_WAIT=200ms OPT_LABEL=optimized-lock200ms SCENARIOS=hot-rebuild ROUNDS=3 \
  RUN_ID=lock-200ms bash scripts/bench.sh
```

脚本在断言不通过时以非零状态退出，可直接用于 CI；`benchmarks/raw/<run id>/*.summary` 是每轮的中位数与波动。
