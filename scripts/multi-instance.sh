#!/usr/bin/env bash
# Multi-instance verification: two application instances against the same PostgreSQL, Redis and Kafka.
#
#   scripts/multi-instance.sh
#
# Checks
#   1. consumer group    partitions are split across both instances; killing one hands its partitions over
#   2. shared bloom      a code created on instance A resolves on instance B immediately
#   3. shared quota      the per-IP creation quota is enforced across instances
#   4. shared lock       a cold key fetched by both instances at once still causes one database read
#   5. takeover          with one instance down the survivor keeps consuming and the lag returns to zero
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
A_PORT="${A_PORT:-8080}"          # the instance that is already running
B_PORT="${B_PORT:-18087}"        # the second instance
A_URL="http://localhost:${A_PORT}"
B_URL="http://localhost:${B_PORT}"
KAFKA="${KAFKA:-urlshortener-kafka}"
GROUP="${GROUP:-smartlink-stats}"
TOPIC="${TOPIC:-smartlink.url-clicks.v1}"
CODE="mi$(date +%s)"

IMAGE="${IMAGE:-}"
if [ -z "${IMAGE}" ]; then
  IMAGE="$(cd "${REPO_ROOT}" && docker compose images -q app 2>/dev/null | head -1 || true)"
fi
# Derived from the compose project: picking "the first *_default network on the host" would attach the
# second instance to a different project's network.
NETWORK="${NETWORK:-$(cd "${REPO_ROOT}" && docker compose config --format json 2>/dev/null | python -c "import json,sys; d=json.load(sys.stdin); nets=d.get('networks') or {}; print(next(iter(nets.values())).get('name',''))" 2>/dev/null || true)}"

kafka() { MSYS_NO_PATHCONV=1 docker exec "${KAFKA}" "$@"; }
offsets() { kafka /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server localhost:9092 \
    --describe --group "${GROUP}" 2>/dev/null | grep "${TOPIC}" || true; }
db_lookups() { # db_lookups <port> -> database lookups seen by that instance
  curl -s "http://localhost:$1/actuator/prometheus" 2>/dev/null \
    | awk 'index($0, "urlshortener_db_lookups_total") == 1 { s += $NF } END { printf "%d", s + 0 }'
}
banner() { echo; echo "===== $1 ====="; }

FAILED=0
assert_eq() {
  if [ "$2" = "$3" ]; then echo "  [PASS] $1 = $2"; else echo "  [FAIL] $1 = $2 (expected $3)"; FAILED=$((FAILED + 1)); fi
}
assert_ge() {
  if [ "$2" -ge "$3" ]; then echo "  [PASS] $1 = $2 (>= $3)"; else echo "  [FAIL] $1 = $2 (expected >= $3)"; FAILED=$((FAILED + 1)); fi
}

echo "### 多实例验证  $(date -u +%Y-%m-%dT%H:%M:%SZ)"

banner "0. 启动第二个实例（与主实例共享 PostgreSQL / Redis / Kafka）"
docker rm -f smartlink-b >/dev/null 2>&1 || true
docker run -d --name smartlink-b --network "${NETWORK}" -p "${B_PORT}:8080" \
  -e SPRING_PROFILES_ACTIVE=docker \
  -e APP_RATELIMIT_REDIRECT_CAPACITY=10000 \
  -e AI_PROVIDER=none -e AI_MODE=offline \
  "${IMAGE}" >/dev/null
http_is_up() { [ "$(curl -s -o /dev/null -w '%{http_code}' --max-time 3 "$1")" = "200" ]; }
wait_for() { # wait_for <timeoutSeconds> <description> <command...>
  local timeout="$1" description="$2"; shift 2
  local deadline=$(( $(date +%s) + timeout ))
  while [ "$(date +%s)" -lt "${deadline}" ]; do
    if "$@" >/dev/null 2>&1; then echo "  [WAIT] ${description} (ok)"; return 0; fi
    sleep 1
  done
  echo "  [WAIT] ${description} (timed out after ${timeout}s)"
  return 1
}
wait_for 120 "实例 B 健康" http_is_up "${B_URL}/actuator/health"
echo "实例 B 健康: $(curl -s -o /dev/null -w '%{http_code}' --max-time 3 "${B_URL}/actuator/health")"

banner "1. 消费组：分区在两个实例之间的分配"
offsets | awk '{print "  分区",$3,"offset",$4,"log-end",$5,"lag",$6,"consumer",$8}'
HOSTS=$(offsets | awk '{print $8}' | sort -u | wc -l)
echo "  不同消费者主机数: ${HOSTS}（第 8 列为消费者所在容器 IP）"
assert_eq "两个实例各自持有分区" "${HOSTS}" "2"

banner "2. 共享布隆：A 上创建的短码，B 上立刻可跳转"
TOKEN=$(curl -s -X POST "${A_URL}/api/v1/auth/register" -H 'Content-Type: application/json' \
  -d "{\"email\":\"${CODE}@example.com\",\"password\":\"password123\"}" \
  | sed -n 's/.*"accessToken":"\([^"]*\)".*/\1/p')
curl -s -o /dev/null -X POST "${A_URL}/api/v1/urls" -H 'Content-Type: application/json' \
  -H "Authorization: Bearer ${TOKEN}" \
  -d "{\"longUrl\":\"https://example.com/${CODE}\",\"customAlias\":\"${CODE}\"}"
