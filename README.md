<img src="docs/assets/demo.gif" alt="scripts/demo.sh 的终端输出：健康检查、注册、创建短链、跟随 302、404、410、配额 429、统计与 AI 报告" width="100%">

<sub>`scripts/demo.sh` 的真实输出：健康检查 → 注册 → 创建 → 302 → 404 → 410 → 配额 429 → 统计 → AI 报告</sub>

# SmartLink

短链服务。接收长 URL 并返回短码，访问短码返回 `302` 并记录一次访问；提供访问统计、MCP 只读工具和基于服务端统计事实的 AI 报告。

## Requirements

- JDK 21
- Docker 与 Docker Compose
- 4 GB 可用内存（应用、PostgreSQL、Redis、Kafka 同时运行）

## Getting started

```bash
./mvnw -B -DskipTests package
docker compose -f docker-compose.yml -f docker-compose.local.yml up -d
bash scripts/seed.sh
bash scripts/demo.sh
```

`seed.sh` 创建一条带 60 次访问的样例链接。`demo.sh` 依次请求健康检查、注册、创建、跳转、缺失短码、过期链接、配额、统计和 AI 报告。脚本可以重复运行：每次使用新的用户、别名和客户端 IP；第 7 步会等到下一个整分钟再打配额请求，`SKIP_QUOTA_WAIT=1` 可跳过等待。

启动后提供三个入口：

| 地址 | 内容 |
| --- | --- |
| `http://localhost:8080/` | 演示页：注册、创建链接、跳转、查看统计 |
| `http://localhost:8080/swagger-ui/index.html` | OpenAPI 文档 |
| `http://localhost:8080/actuator/prometheus` | Prometheus 指标 |

## Architecture

```mermaid
flowchart TD
    A["GET /abc123"] --> B["RedirectController"]
    B --> C["UrlResolver<br/>格式校验 → 布隆过滤器 → 缓存"]
    C -->|未命中| D["Redisson per-code 锁<br/>锁内再次读缓存"]
    D --> E[("PostgreSQL")]
    D --> F[("Redis")]
    C -->|命中| G["302 Location"]
    E --> G
    B -.异步.-> H["有界队列"]
    H --> I[("Kafka")]
    I --> J["ClickEventConsumer"]
    J --> E
```

请求路径在返回 `302` 之前结束。访问事件写入进程内队列后由后台线程发送到 Kafka，统计写入的延迟不影响跳转响应时间。

## Cache

读取顺序为短码格式校验、布隆过滤器、Redis、per-code 锁、PostgreSQL。缓存未命中时由 Redisson 锁决定哪个请求回源，取得锁后再次检查缓存；未取得锁的请求直接读数据库，且不回填缓存。删除操作使用同一把 per-code 锁覆盖数据库事务与缓存失效。

Redis 不可用时，回源读取受每秒预算限制；预算耗尽返回 `503`，避免缓存故障转移为数据库故障。

| 配置 | 默认值 | 说明 |
| --- | --- | --- |
| `app.cache.lock-wait` | `500ms` | 冷读等待锁的时间，超时后降级直读 |
| `app.cache.lock-lease` | `2s` | 锁租约，进程退出后由租约释放 |
| `app.cache.mutation-lock-wait` | `2s` | 删除等待锁的时间，超时返回错误 |
| `app.cache.db-fallback-budget-per-second` | `300` | Redis 不可用时的每秒回源上限 |
| `app.bloom.expected-insertions` | `200000` | 布隆过滤器容量 |
| `app.bloom.false-positive-rate` | `0.01` | 误判率，误判时多一次数据库查询 |

## Rate limiting

| 档位 | 配额 |
| --- | --- |
| 匿名创建 | 5 / 分钟 / IP |
| 已登录创建 | 30 / 分钟 / 用户 |
| 跳转 | 100 / 分钟 / IP |
| 登录 | 5 / 15 分钟 / IP |

跳转档有两种实现，由 `app.rate-limit.redirect-strategy` 选择：

- `bucket4j`：令牌桶，平滑突发，默认值。
- `fixed-window`：Redis 单个 Lua 脚本完成计数与过期，一次网络往返。窗口边界会放行突发。

创建档固定使用 Lua 固定窗口，保证配额在同一窗口内原子。

## Click events

跳转成功后写入进程内有界队列，后台线程按批发送。队列满时丢弃事件并累加丢弃计数，跳转仍返回 `302`。

消费端按批写入数据库：`INSERT ... ON CONFLICT (event_id) DO NOTHING` 处理重复投递，`urls.click_count` 按本批实际插入的行数累加，两步在同一事务内；事务提交后才提交位点。单条消息违反约束时单独送入死信主题，同批其余消息正常写入。

| 配置 | 默认值 | 说明 |
| --- | --- | --- |
| `app.event.topic` | `smartlink.url-clicks.v1` | 事件主题，死信主题为 `topic + ".DLT"` |
| `app.event.queue-capacity` | `20000` | 进程内队列长度 |
| `app.event.send-batch-size` | `200` | 单次发送批量 |

## AI reports

`POST /api/ai/analysis` 返回结构化报告。服务端先计算窗口统计与异常检测结果，生成 `facts` 与 `evidence`（带 `E1`、`E2` 等标识）；模型只接收问题与证据标识，输出叙述与引用。返回前校验结构：`summary` 非空、每条 `finding` 至少引用一个标识、所有引用必须由服务端产生。校验失败时 `status` 为 `INVALID_MODEL_OUTPUT`，叙述丢弃，`facts` 与 `evidence` 保留。

