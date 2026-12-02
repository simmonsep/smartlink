# SmartLink 架构与关键取舍

本文记录模块关系、依赖版本、数据口径、故障边界与实现取舍。验收命令与实测结果见 `docs/evidence/`。

## 1. 模块关系

单进程模块化单体，按包划分职责，共用一套统计与缓存基础设施。

| 包 | 职责 | 关键类 |
| --- | --- | --- |
| `controller` | HTTP 入口（创建、跳转、统计、鉴权） | `UrlController`、`RedirectController`、`AnalyticsController` |
| `service` | 业务编排 | `UrlService`、`UrlResolver`、`UrlCacheService`、`ShortCodeGeneratorService`、`ClickTrackingService` |
| `cache` | 缓存读写的失败语义、单飞锁、回源预算 | `UrlCacheService`、`ShortCodeLockService`、`DbFallbackBudget` |
| `bloom` | 短码布隆过滤器与重建 | `ShortCodeBloomFilter` |
| `ratelimit` | 分层限流 | `RateLimitFilter`、`FixedWindowRateLimiter`、`BucketResolver` |
| `repository` / `entity` | 持久化 | `UrlRepository`、`ClickEventRepository`、`Url`、`ClickEvent` |
| `security` | JWT 主体与过滤链 | `JwtService`、`JwtAuthenticationFilter` |
| `observability` | 新增指标 | `LinkMetrics` |
| `config` | Redis / Redisson / 限流 / 异步配置 | `RedissonConfig`、`RateLimitConfig`、`AsyncConfig` |

依赖方向单向：`controller → service → {cache, bloom, ratelimit, repository}`。`UrlResolver` 只依赖缓存、布隆、锁、预算与仓储，不依赖 `UrlService`，避免循环。

## 2. 依赖版本

| 组件 | 版本 | 说明 |
| --- | --- | --- |
| Java | 21 | 上游基线 |
| Spring Boot | 4.1.0 | 上游基线，`spring-boot-starter-*` 为 Boot 4 的模块化命名 |
| Spring Data JPA / Redis | Boot 管理 | Hibernate 7 |
| PostgreSQL | 16-alpine | `urls`、`users`、`click_events` |
| Flyway | Boot 管理 | `db/migration/V1..V3`，本项目按节点追加 |
| JJWT | 0.13.0 | JWT 签发与校验 |
| Bucket4j | 8.19.0（lettuce） | 登录 / 跳转令牌桶 |
| Redisson | 3.52.0 | 布隆过滤器、按短码分布式锁 |
| Micrometer / Prometheus | Boot 管理 | `/actuator/prometheus` |
| Testcontainers | 2.0.5 | 集成测试的 PG / Redis |

## 3. 数据口径

- 时间统一存 UTC（`TIMESTAMPTZ`），应用侧用 `Instant`；查询区间为 `[from, to)`。
- 统计计数来源随节点演进：M1 仍是 `click_events` 行数（异步写入），M2 改为 Kafka 消费后写入的去重事件行。
- `urls.click_count` 是上游接口字段，保留；它以增量方式维护，不作为统计口径的唯一来源。
- 短码由 `urls_id_seq` 生成并经 Base62 编码，长度随 id 增长；自定义别名走 `custom_alias` 分支，保留字与格式在 `ReservedShortCodes` / `CreateShortUrlRequest` 中校验。

## 4. 跳转链路与缓存

```
GET /{shortCode}
  ├─ 短码形状校验（长度、字符集）→ 不合法 404
  ├─ 布隆过滤器：ready 且判定"肯定不存在" → 404（不查库）
  ├─ Redis 读
  │    ├─ 命中 → 用条目内的绝对过期时间判定 → 302 / 410
  │    └─ 未命中 → 按短码加 Redisson 锁
  │           ├─ 拿到锁 → 二次读缓存 → 读库 → 回填 → 302
  │           └─ 等待超时 → 受控读库（不回填）→ 302 / 404 / 410
  └─ Redis 不可用 → 回源预算（每秒 N 次）→ 读库或 503
```

关键参数（`application.yml` → `app.*`）：

