# 面试材料：按实现讲清楚每个机制

每条给出「为什么这样做」「代码在哪」「怎么验证」。只写已实测的部分。

## 1. Base62 与短码生成

- 上游用 `urls_id_seq` 生成 id，再 Base62 编码。好处是无碰撞、无随机重试；代价是短码可被枚举。
- 本项目保留该策略，并新增：自定义别名分支走独立校验（保留字 422、重复 409），自动生成分支在插入前 `existsByShortCode` 预检，唯一索引兜底，`DataIntegrityViolationException` 再映射为 409。
- 代码：`util/Base62Encoder`、`service/ShortCodeGeneratorService`、`service/UrlService#createShortUrl`
- 验证：`Base62EncoderTest`、`UrlShortenerIntegrationTest#duplicateCustomAliasReturns409`

## 2. 缓存穿透：布隆过滤器

- 问题：不存在的短码每次都打到库。
- 做法：Redisson `RBloomFilter`，启动异步重建；**未就绪时全部穿透**，避免「重建期间存量短码被判 404」。
- 注册顺序：**先** `add` **再**提交数据库。注册失败 → 创建返回 503 并回滚，杜绝「已提交但被过滤器拦死」。
- 守护线程每 10 秒检查过滤器是否还在（Redis 被清空/驱逐），消失则置未就绪并重建。
- 代码：`bloom/ShortCodeBloomFilter#register`、`#mightContain`、`#verifyFilterStillPresent`
- 验证：`CacheConsistencyTest#bloomFilterBlocksUnknownCodeBeforeDatabase`（实体加载数为 0）、`#existingCodeStaysResolvableWhileBloomFilterRebuilds`

## 3. 缓存击穿：单飞锁

- 冷 key 并发回源：按短码 `RLock.tryLock(200ms, 2s)`，拿到锁后二次读缓存，再读库回填。
- 抢不到锁（等待超时）→ 受控读库但**不回填**，避免把并发写放大；这条路径打点 `urlshortener_cache_lock{result="timeout"}`。
- 代码：`cache/ShortCodeLockService`、`service/UrlResolver#resolveUnderLock`
- 验证：`CacheConsistencyTest#concurrentColdRequestsCollapseIntoOneDatabaseLoad`（8 并发，实体加载 ≤ 2）、`UrlResolverTest#lockTimeoutServesControlledReadWithoutFillingCache`

## 4. 过期一致性

- 缓存条目内带 `expiresAt`，命中后仍用**绝对时间**判定，TTL 只影响存储时长。
- TTL = `min(24h, 剩余有效期)`；已过期/已删除写入 1 秒 TTL，避免删除后被并发读回填。
- 代码：`service/UrlCacheService#computeTtl`、`service/UrlService#resolveLongUrl`
- 验证：`CacheConsistencyTest#staleCachedEntryWithPastExpiryNeverAnswers302`（手工写入过期条目 → 410）

## 5. Redis 故障：有界降级

- 上游问题（实测）：Lettuce 默认 60 秒命令超时，停掉 Redis 后跳转与创建**挂起**。
- 做法：缓存客户端 300 ms、Redisson 500 ms、Bucket4j 300 ms；读失败 → 每秒 N 次的库回源预算 → 预算耗尽返回 503，**绝不返回 404**。
- Redisson 与 Bucket4j 的 ProxyManager 都改成惰性初始化，Redis 不可用时应用仍能启动。
- 代码：`application.yml`（`spring.data.redis.timeout`）、`cache/DbFallbackBudget`、`service/UrlResolver#resolveWithBudget`、`config/RateLimitConfig`
- 验证：`RedisOutageTest`（pause Redis：只出现 302/503；恢复后回到 302）

## 6. Lua 原子限流

