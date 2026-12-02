#!/usr/bin/env bash
# A06 evidence: one real-model report next to the SQL that produced its facts.
#
#   scripts/ai-sql-reconciliation.sh
#
# Creates a synthetic traffic shape (current window + a preceding equal window), asks the real model a
# question, then re-computes every number the report states with plain SQL and prints them side by side.
# Tokens and identifiers are never written to the output.
set -euo pipefail

BASE="${BASE:-http://localhost:8080}"
PG="${PG:-urlshortener-postgres}"
ALIAS="ai$(date +%s)"
QUESTION="${1:-这个短链最近的流量有什么变化？可能是什么原因？}"

sql() { docker exec "${PG}" psql -U urlshortener -d urlshortener -t -c "$1" | tr -d ' \n'; }

echo "### 真实模型报告与 SQL 对账"
echo "时间: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
echo

TOKEN=$(curl -s -X POST "${BASE}/api/v1/auth/register" -H 'Content-Type: application/json' \
  -d "{\"email\":\"${ALIAS}@example.com\",\"password\":\"password123\"}" \
  | sed -n 's/.*"accessToken":"\([^"]*\)".*/\1/p')
curl -s -o /dev/null -X POST "${BASE}/api/v1/urls" -H 'Content-Type: application/json' \
  -H "Authorization: Bearer ${TOKEN}" \
  -d "{\"longUrl\":\"https://example.com/${ALIAS}\",\"customAlias\":\"${ALIAS}\"}"

URL_ID=$(sql "select id from urls where short_code='${ALIAS}'")
echo "== 合成数据 =="
echo "  短码 ${ALIAS}（url_id=${URL_ID}）"
# 当前窗口 45 次访问（最近 1 小时），前一等长窗口 15 次（30 小时前）
docker exec "${PG}" psql -U urlshortener -d urlshortener -q -c "
insert into click_events (event_id, url_id, clicked_at, referrer)
select gen_random_uuid(), ${URL_ID}, now() - interval '60 minutes' + (g || ' seconds')::interval,
       case when g % 2 = 0 then 'https://twitter.com' else 'https://news.example.com' end
from generate_series(1, 45) g;
insert into click_events (event_id, url_id, clicked_at, referrer)
select gen_random_uuid(), ${URL_ID}, now() - interval '30 hours' + (g || ' minutes')::interval,
       'https://twitter.com'
from generate_series(1, 15) g;" >/dev/null
echo "  当前窗口注入 45 次访问，前一等长窗口注入 15 次"

echo
echo "== 模型报告（真实模型，原文）=="
echo "  question      : ${QUESTION}"
curl -s -X POST "${BASE}/api/ai/analysis" -H 'Content-Type: application/json' \
  -H "Authorization: Bearer ${TOKEN}" \
  -d "{\"shortKey\":\"${ALIAS}\",\"question\":\"${QUESTION}\"}" > report.json
python - <<'PY'
import json
d = json.load(open('report.json', encoding='utf-8'))
if 'model' not in d:
    print('ERROR:', json.dumps(d, ensure_ascii=False)[:400])
    raise SystemExit(1)
print('  status        :', d['status'])
print('  model         :', d['model']['provider'], '/', d['model']['modelId'], '/', d['model']['latencyMs'], 'ms')
print('  facts.pv      :', d['facts']['pv'])
print('  facts.baselinePv:', d['facts']['baselinePv'])
print('  facts.direction:', d['facts']['direction'], ' changeRatio:', d['facts']['changeRatio'])
print('  summary       :', d['summary'])
for i, f in enumerate(d['findings']):
    print(f"  finding[{i}]   : {f['text']}  <- {f['evidenceIds']}")
for l in d['limitations']:
    print('  limitation    :', l)
for e in d['evidence']:
    data = e['data']
    brief = {k: v for k, v in data.items() if k in ('totalPv', 'from', 'to', 'status', 'direction', 'threshold', 'baselineMinPv', 'known', 'lag')}
    print(f"  evidence {e['id']} ({e['kind']}): {brief}")
PY

echo
echo "== 同一组数字的 SQL 复核 =="
echo "  当前窗口 PV（[now-24h, now)）: $(sql "select count(*) from click_events where url_id=${URL_ID} and clicked_at >= now() - interval '24 hours' and clicked_at < now()")"
echo "  基线窗口 PV（[now-48h, now-24h)）: $(sql "select count(*) from click_events where url_id=${URL_ID} and clicked_at >= now() - interval '48 hours' and clicked_at < now() - interval '24 hours'")"
echo "  分桶总数（按小时求和应等于当前窗口 PV）: $(sql "select coalesce(sum(c),0) from (select count(*) c from click_events where url_id=${URL_ID} and clicked_at >= now() - interval '24 hours' and clicked_at < now() group by date_trunc('hour', clicked_at at time zone 'UTC')) s")"
echo "  非空小时桶数: $(sql "select count(*) from (select date_trunc('hour', clicked_at at time zone 'UTC') b, count(*) c from click_events where url_id=${URL_ID} and clicked_at >= now() - interval '24 hours' and clicked_at < now() group by 1) s")"
echo "  来源分布: $(sql "select string_agg(r || '=' || c, ', ' order by c desc) from (select coalesce(referrer,'(none)') r, count(*) c from click_events where url_id=${URL_ID} group by 1) s")"
echo "  links.click_count: $(sql "select click_count from urls where short_code='${ALIAS}'")  ← 本次事件是直接注入 SQL 的，未经过消费者，因此计数不由消费端维护；消费路径的计数正确性见 docs/evidence/kafka-exp-redelivery.txt"

echo
echo "== 结论 =="
echo "  服务端渲染的 facts 与上面的 SQL 应逐项相等；模型只负责叙述，不负责算数。"
rm -f report.json