| 参数 | 默认值 | 含义 |
| --- | --- | --- |
| `app.cache.default-ttl` | 24h | 缓存 TTL 上限 |
| `app.cache.lock-wait` | 500ms | 单飞锁等待上限（实测拐点：200ms 时 30 路冷突发有 12 路等不到锁而回源，500ms 塌缩为 1 次，见 `docs/evidence/lock-wait-sweep.txt`） |
| `app.cache.lock-lease` | 2s | 锁自动释放上限（持有者异常时兜底） |
| `app.cache.db-fallback-budget-per-second` | 300 | Redis 不可用时的库回源预算 |
| `app.bloom.expected-insertions` | 200000 | 布隆容量 |
| `app.bloom.false-positive-rate` | 0.01 | 误判率 |
| `app.bloom.rebuild-on-startup` | true | 启动即回填 |

TTL 规则：`min(default-ttl, expiresAt - now)`；已过期或已删除的条目写入 1 秒 TTL，避免"删除后被并发读回填"的窗口。缓存命中后仍用条目内的 `expiresAt` 做绝对时间判定，因此过期不会因为 TTL 上限而被推迟。

### 布隆过滤器一致性

- 就绪契约：未就绪（首次启动、Redis 数据丢失、重建中）时所有查询穿透到数据库，存量短码始终可解析。
- 注册顺序：新短码**先**加入过滤器**再**提交数据库；注册失败则该创建请求返回 503（事务回滚），避免出现"已提交但被过滤器拦截"的短码。
- 误判：过滤器只用于否定判断，误判为正例时由数据库查询纠正。
- 丢失检测：后台守护线程每 10 秒检查过滤器是否仍存在；消失则置为未就绪并触发重建。
- 重建包含已过期与未激活的短码（它们仍需返回 410 / 404，不能被过滤器直接否定）。

## 5. 限流

| 层 | 机制 | 键 | 超限 | 存储故障 |
| --- | --- | --- | --- | --- |
| 创建（匿名） | Redis Lua 固定窗口 | `urlshortener:ratelimit:fixed-window:create:ip:<ip>:<窗口起点>` | 429 + `Retry-After` | 503 |
| 创建（登录） | Redis Lua 固定窗口 | `...:create:user:<id>:<窗口起点>` | 429 + `Retry-After` | 503 |
| 登录 | Bucket4j 令牌桶 | `urlshortener:ratelimit:login:ip:<ip>` | 429 | 503 |
| 跳转 | Bucket4j 令牌桶 | `urlshortener:ratelimit:redirect:ip:<ip>` | 429 | 先进入同一个回源预算，预算耗尽再 503 |

- 固定窗口的边界行为：窗口起点由 `now / window * window` 计算并写进键名，`INCR` 与 `PEXPIRE` 在同一个 Lua 脚本内完成，因此不存在"两次并发都认为是窗口第一次请求"的竞态。代价是跨窗口瞬间允许最多 2 倍限额的突发，这正是它与令牌桶的差异；创建接口选固定窗口是为了让配额可解释、可在文档中写成"每分钟 N 次"。
- 限流标签只含 tier 与结果，不含短码或 IP。

## 6. 故障边界

| 故障 | 跳转 | 创建 | 统计 |
| --- | --- | --- | --- |
| Redis 不可用 | 预算内读库返回 302，预算耗尽 503；不返回 404 | 503 | 不受影响 |
| PostgreSQL 不可用 | 503 | 503 | 503 |
| 布隆过滤器不可用 | 穿透到数据库 | 503（注册失败） | 不受影响 |
| 应用在 Broker 确认前退出 | — | — | 可能丢事件（M2 记录） |

实测：`RedisOutageTest` 中暂停 Redis 后，跳转只出现 302 与 503，未出现 404 / 500，恢复后自动回到 302。

## 7. 关键取舍

1. **两套 Redis 客户端**：缓存用 Spring Data Redis（Lettuce 连接池），锁与布隆用 Redisson。代价是两套连接与配置；收益是布隆、分布式锁不必自己实现，且缓存热路径不受 Redisson 影响。两者的超时都被压到 300–500ms，故障时一起快速失败。
2. **布隆先写后提交**：牺牲"注册成功但事务回滚"时的一次误判，换取"已提交却被拦截"这类不可恢复问题的消除。
3. **锁超时后仍读库**：比直接 503 更可用，代价是热点 key 的并发回源；因此这条路径不回填缓存，避免把并发写放大。
4. **回源预算按秒计**：实现简单、可解释；不做令牌桶平滑。极端突发下会短暂 503，这是有意的取舍。
5. **保留上游 `@Async` 点击写入至 M2**：先完成缓存与限流改造并留出可回滚的中间态，M2 再把写入路径整体换成 Kafka，避免两处同时改动导致口径无法对照。

