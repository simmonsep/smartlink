# SmartLink 演示与复现

前置：Docker 运行中，仓库根目录执行。所有命令都在本机验证过，结果与 `docs/evidence/` 中记录一致。

## 0. 启动

```bash
docker compose up -d --build
docker compose ps                      # 四个容器 healthy
curl -s localhost:8080/actuator/health
```

## 0.5 用演示台点一遍（推荐）

浏览器打开 **http://localhost:8080/**：

1. 填邮箱密码 → 点「注册并登录」（令牌存在 localStorage）
2. 目标地址填 `https://example.com/hello`，别名留空 → 点「创建」
3. 点「在新标签打开」→ 浏览器地址跳到目标站点，这就是真实 302
4. 回到页面点「统计」→ 看到累计点击、24h 窗口 PV、按小时的时间桶、来源分布
5. 连点「打开」超过 100 次/分钟 → 页面日志里出现 **429**，这是限流在生效
6. 点「删除」→ 再访问该短码返回 **410**

页面下方的日志会逐条打印请求与响应码，可以对照 `docs/architecture.md` §3 的口径理解每个数字。

## 1. 创建与跳转

```bash
BASE=http://localhost:8080
TOKEN=$(curl -s -X POST $BASE/api/v1/auth/register -H 'Content-Type: application/json' \
  -d '{"email":"demo@example.com","password":"password123"}' | sed -n 's/.*"accessToken":"\([^"]*\)".*/\1/p')

curl -s -X POST $BASE/api/v1/urls -H 'Content-Type: application/json' -H "Authorization: Bearer $TOKEN" \
  -d '{"longUrl":"https://example.com/demo","customAlias":"demolink"}'

curl -s -o /dev/null -w '%{http_code}\n' $BASE/demolink        # 302
curl -s -o /dev/null -w '%{http_code}\n' $BASE/nosuchkey       # 404
```

过期链接（`expiresAt` 两秒后）：

```bash
EXPIRES=$(date -u -d '+2 seconds' +%Y-%m-%dT%H:%M:%SZ)
curl -s -X POST $BASE/api/v1/urls -H 'Content-Type: application/json' -H "Authorization: Bearer $TOKEN" \
  -d "{\"longUrl\":\"https://example.com/x\",\"customAlias\":\"expirelink\",\"expiresAt\":\"$EXPIRES\"}"
sleep 3 && curl -s -o /dev/null -w '%{http_code}\n' $BASE/expirelink   # 410
```

## 2. 造数与等待消费

```bash
for i in $(seq 1 60); do curl -s -o /dev/null -H 'Referer: https://twitter.com' $BASE/demolink; done
sleep 5   # 等批量消费者落库
```

## 3. 统计与数据库核对

```bash
curl -s "$BASE/api/v1/urls/demolink/analytics?from=2026-12-01T00:00:00Z&to=2026-12-02T00:00:00Z&granularity=HOUR" \
  -H "Authorization: Bearer $TOKEN" | python -m json.tool | head -30
```

用 SQL 核对同一个窗口（数字必须相等）：

```bash
docker exec -it urlshortener-postgres psql -U urlshortener -d urlshortener -c "
  select count(*) as pv
  from click_events ce join urls u on u.id = ce.url_id
  where u.short_code = 'demolink'
    and ce.clicked_at >= '2026-12-01T00:00:00Z' and ce.clicked_at < '2026-12-02T00:00:00Z';"
```

分桶核对：

```bash
docker exec -it urlshortener-postgres psql -U urlshortener -d urlshortener -c "
  select date_trunc('hour', clicked_at at time zone 'UTC') as bucket, count(*)
  from click_events ce join urls u on u.id = ce.url_id
  where u.short_code = 'demolink' group by 1 order by 1;"
```

## 4. 重复投递只计一次

```bash
docker exec -it urlshortener-postgres psql -U urlshortener -d urlshortener -c "
  select event_id, count(*) from click_events group by event_id having count(*) > 1;"   # 0 行
```

消费位点：

```bash
MSYS_NO_PATHCONV=1 docker exec urlshortener-kafka /opt/kafka/bin/kafka-consumer-groups.sh \
  --bootstrap-server localhost:9092 --describe --group smartlink-stats
```