- 脚本：`INCR` + 首次 `PEXPIRE` + `PTTL`，一次往返返回计数与剩余 TTL。
- 键含窗口起点 `now / window * window`，所以「两次并发都认为是窗口首请求」的竞态不存在。
- 与令牌桶的差异：固定窗口在跨窗口瞬间允许最多 2 倍突发；登录/跳转保留令牌桶以平滑突发。
- 超限返回 429 + `Retry-After`（= 当前窗口剩余秒数）。
- 代码：`ratelimit/FixedWindowRateLimiter`、`ratelimit/RateLimitFilter#applyCreateLimit`
- 验证：`CacheConsistencyTest#createRateLimitReturnsRetryAfterHeader`、`UrlShortenerIntegrationTest#rateLimitExceededOnAnonymousCreateReturns429`

## 7. MQ 幂等与 ACK 边界

- 事件 `AccessEvent(eventId, urlId, occurredAt, referrer, userAgent, ipHash)`，`eventId` 是 UUID，全链路复用。
- 生产：有界队列（满则丢弃并计数）→ `KafkaTemplate.send`，跳转不等 ACK。
- 消费：批量 → `ON CONFLICT (event_id) DO NOTHING` → 按 `batchUpdate` 实际返回的 1/0 统计插入数 → 同事务内 `click_count += 插入数` → **先提交再 ack**。
- 崩溃语义：提交后、ack 前崩溃 → 重投 → 唯一约束去重，PV 不变。
- 故障：数据库不可用 → 固定退避重试且不推进位点（等效暂停，位点可恢复）；坏消息 → 转 DLT 成功后才确认。
- 代码：`event/QueueingAccessEventPublisher`、`event/ClickEventConsumer`、`event/KafkaConfig`
- 验证：`ClickEventPipelineTest`（重复投递仍 3 行、重投附新事件 → 4 行、坏消息转 DLT）

## 8. SQL 索引与执行计划

- `urls.short_code` 唯一索引；`click_events(event_id)` 唯一索引；`click_events(url_id, clicked_at)` 组合索引覆盖窗口查询。
- 窗口聚合按 `date_trunc('hour'|'day', clicked_at AT TIME ZONE 'UTC')` 分组，UTC 对齐与调用者时区无关。
- 零值补齐在应用侧完成，保证「总量 = 分桶之和」。
- 代码：`db/migration/*.sql`、`repository/ClickEventRepository#countBuckets`、`service/AnalyticsService#windowFor`

## 9. MCP 与 Tool Calling 的职责划分

- MCP：外部客户端通过 `POST /mcp` 使用三个只读工具，认证复用 JWT，授权复用同一套所有权检查（`service/AnalyticsService#requireAccessibleUrl`）。
- ChatClient：应用内分析请求，工具是**按请求构造**的 `AnalysisToolbox`，绑定短码/窗口/调用者；模型给错短码或越界时间会被服务端拒绝。
- 实现注记：Spring AI 2.0 把工具执行放进 `ToolCallingAdvisor`，手建的 `ChatClient` 不会自动执行工具（实测返回空内容），因此分析链路用 `ToolCallingManager` 显式驱动同一套 `@Tool` 注册与结果转换。
- 代码：`mcp/SmartLinkMcpTools`、`ai/AnalysisToolbox`、`ai/AnalysisService#callModel`

## 10. 结构化输出与事实校验

- 服务端先算事实（PV、基线、规则结论），把数字写进 `facts`，只把**证据 id** 交给模型。
- 模型输出 `summary/findings/limitations/evidenceIds`；服务端校验：摘要非空、引用 id 必须属于 E1–E4。
- 失败分类：`INSUFFICIENT_DATA`、`MODEL_UNAVAILABLE`、`MODEL_TIMEOUT`、`INVALID_MODEL_OUTPUT`，每种都保留已算出的事实。
- 代码：`ai/AnalysisService#validate`、`#failure`
- 验证：`AiAnalysisTest`（成功报告、空窗口 INSUFFICIENT_DATA、缺问题 400、未认证 401）

## 11. 一句话总结风险取舍

- 事件在 Broker 确认前进程退出会丢：用有界队列换跳转延迟，这条边界在报告里写明而不是假装不存在。
- 回源预算按秒计，极端突发会短暂 503：宁可可见地失败，也不把 Redis 故障放大成数据库故障。
- 布隆先写后提交：用一次可能的误判换掉「不可恢复的漏判」。
