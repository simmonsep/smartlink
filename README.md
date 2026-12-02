# SmartLink

一个短链服务：把长 URL 换成短码，访问短码时 `302` 跳转，并把每次访问异步落库；在此之上提供 **MCP 只读工具**与**带证据引用的 AI 流量报告**。

重点不在"短链"这个业务，而在于把后端最容易出问题的几个点做成**可测量、可复现**的工程结论：缓存穿透与击穿、分布式限流、异步统计的一致性、AI 输出的可验证性。

```
GET /abc123 ──► 302 Location ──► 目标站点
     │
     └─► 访问事件 ──► 有界队列 ──► Kafka ──► 消费者 ──► PostgreSQL（统计）
```

## 主要能力

| 能力 | 实现 | 实测结果 |
| --- | --- | --- |
| 缓存穿透 | 布隆过滤器前置拦截 | 缺失短码的 DB 查询 88,916 → **0** 次 |
| 缓存击穿 | Redisson 单飞锁 + 锁内二次查缓存 | 30 并发冷突发回源 15 → **1** 次（波动 132.7% → 0%） |
| 分布式限流 | Bucket4j 令牌桶 / 原子 Lua 固定窗口（可切换） | 400 并发档 392 → **5,734 req/s**，P99 2,998 → 123 ms |
| 异步统计 | 有界队列 + Kafka + 唯一键幂等 + 提交后 ACK | 258 万次跳转：事件数 = 去重 id 数 = 累计计数，lag 0 |
| AI 报告 | 服务端算 `facts`/`evidence`，模型只写叙述并引用证据 id | 真实模型报告 PV 45 / 基线 15 与同窗 SQL 一致 |
| MCP | Streamable HTTP，3 个受权限约束的只读工具 | 归一化 401/403 负例覆盖 |

## 快速开始

需要 JDK 21 与 Docker。

```bash
./mvnw -B -DskipTests package
docker compose -f docker-compose.yml -f docker-compose.local.yml up -d
bash scripts/seed.sh      # 造一个带 60 次点击的样例链接
bash scripts/demo.sh      # 依次演示 201 / 302 / 404 / 410 / 429
```

打开 **http://localhost:8080/** 有一个单页演示台（注册 → 创建 → 点「打开」走真实 302 → 看统计），页面底部会逐条打印请求与状态码。

接口文档在 `/swagger-ui/index.html`，指标在 `/actuator/prometheus`。

## 目录

```
src/main/java/io/github/simmonsep/smartlink/
  controller/   跳转、创建、统计、鉴权
  service/      业务编排、缓存读取、窗口统计
  cache/        有界回源预算、per-code 锁
  bloom/        布隆过滤器
  ratelimit/    限流过滤器、令牌桶、原子 Lua 固定窗口
  event/        生产端有界队列、消费者、Kafka 配置
  ai/           模型网关、工具、报告契约
  mcp/          MCP 工具暴露
docs/           架构、演示、面试讲解、容量实验与证据
benchmarks/     压测脚本与结论（含云端原始数据）
```

## 测试

```bash
./mvnw -B verify
```

112 个用例、20 个测试类，其中 11 个用 Testcontainers 起真实 PostgreSQL / Redis / Kafka（含真实 Broker 的投递、重投去重、死信隔离）。

## 实验与证据

- `docs/capacity-cloud.md`：两台云主机、同 VPC 内网（RTT 0.32 ms）、JMeter 阶梯压测；含瓶颈定位过程（线程栈 + Redis 命令采样）与三条曲线
- `docs/evidence/`：故障注入、数据对账、SQL 执行计划、JFR、trace 等原始记录
- `benchmarks/RESULTS.md`：缓存三场景对照（每配置 3 轮，含开关生效断言）
- `benchmarks/cloud/`：云端压测原始样本（27 个 `.jtl.gz`）与 JMeter HTML 报告

> 三轮本地压测的逐次原始数据（约 500 MB）未随仓库发布，结论与复现方式都在 `benchmarks/RESULTS.md`。

## 设计取舍

- **统计是最终一致的**：跳转只入队、不等 Broker 确认，队列满则丢弃并计数。所以会**少记**（队列满、进程被杀、Broker 确认前退出），但不会**假记**（唯一键幂等 + 按实际插入行数累加）。
- **限流保留两种实现**：令牌桶平滑突发，固定窗口一次往返、边界会放行突发。默认仍是令牌桶，用配置切换。
- **AI 不保证结论正确**，只保证数值可验证、引用受约束：模型引用了服务端没下发的证据 id 就整份作废，但 `facts` 与 `evidence` 始终返回。
- **窗口聚合的函数索引只服务 HOUR 粒度**，DAY 粒度仍会排序。

## 许可

MIT，见 [LICENSE](LICENSE)。