## 8. 访问事件与统计口径

```
GET /{shortCode} → 302 已生成
   └─ AccessEvent(eventId, urlId, occurredAt, referrer, userAgent, ipHash)
        └─ 有界队列（满则丢弃并计数）
             └─ KafkaTemplate.send(topic, key=urlId)
                  └─ 批量消费：INSERT ... ON CONFLICT (event_id) DO NOTHING
                       └─ 按实际插入行数 UPDATE urls SET click_count = click_count + n
                            └─ 事务提交后 ack 位移
```

| 决策 | 理由 | 代价 |
| --- | --- | --- |
| 跳转只入队，不等 ACK | 跳转延迟不受 Broker 影响 | 进程在 ACK 前退出会丢事件（演示中明示） |
| `event_id` 唯一 + `ON CONFLICT DO NOTHING` | 至少一次投递下的幂等，重投不改 PV | 需要一次额外索引写 |
| 先提交后 ack | 提交后 ack 前崩溃 → 重投去重，结果一致 | 极端情况下会多消费一批 |
| 暂时故障无限退避重试（不推进位点） | 位点可恢复，等效暂停分区 | 积压期间 `integrity.lag` 会上升 |
| 坏消息转 DLT 成功后才 ack | 不静默丢弃 | DLT 不可用时整批阻塞 |

`urls.click_count` 保留为上游接口字段，按**本批实际插入的行数**增量更新，因此与事件表一致；统计接口的 PV 始终以事件表为准。

## 9. AI 与 MCP

| 关注点 | 实现 |
| --- | --- |
| 事实来源 | `AnalyticsService`（HTTP、MCP、AI 共用同一实现） |
| 证据 | 服务端生成 E1 窗口、E2 基线、E3 规则、E4 完整性；模型只能引用 id |
| 参数约束 | `AnalysisToolbox` 绑定短码/窗口/调用者，模型越界参数被 400 拒绝 |
| 并发与超时 | 信号量 `app.ai.max-concurrency`，总超时 `app.ai.timeout`，超时取消任务 |
| 失败契约 | `INSUFFICIENT_DATA` / `MODEL_UNAVAILABLE` / `MODEL_TIMEOUT` / `INVALID_MODEL_OUTPUT`，任何失败都保留 `facts` |
| 离线可测 | `app.ai.mode=offline` 注册脚本化 `ChatModel`，工具回路、结构化输出、证据校验全部走真实 Spring AI 组件 |
| MCP | `POST /mcp`（Streamable HTTP），三个只读工具，JWT 认证 + 所有权校验 |

实现注记（选项类型）：各厂商的 `ChatModel` 会把 `prompt.getOptions()` 强转成自己的选项类
（`DeepSeekChatModel` 就是 `(DeepSeekChatOptions) ...`），所以工具回调必须加在**模型自身的默认选项**上：
`model.getDefaultOptions().mutate().toolCallbacks(...)`，而不是构造通用的 `ToolCallingChatOptions`，
否则会在运行时抛 `ClassCastException` 并被归为 `MODEL_UNAVAILABLE`。

实现注记：Spring AI 2.0 将工具执行移到 `ToolCallingAdvisor`，只有自动配置的 `ChatClient` 才会注册它；
手工构建的客户端会把工具调用当作最终答案返回（实测内容为空）。分析链路因此用 `ToolCallingManager`
显式驱动工具回路，`@Tool` 注册、参数绑定与结果转换仍由 Spring AI 完成。

## 10. 链路追踪

一条跳转请求的 trace 结构（Jaeger 实测）：

```
http get /{shortCode}            server
├── secured request              internal
├── authorize request            internal
├── cache.url.get                internal   （UrlCacheService 手工埋点）
│   └── get                      client     （Lettuce 自动埋点，peer.service=Redis）
└── smartlink.url-clicks.v1 send producer   （KafkaTemplate observation）
        └── 同一 trace 延续到消费端：process span（消费侧 observation）
```

要点：

- **跨线程传递**：发送在独立线程完成，`QueueingAccessEventPublisher` 在入队时 `ContextSnapshot.captureAll()`，发送时 `snapshot.wrap(...)` 恢复上下文，否则生产 span 会开启一条新 trace。
- **跨 Broker 传递**：`KafkaTemplate` 与监听容器都要开启 observation（`setObservationEnabled(true)` + 注册 `ObservationRegistry`），trace 头随消息头传播。
- **不泄露业务值**：span 只带 `cache.name`、`peer.service` 这类低基数标签，短码、URL、令牌不进 span。
- **数据库读取**：`db.url.lookup` 手工 span 包裹仓储调用（未引入 `datasource-micrometer`，避免多一个代理层）。