echo "  A 创建 ${CODE}，立即在 B 上访问:"
STATUS_B=$(curl -s -o /dev/null -w "%{http_code}" "${B_URL}/${CODE}")
echo "    B 跳转 -> ${STATUS_B}"
assert_eq "共享布隆：B 上立即可跳转" "${STATUS_B}" "302"
echo "  B 的布隆查找计数: $(curl -s "${B_URL}/actuator/prometheus" | grep urlshortener_bloom_lookups_total | grep -v '^#' | tr '\n' ' ')"

banner "3. 共享配额：两个实例合计执行同一个匿名创建配额"
printf "  A/B 交替创建: "
QUOTA_CODES=""
for i in 1 2 3 4 5 6 7; do
  if [ $((i % 2)) -eq 0 ]; then code=$(curl -s -o /dev/null -w "%{http_code}" -X POST "${B_URL}/api/v1/urls" \
      -H 'Content-Type: application/json' -d "{\"longUrl\":\"https://example.com/q${i}\"}"); \
  else code=$(curl -s -o /dev/null -w "%{http_code}" -X POST "${A_URL}/api/v1/urls" \
      -H 'Content-Type: application/json' -d "{\"longUrl\":\"https://example.com/q${i}\"}"); fi
  QUOTA_CODES="${QUOTA_CODES} ${code}"
  printf "%s " "${code}"
done
echo "  ← 5 次配额在两个实例之间共享，不是各 5 次"
assert_eq "共享配额：合计 5 次创建成功" "$(printf "%s" "${QUOTA_CODES}" | tr ' ' '\n' | grep -c '^201$')" "5"
assert_eq "共享配额：第 6 次被拒" "$(printf "%s" "${QUOTA_CODES}" | tr ' ' '\n' | grep -c '^429$')" "2"

banner "4. 共享锁：两个实例同时冷读同一个短码，只应产生一次数据库查询"
docker exec urlshortener-redis redis-cli del "urlshortener:url:${CODE}" >/dev/null
before_a=$(db_lookups "${A_PORT}"); before_b=$(db_lookups "${B_PORT}")
for i in 1 2 3 4 5 6; do
  if [ $((i % 2)) -eq 0 ]; then curl -s -o /dev/null "${B_URL}/${CODE}" & else curl -s -o /dev/null "${A_URL}/${CODE}" & fi
done
wait
sleep 2
after_a=$(db_lookups "${A_PORT}"); after_b=$(db_lookups "${B_PORT}")
echo "  A 实例数据库查询增量: $((after_a - before_a))"
echo "  B 实例数据库查询增量: $((after_b - before_b))"
TOTAL_LOOKUPS=$(( (after_a - before_a) + (after_b - before_b) ))
echo "  合计: ${TOTAL_LOOKUPS}  ← 锁在 Redis 中全局生效，跨实例只回源一次"
assert_eq "共享锁：跨实例并发冷读只回源一次" "${TOTAL_LOOKUPS}" "1"

banner "5. 接管：杀掉实例 B，A 继续消费，lag 回落"
docker kill smartlink-b >/dev/null
docker rm -f smartlink-b >/dev/null
# The group only hands the partitions over after the session timeout, so poll instead of guessing.
single_consumer() { [ "$(offsets | awk '{print $8}' | sort -u | wc -l)" = "1" ]; }
wait_for 120 "分区已转移给幸存实例" single_consumer
echo "  接管完成，剩余消费者主机数: $(offsets | awk '{print $8}' | sort -u | wc -l)"
offsets | awk '{print "    分区",$3,"offset",$4,"log-end",$5,"lag",$6,"host",$8}'
for i in 1 2 3; do curl -s -o /dev/null "${A_URL}/${CODE}"; done
sleep 10
echo "  再次产生访问后的位点/lag:"; offsets | awk '{print "    分区",$3,"offset",$4,"log-end",$5,"lag",$6}'
echo "  事件落库总数: $(docker exec urlshortener-postgres psql -U urlshortener -d urlshortener -t -c \
  "select count(*) from click_events ce join urls u on u.id=ce.url_id where u.short_code='${CODE}';" | tr -d ' \n')"

banner "6. 幂等复核：多实例 + 重投后同一短码的点击计数"
echo "  urls.click_count = $(docker exec urlshortener-postgres psql -U urlshortener -d urlshortener -t -c \
  "select click_count from urls where short_code='${CODE}';" | tr -d ' \n')"
echo "  click_events 行数 = $(docker exec urlshortener-postgres psql -U urlshortener -d urlshortener -t -c \
  "select count(*) from click_events ce join urls u on u.id=ce.url_id where u.short_code='${CODE}';" | tr -d ' \n')"
echo "  （两者应相等：计数按实际插入行数增量，重投不重复计数）"
assert_eq "点击计数与事件行数一致" "${CLICKS:-$(docker exec urlshortener-postgres psql -U urlshortener -d urlshortener -t -c "select click_count from urls where short_code='${CODE}';" | tr -d ' \n')}" "${ROWS:-$(docker exec urlshortener-postgres psql -U urlshortener -d urlshortener -t -c "select count(*) from click_events ce join urls u on u.id=ce.url_id where u.short_code='${CODE}';" | tr -d ' \n')}"
assert_eq "故障接管后只剩一个消费者" "$(offsets | awk '{print $8}' | sort -u | wc -l)" "1"
assert_eq "接管后 lag 归零" "$(offsets | awk '{ if ($6 ~ /^[0-9]+$/) sum += $6 } END { printf "%d", sum + 0 }')" "0"

echo
if [ "${FAILED}" -gt 0 ]; then
  echo "### 结果：${FAILED} 条断言失败"
  exit 1
fi
echo "### 结果：全部断言通过"
echo "结论见 docs/verification.md 的多实例一节"