`LAG` 为 0 表示已追平；统计接口的 `integrity.known=true` 与 `integrity.lag` 与此对应。

## 5. 限流

```bash
for i in $(seq 1 8); do
  curl -s -o /dev/null -w '%{http_code} ' -X POST $BASE/api/v1/urls \
    -H 'Content-Type: application/json' -H 'X-Forwarded-For: 203.0.113.9' \
    -d "{\"longUrl\":\"https://example.com/q$i\"}"
done; echo    # 前 5 个 201，之后 429
```

## 6. MCP（真实客户端）

```bash
curl -s -X POST $BASE/mcp -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -H 'Accept: application/json, text/event-stream' \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"curl","version":"1"}}}'

curl -s -X POST $BASE/mcp -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -H 'Accept: application/json, text/event-stream' \
  -d '{"jsonrpc":"2.0","id":2,"method":"tools/list"}'

curl -s -X POST $BASE/mcp -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -H 'Accept: application/json, text/event-stream' \
  -d '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"get_traffic_stats","arguments":{"shortCode":"demolink","granularity":"HOUR"}}}'
```

缺令牌返回 `401`，越权短码返回 MCP 工具错误，不返回业务数据。

## 7. AI 报告

```bash
curl -s -X POST $BASE/api/ai/analysis -H 'Content-Type: application/json' -H "Authorization: Bearer $TOKEN" \
  -d '{"shortKey":"demolink","question":"这个短链最近的流量有什么变化？"}'
```

默认使用离线脚本模型（`app.ai.mode=offline`），报告里 `model.provider=offline`、`limitations` 明确标注。
接真实模型时设置 `AI_MODE=openai`、`AI_PROVIDER=openai`、`OPENAI_API_KEY`，其余不变。

报告里的 `facts.pv` 与第 3 步 SQL 的 `pv` 必须相等；`evidence` 固定为 E1（窗口）、E2（基线）、E3（规则）、E4（完整性）。

## 8. 观测

```bash
docker compose --profile observability up -d
# Grafana http://localhost:3000 → SmartLink 仪表盘：跳转 QPS/延迟、缓存命中、布隆、限流、事件生产消费、AI 状态
# Jaeger  http://localhost:16686 → service=urlshortener

bash scripts/trace-check.sh    # 打印最近一条跳转 trace 的 span 结构
```

一条跳转 trace 期望包含：`http get /{shortCode}`（server）→ `cache.url.get`（internal）→ `get`（client，Redis）
→ `smartlink.url-clicks.v1 send`（producer），消费侧另有 `event.batch.persist`（consumer，同一 trace）。

分析请求另有一条 trace：`http post /api/ai/analysis`（server）→ 工具调用的统计查询。

## 9. Redis 故障降级（手动）

```bash
docker pause urlshortener-redis
for i in 1 2 3 4 5; do curl -s -o /dev/null -w '%{http_code} ' $BASE/demolink; done; echo   # 302 与 503，绝不出现 404/500
docker unpause urlshortener-redis
curl -s -o /dev/null -w '%{http_code}\n' $BASE/demolink                                       # 恢复 302
```

## 9.1 故障实验（真实 Broker）

```bash
bash scripts/kafka-experiments.sh        # 四个场景：DLT / 数据库中断 / Broker 中断 / 提交后 ACK 前强杀
```

原始输出在 `docs/evidence/kafka-exp-*.txt`。

## 10. 压测

```bash
jmeter -n -t benchmarks/smartlink-redirect.jmx -Jcode=demolink -Jthreads=50 -Jduration=60 \
       -l benchmarks/raw/redirect-50t.jtl -e -o benchmarks/raw/report-50t
```

基线用**真正的诊断开关**：`APP_BLOOM_ENABLED=false`、`APP_CACHE_SINGLE_FLIGHT_ENABLED=false`；
优化版为默认配置。脚本会同时记录采样区间内的数据库查询次数增量（`urlshortener_db_lookups_total`），
结论与执行计划见 `benchmarks/RESULTS.md` 与 `docs/evidence/explain-window.txt`。