### Boot 4 的两个坑（踩过并已修）

1. 追踪自动配置拆到了独立模块：只加 `micrometer-tracing-bridge-otel` 不会注册 `Tracer`，需要 `spring-boot-starter-opentelemetry`（含 `spring-boot-micrometer-tracing`、`-opentelemetry`、`spring-boot-opentelemetry`）。
2. OTLP 导出配置改命名空间：`management.otlp.tracing.endpoint`（Boot 3）→ `management.opentelemetry.tracing.export.otlp.endpoint`（Boot 4）。

## 11. 消息可靠性：实测语义与取舍

四个真实 Broker 实验（脚本 `scripts/kafka-experiments.sh`，输出见 `docs/evidence/kafka-exp-*.txt`）：

| 场景 | 实测结果 | 证据 |
| --- | --- | --- |
| 非法消息 | 解析失败 → 写 DLT → **DLT 写成功后才推进源位点**；计数 `events_consumed{result="dead_letter"}` +1 | `kafka-exp-dlt.txt` |
| 数据库不可用 | 位点**保留**（offset 9 / log-end 14 / lag 5），跳转仍 302（缓存命中），统计接口降级 **503**；数据库恢复后位点推进到 14、lag 0、PV 与 `click_count` 一致 | `kafka-exp-db-outage.txt` |
| Broker 不可用 | 跳转仍 302；发送在有界等待（`max.block.ms=2000`）后失败并计数，日志 `kafka send rejected`；恢复后 lag 回落 | `kafka-exp-broker.txt` |
| 提交后、ACK 前中断 | 强杀消费者后同一 `eventId` 被 Broker 重投：数据仍只有 1 行、`click_count` 不变，计数 `events_consumed{result="duplicate"}=1`，位点随后推进 | `kafka-exp-redelivery.txt` |

### 与原项目书的取舍

项目书要求"有限重试后暂停"。**当前实现是无限重试**：`DefaultErrorHandler` 配 `FixedBackOff(1000ms, MAX_VALUE)`，
监听线程在数据库故障期间持续重试且**不推进位点**。

- 为什么这样选：实验证明该策略在数据库恢复后能正确追平，位点从未跳过消息，因此不会丢数据；
  "暂停"需要额外的运维开关与恢复流程，而当前部署形态（单实例、无独立调度器）下手动恢复成本更高。
- 代价：故障期间消费线程被占住，该分区的处理停滞；`BacklogProbe` 会如实上报 lag，
  统计接口返回的 `integrity.lag` 因此能反映真实积压。
- **但无限重试只适用于暂时性故障**：永久性失败（例如事件里的 `url_id` 已不存在，触发外键约束）
  会把分区永久卡死——实测中毒消息所在分区 offset 停滞、后续消息永不消费。
  因此 `KafkaConfig` 把 `DataIntegrityViolationException`、`InvalidDataAccessApiUsageException`
  列为不可重试，直接进 DLT 并推进位点；这条分类是实验逼出来的，不是预防性设计
  （见 `docs/evidence/kafka-exp-poison.txt`）。
- 若要改成"有限重试后暂停"，改动点集中在 `KafkaConfig#accessEventListenerFactory`：
  把 `FixedBackOff` 的重试上限设为有限值并注册 `setSeekAfterError(true)` 的暂停策略，
  再补一个运维接口恢复消费。

### 仍然存在的丢失窗口

- **Broker 确认前的内存排队**：事件进入进程内的有界队列，尚未被 Broker 确认时进程退出，事件会丢失
  （实验三中 Broker 停止期间的 5 次访问即属此类，发送失败后被丢弃并计数）。
- **至少一次消费**：已被 Broker 确认、且位点仍在保留期内（默认 7 天）的消息，在消费者崩溃后会被重投；
  幂等由 `click_events.event_id` 唯一索引 + `ON CONFLICT DO NOTHING` 保证，
  `urls.click_count` 按**实际插入行数**增量更新，因此重投不会重复计数。


## 12. 多实例下的共享边界

两个实例共享 PostgreSQL、Redis、Kafka 时，**哪些状态是全局的**决定了多实例是否正确：