模型调用运行在独立线程，超时后取消并返回 `MODEL_TIMEOUT`；并发由信号量限制，超出时返回 `MODEL_UNAVAILABLE`。工具调用通过 `ToolCallingManager` 驱动，最多 4 轮。

## MCP server

`/mcp` 暴露三个只读工具：`get_short_link`、`get_traffic_stats`、`detect_traffic_anomaly`。客户端使用与 REST 相同的 JWT，非所有者请求返回 `403`。

## Configuration

| 环境变量 | 说明 |
| --- | --- |
| `DB_NAME` / `DB_USERNAME` / `DB_PASSWORD` | PostgreSQL 连接信息 |
| `JWT_SECRET` | 令牌签名密钥，至少 32 字节 |
| `IP_HASH_PEPPER` | 客户端 IP 哈希加盐 |
| `APP_BASE_URL` | 拼接短链时使用的对外地址 |
| `REDIRECT_STRATEGY` | `bucket4j` 或 `fixed-window` |
| `EVENT_TOPIC` | 事件主题 |
| `OTLP_TRACES_ENDPOINT` | OTLP 接收端，默认指向 Compose 内的 Jaeger |
| `AI_PROVIDER` | `none` 时使用离线脚本模型，不产生外部调用 |
| `DEEPSEEK_API_KEY` | 仅当 `AI_PROVIDER=deepseek` 时需要 |

## Benchmarks

两台云主机，同 VPC 私有网络（ping 0.32 ms），JMeter 阶梯加压，每档 60 秒，跳转配额调高至可测量档位，其余机制保持开启。发压端自身在 6.5–6.7k req/s 饱和，图中高位为压力机上限制，不代表服务端容量。

| 吞吐 | P99 |
| :---: | :---: |
| ![吞吐](docs/assets/chart-throughput.svg) | ![P99](docs/assets/chart-p99.svg) |

400 并发档位，两种限流实现的对照：

| 实现 | 吞吐 | P50 | P99 |
| --- | --- | --- | --- |
| `bucket4j`（令牌桶，CAS） | 392 req/s | 852 ms | 2,998 ms |
| `fixed-window`（Lua） | 5,734 req/s | 65 ms | 123 ms |

令牌桶在高并发下吞吐下降，原因是 Bucket4j 的 Lettuce 集成使用 compare-and-swap：所有请求读写同一个 per-IP 桶，冲突后重试。150 并发时的线程转储显示 202 个请求线程中有 197 个停在 `LettuceBasedProxyManager.getFutureValue`；Redis `MONITOR` 记录每个跳转约 19.7 条命令。改用原子 Lua 后，该档位吞吐提升 14.6 倍。

应用容器限制为 2 核时，吞吐在 2,136 req/s 饱和，P50 从 9 ms 升至 194 ms，P99 从 83 ms 升至 291 ms。

缓存两项保护的对照：

| 保护前 / 后 |
| :---: |
| ![缓存](docs/assets/chart-cache.svg) |

| 场景 | 基线 | 开启保护 |
| --- | --- | --- |
| 缺失短码，10 并发 30 秒 | 88,916 次数据库查询 | 0 |
| 热点冷突发，30 并发 2 秒 | 15 次回源（轮次波动 132.7%） | 1 次（波动 0%） |

完整数据见 [docs/capacity-cloud.md](docs/capacity-cloud.md) 与 [docs/evidence/](docs/evidence/)。

## Testing

```bash
./mvnw -B verify
```

112 个测试，20 个测试类，其中 11 个使用 Testcontainers 启动真实 PostgreSQL、Redis 与 Kafka。覆盖缓存一致性（含删除与冷读交错）、限流并发原子性、固定窗口的窗口过期与跨实例共享、真实 Broker 的重复投递与死信隔离、AI 输出校验的四类失败。

## Project layout

```
src/main/java/io/github/simmonsep/smartlink/
  ai/           模型网关、工具、报告契约
  bloom/        布隆过滤器
  cache/        回源预算、per-code 锁
  config/       安全、Redis、Kafka、限流配置
  controller/   跳转、创建、统计、鉴权
  event/        队列、消费者、Kafka 配置
  mcp/          MCP 工具
  ratelimit/    过滤器、令牌桶、固定窗口
  service/      业务编排、缓存读取、窗口统计
docs/
  assets/       README 图表与生成脚本
  evidence/     实验与对账的原始记录
benchmarks/     压测脚本、结论与云端样本
```

## Documentation

| 文档 | 内容 |
| --- | --- |
| [docs/architecture.md](docs/architecture.md) | 模块关系、数据口径、故障边界、设计取舍 |
| [docs/capacity-cloud.md](docs/capacity-cloud.md) | 容量实验的环境、定位过程与三条曲线 |
| [docs/demo.md](docs/demo.md) | 各场景的复现步骤与输出 |
| [docs/interview.md](docs/interview.md) | 各机制的实现说明 |
| [benchmarks/RESULTS.md](benchmarks/RESULTS.md) | 缓存三场景对照，每配置 3 轮 |
| [docs/evidence/](docs/evidence/) | 故障实验、对账、执行计划、JFR、trace |

三轮本地压测的逐次原始数据约 500 MB，未包含在仓库内，结论与复现方式见 `benchmarks/RESULTS.md`。

## License

MIT，见 [LICENSE](LICENSE)。