| 状态 | 存放位置 | 作用域 |
| --- | --- | --- |
| 布隆过滤器 | Redis 中的 Redisson `RBloomFilter`（`urlshortener:bloom:short-code`） | **全局**：任一实例创建的短码，另一实例立刻可解析；重建锁同样在 Redis，天然只会有一个实例重建 |
| 按码单飞锁 | Redis 中的 `RLock`（`urlshortener:lock:url:<code>`） | **全局**：跨实例的并发冷读只回源一次（实测 6 个并发请求 → 1 次数据库查询） |
| 限流桶 | Redis 中的 Bucket4j 远端桶 | **全局**：两个实例合计执行同一份额度（实测合计 5 次后 429） |
| 短码缓存 | Redis | **全局**：任一实例填充的条目对另一实例立即可见 |
| 消费位点 | Kafka 消费组 | **全局**：分区在实例间再均衡，实例下线后其分区在会话超时后转移，位点连续、lag 回落 |
| 布隆重建 | 每个实例各自从数据库重建 | 重建期间一律穿透，不会把存量短码判成不存在 |

实测见 `docs/evidence/multi-instance.txt`，脚本 `scripts/multi-instance.sh`。


## 13. 本轮收口：三个实测驱动的改动

### 13.1 毒消息隔离（不是整批丢进 DLT）

第一次修复只做了"把永久性失败判为不可重试"，但批量监听器一旦失败，Spring 的错误处理器会把**整批**记录
送进死信主题——合法的记录也跟着丢了。真正的修法是**逐条隔离**：先整批写；一旦撞到约束错误，
改为一条一条写、每条一个独立事务，只有真正出错的那条进死信主题，其余照常落库并计数。

- 单元回归：`permanentFailureIsIsolatedWithoutLosingTheValidRecordsOfTheBatch`
- 真实 Kafka 回归：`scripts/kafka-experiments.sh` 的 `poison-batch` 场景（三条同批消息，一条毒消息）
- 暂时性故障不能被当成永久性：`transientFailureLeavesTheBatchUnacknowledged` 断言异常上抛、位点不推进、不进死信

### 13.2 单飞锁等待预算：拐点在 500ms

四档对照（30 并发冷突发，`docs/evidence/lock-wait-sweep.txt`）：

| `lock-wait` | DB 回源 | 锁超时降级 | P95 | P99 |
| --- | --- | --- | --- | --- |
| 200 ms（原默认） | 13 | 12 | 102 ms | 494 ms |
| **500 ms（新默认）** | **1** | **0** | 108 ms | 502 ms |
| 1 s | 1 | 0 | 108 ms | 459 ms |
| 2 s | 1 | 0 | 109 ms | 503 ms |

200 ms 时有 12 个线程等不到锁而走了"受控回源"，保护基本失效；500 ms 起回源塌缩为 1 次且无降级，
继续加大没有额外收益，**所以默认值由 200 ms 改为 500 ms**。P95/P99 没有变化，说明多等一会儿并没有让
请求变慢——等不到锁的线程本来就要自己查库。

### 13.3 窗口聚合的函数索引

`V5__click_events_bucket_index.sql` 为 `(url_id, date_trunc('hour', clicked_at AT TIME ZONE 'UTC'))`
建了函数索引。改动前后同一条参数化查询（78 万行窗口）：

| | 计划 | 临时 I/O | 耗时 |
| --- | --- | --- | --- |
| 改前 | GroupAggregate → Sort（external merge） | **9.6 MB / 次** | ~260 ms |
| 改后 | Index Scan（顺序即分组顺序） | 0 | ~240 ms |

延迟只快了一点点，真正的收益是**每次查询不再溢写 9.6 MB 临时文件**——并发分析请求会把这段 I/O 放大。
代价是写入侧每事件约 +10 µs（批量插入 434 ms vs 226 ms），索引体积 5.8 MB。属于有取舍的优化，
详见 `docs/evidence/sql-analysis.txt`。

### 13.4 Profiling：没有值得改的 CPU 热点

JFR 录制（20 并发 / 60 s，2369 req/s）显示容器 CPU 仅 2.64%、GC 约占 2.7%，
应用侧最热的是**两次 Redis 往返**（读缓存 + 取限流桶），不是 CPU 计算。
把限流桶改成本地令牌会破坏"配额跨实例共享"的语义，因此没有改；
真正的优化方向（合并两次 Redis 往返）是下一轮的设计题。详见 `docs/evidence/jfr-profiling.txt`。
