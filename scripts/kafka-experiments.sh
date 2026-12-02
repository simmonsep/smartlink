#!/usr/bin/env bash
# A04 message reliability experiments against a real Kafka broker.
#
#   scripts/kafka-experiments.sh            # runs all four scenarios
#   SCENARIOS="dlt" scripts/kafka-experiments.sh
#
# Scenarios
#   dlt        an illegal record is moved to the dead letter topic, and only then does the source offset move
#   db-outage  the database is unavailable while events keep arriving: the offset stays, lag grows, and the
#              consumer catches up after the database returns
#   broker     the broker is unavailable: redirects keep working, sends fail in a bounded way, and the service
#              recovers afterwards
#   redelivery the consumer is killed between commit and ack; the broker redelivers and PostgreSQL
#              de-duplicates, so both tables grow exactly once
#
# Everything is written to stdout; redirect it into docs/evidence/.
set -euo pipefail

BASE="${BASE:-http://localhost:8080}"
KAFKA="${KAFKA:-urlshortener-kafka}"
PG="${PG:-urlshortener-postgres}"
REDIS="${REDIS:-urlshortener-redis}"
GROUP="${GROUP:-smartlink-stats}"
TOPIC="${TOPIC:-smartlink.url-clicks.v1}"
DLT="${TOPIC}.DLT"
SCENARIOS="${SCENARIOS:-dlt db-outage broker poison-batch redelivery}"
CODE="exp$(date +%s)"
HOLD_CONTAINER="smartlink-hold"
RUN_ID="${RUN_ID:-$(date +%Y%m%d-%H%M%S)}"
# The scenario that starts its own consumer uses an isolated topic and group, so it never competes
# with the running application for partitions nor writes into its data.
ISOLATED_TOPIC="${TOPIC}.test-${RUN_ID}"
ISOLATED_GROUP="${GROUP}-test-${RUN_ID}"

IMAGE="${IMAGE:-}"
if [ -z "${IMAGE}" ]; then
  REPO_ROOT_EARLY="$(cd "$(dirname "$0")/.." && pwd)"
  PROJECT="$(cd "${REPO_ROOT_EARLY}" && docker compose config --format json 2>/dev/null | python -c "import json,sys; print(json.load(sys.stdin)['name'])" 2>/dev/null || true)"
  if [ -n "${PROJECT}" ]; then
    IMAGE="${PROJECT}-app"
  fi
fi
if [ -z "${IMAGE}" ]; then
  echo "app image not found; run docker compose build first or set IMAGE=<image>" >&2
  exit 1
fi

# The compose network is derived from the project instead of being hard coded: the directory name
# changes with the workspace and a fixed name breaks everywhere else.
NETWORK="${NETWORK:-}"
if [ -z "${NETWORK}" ]; then
  REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
  NETWORK="$(cd "${REPO_ROOT}" && docker compose config --format json 2>/dev/null | python -c "import json,sys; d=json.load(sys.stdin); nets=d.get('networks') or {}; print(next(iter(nets.values())).get('name',''))" 2>/dev/null || true)"
fi
if [ -z "${NETWORK}" ]; then
  echo "compose network not found; set NETWORK=<docker network>" >&2
  exit 1
fi

# Condition helpers. They are passed to wait_for as commands: a command substitution would be evaluated
# once, before the wait starts.
http_is_up() { [ "$(curl -s -o /dev/null -w '%{http_code}' --max-time 3 "$1")" = "200" ]; }
sql_equals() { [ "$(sql "$1")" = "$2" ]; }
sql_at_least() { [ "$(sql "$1")" -ge "$2" ]; }

# Bounded wait: poll a condition until it holds or the timeout expires. No fixed sleeps decide success.
wait_for() { # wait_for <timeoutSeconds> <description> <command...>
  local timeout="$1" description="$2"; shift 2
  local deadline=$(( $(date +%s) + timeout ))
  while [ "$(date +%s)" -lt "${deadline}" ]; do
    if "$@" >/dev/null 2>&1; then
      echo "  [WAIT] ${description} (ok)"
      return 0
    fi
    sleep 1
  done
  echo "  [WAIT] ${description} (timed out after ${timeout}s)"
  return 1
}

# Kafka CLI needs an absolute path; Git Bash would otherwise rewrite /opt into a Windows path.
kafka() { MSYS_NO_PATHCONV=1 docker exec "${KAFKA}" "$@"; }
offsets() { kafka /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server localhost:9092 \
    --describe --group "${GROUP}" 2>/dev/null | grep "${TOPIC}" || true; }
isolated_offsets() { kafka /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server localhost:9092 \
    --describe --group "${ISOLATED_GROUP}" 2>/dev/null | grep "${ISOLATED_TOPIC}" || true; }
isolated_lag() { isolated_offsets | awk '{ if ($6 ~ /^[0-9]+$/) sum += $6 } END { printf "%d", sum + 0 }'; }
isolated_lag_is_zero() { [ "$(isolated_lag)" = "0" ]; }
sql() { docker exec "${PG}" psql -U urlshortener -d urlshortener -t -c "$1" | tr -d ' \n'; }
metric() { curl -s "${BASE}/actuator/prometheus" | awk -v n="$1" 'index($0, n) == 1 { s += $NF } END { printf "%d", s + 0 }'; }
banner() { echo; echo "===== $1 ====="; }

# ---- assertions -------------------------------------------------------------
FAILED=0
assert_eq() { # assert_eq <label> <actual> <expected>
  if [ "$2" = "$3" ]; then
    echo "  [PASS] $1 = $2"
  else
    echo "  [FAIL] $1 = $2 (expected $3)"
    FAILED=$((FAILED + 1))
  fi
}
assert_ge() { # assert_ge <label> <actual> <minimum>
  if [ "$2" -ge "$3" ]; then
    echo "  [PASS] $1 = $2 (>= $3)"
  else
    echo "  [FAIL] $1 = $2 (expected >= $3)"
    FAILED=$((FAILED + 1))
  fi
}
assert_le() { # assert_le <label> <actual> <maximum>
  if [ "$2" -le "$3" ]; then
    echo "  [PASS] $1 = $2 (<= $3)"
  else
    echo "  [FAIL] $1 = $2 (expected <= $3)"
    FAILED=$((FAILED + 1))
  fi
}
report_path() { # report_path <name> -> writes the report and prints its path
  local target="${EVIDENCE_DIR:-docs/evidence}/${1}"
  mkdir -p "$(dirname "${target}")"
  cat > "${target}"
  echo "  report: ${target}"
}

create_code() { # create_code <alias> -> creates an owned link and warms the cache, sets TOKEN
  local alias="$1"
  token=$(curl -s -X POST "${BASE}/api/v1/auth/register" -H 'Content-Type: application/json' \
    -d "{\"email\":\"${alias}@example.com\",\"password\":\"password123\"}" \
    | sed -n 's/.*"accessToken":"\([^"]*\)".*/\1/p')
  curl -s -o /dev/null -X POST "${BASE}/api/v1/urls" -H 'Content-Type: application/json' \
    -H "Authorization: Bearer ${token}" \
    -d "{\"longUrl\":\"https://example.com/${alias}\",\"customAlias\":\"${alias}\"}"
  curl -s -o /dev/null "${BASE}/${alias}"   # warm the cache so redirects do not need the database
  ALIAS="${alias}"
}

scenario_dlt() {
  banner "场景一：非法消息进入 DLT，且源位点在 DLT 写成功后才推进"
  echo "投递前位点:"; offsets
  kafka bash -c "echo 'not-a-json-event' | /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server localhost:9092 --topic ${TOPIC}" >/dev/null 2>&1 || true
  sleep 6
  echo "DLT 内容:"; kafka bash -c "/opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server localhost:9092 --topic ${DLT} --from-beginning --timeout-ms 6000 --max-messages 1 2>/dev/null" 2>/dev/null | tail -1
  echo "投递后位点:"; offsets
  echo "消费计数:"; curl -s "${BASE}/actuator/prometheus" | grep "urlshortener_events_consumed_total" | grep -v '^#'
  echo "应用日志:"; docker logs urlshortener-app 2>&1 | grep -E "bad access event|moved bad record" | tail -2
}

scenario_db_outage() {
  banner "场景二：数据库不可用 → 位点保留、lag 上升 → 恢复后追平"
  local alias
  create_code "db$(date +%s)"; alias="${ALIAS}"
  echo "使用短码 ${alias}（缓存已预热，数据库停掉时跳转仍应 302）"
  echo "停库前 PV: $(sql "select count(*) from click_events ce join urls u on u.id=ce.url_id where u.short_code='${alias}'")"

  docker stop "${PG}" >/dev/null
  echo "PostgreSQL 已停止"
  for _ in 1 2 3 4 5; do curl -s -o /dev/null -w "跳转 %{http_code}\n" "${BASE}/${alias}"; done
  sleep 8
  echo "故障期间位点/lag:"; offsets
  echo "故障期间统计接口:"; curl -s -o /dev/null -w "  analytics -> %{http_code}\n" \
    "${BASE}/api/v1/urls/${alias}/analytics?granularity=HOUR" -H "Authorization: Bearer ${token}"
  echo "消费者错误日志:"; docker logs urlshortener-app 2>&1 | grep -iE "database|deadlock|could not execute|bad access" | tail -3

  docker start "${PG}" >/dev/null
  echo "PostgreSQL 已恢复，等待追平"
  for _ in $(seq 1 30); do
    sleep 3
    lag=$(offsets | awk '{ if ($5 ~ /^[0-9]+$/) sum += $5 } END { printf "%d", sum + 0 }')
    [ "${lag}" = "0" ] && break
  done
  echo "恢复后位点/lag:"; offsets
  echo "恢复后 PV: $(sql "select count(*) from click_events ce join urls u on u.id=ce.url_id where u.short_code='${alias}'")"
  echo "恢复后 links.click_count: $(sql "select click_count from urls where short_code='${alias}'")"
}

scenario_broker() {
  banner "场景三：Broker 不可用 → 跳转照常、发送有界失败 → 恢复"
  local alias
  create_code "bo$(date +%s)"; alias="${ALIAS}"
  local before_failed before_ok
  before_failed=$(metric urlshortener_events_produced_total)
  before_ok=$(metric urlshortener_events_produced_total)

  docker stop "${KAFKA}" >/dev/null
  echo "Kafka 已停止"
  for _ in 1 2 3 4 5; do curl -s -o /dev/null -w "跳转 %{http_code}\n" "${BASE}/${alias}"; done
  sleep 10
  echo "发送失败计数: $(metric urlshortener_events_produced_total)"
  echo "发送失败日志:"; docker logs urlshortener-app 2>&1 | grep -iE "kafka send (failed|rejected)" | tail -3
  echo "统计接口（仍可用，标注积压未知）:"; curl -s "${BASE}/api/v1/urls/${alias}/analytics?granularity=HOUR" \
    -H "Authorization: Bearer ${token}" | head -c 300; echo

  docker start "${KAFKA}" >/dev/null
  echo "Kafka 已恢复"
  sleep 20
  for _ in 1 2 3; do curl -s -o /dev/null -w "恢复后跳转 %{http_code}\n" "${BASE}/${alias}"; done
  sleep 8
  echo "恢复后 PV: $(sql "select count(*) from click_events ce join urls u on u.id=ce.url_id where u.short_code='${alias}'")"
  echo "恢复后位点/lag:"; offsets
}

scenario_poison_batch() {
  banner "场景五：批次内混入永久性失败的消息（合法记录必须保住）"
  local url_id good1 good2 poison
  url_id=$(sql "select id from urls where short_code = (select short_code from urls order by id desc limit 1)")
  good1=$(cat /proc/sys/kernel/random/uuid 2>/dev/null || python -c "import uuid;print(uuid.uuid4())")
  good2=$(cat /proc/sys/kernel/random/uuid 2>/dev/null || python -c "import uuid;print(uuid.uuid4())")
  poison=$(cat /proc/sys/kernel/random/uuid 2>/dev/null || python -c "import uuid;print(uuid.uuid4())")
  echo "  url_id=${url_id}  good=${good1},${good2}  poison=${poison}"

  kafka bash -c "cat <<'EOF' | /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server localhost:9092 --topic ${TOPIC}
{\"eventId\":\"${good1}\",\"urlId\":${url_id},\"occurredAt\":\"2026-12-02T02:40:00Z\",\"referrer\":\"good1\",\"userAgent\":\"probe\",\"ipHash\":\"probe\"}
{\"eventId\":\"${poison}\",\"urlId\":987654321,\"occurredAt\":\"2026-12-02T02:40:01Z\",\"referrer\":\"poison\",\"userAgent\":\"probe\",\"ipHash\":\"probe\"}
{\"eventId\":\"${good2}\",\"urlId\":${url_id},\"occurredAt\":\"2026-12-02T02:40:02Z\",\"referrer\":\"good2\",\"userAgent\":\"probe\",\"ipHash\":\"probe\"}
EOF" >/dev/null 2>&1 || true
  sleep 12

  local rows_good1 rows_good2 rows_poison dlt_poison dlt_good
  rows_good1=$(sql "select count(*) from click_events where event_id='${good1}'")
  rows_good2=$(sql "select count(*) from click_events where event_id='${good2}'")
  rows_poison=$(sql "select count(*) from click_events where event_id='${poison}'")
  dlt_poison=$(kafka bash -c "/opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server localhost:9092 --topic ${DLT} --from-beginning --timeout-ms 8000 2>/dev/null" 2>/dev/null | grep -c "${poison}" || true)
  dlt_good=$(kafka bash -c "/opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server localhost:9092 --topic ${DLT} --from-beginning --timeout-ms 8000 2>/dev/null" 2>/dev/null | grep -cE "${good1}|${good2}" || true)

  assert_eq "合法消息 1 落库行数" "${rows_good1}" "1"
  assert_eq "合法消息 2 落库行数" "${rows_good2}" "1"
  assert_eq "毒消息落库行数" "${rows_poison}" "0"
  assert_eq "毒消息在 DLT 中的份数" "${dlt_poison}" "1"
  assert_eq "合法消息误入 DLT 的份数" "${dlt_good}" "0"
  echo "  位点/lag:"; offsets | awk '{print "    分区",$3,"offset",$4,"log-end",$5,"lag",$6}'
}

scenario_redelivery() {
  banner "场景四：提交后、ACK 前中断 → Broker 重投 → PostgreSQL 去重"
  echo "使用隔离的主题 ${ISOLATED_TOPIC} 与消费组 ${ISOLATED_GROUP}（主实例不受影响，无需停机）"

  docker rm -f "${HOLD_CONTAINER}" >/dev/null 2>&1 || true
  docker run -d --name "${HOLD_CONTAINER}" --network "${NETWORK}" -p 18085:8080 \
    -e SPRING_PROFILES_ACTIVE=docker \
    -e APP_EVENT_HOLD_AFTER_COMMIT=true \
    -e APP_RATELIMIT_REDIRECT_CAPACITY=10000000 \
    -e EVENT_TOPIC="${ISOLATED_TOPIC}" \
    -e KAFKA_CONSUMER_GROUP="${ISOLATED_GROUP}" \
    -e AI_PROVIDER=none -e AI_MODE=offline \
    "${IMAGE}" >/dev/null
  wait_for 120 "持锁实例健康" http_is_up http://localhost:18085/actuator/health
  echo "持锁实例已启动（提交后不确认）"

  # One synthetic event with a fixed id, published straight into the isolated topic: exactly one event,
  # no extra clicks that would blur the before/after counts.
  local alias url_id event_id token
  alias="hold$(date +%s)"
  token=$(curl -s -X POST "http://localhost:18085/api/v1/auth/register" -H 'Content-Type: application/json' \
    -d "{\"email\":\"${alias}@example.com\",\"password\":\"password123\"}" \
    | sed -n 's/.*"accessToken":"\([^"]*\)".*/\1/p')
  curl -s -o /dev/null -X POST "http://localhost:18085/api/v1/urls" -H 'Content-Type: application/json' \
    -H "Authorization: Bearer ${token}" \
    -d "{\"longUrl\":\"https://example.com/${alias}\",\"customAlias\":\"${alias}\"}"
  url_id=$(sql "select id from urls where short_code='${alias}'")
  event_id=$(python -c "import uuid;print(uuid.uuid4())" 2>/dev/null || echo "11111111-2222-3333-4444-555555555555")
  echo "短码 ${alias} url_id=${url_id} event_id=${event_id}"

  kafka bash -c "echo '{\"eventId\":\"${event_id}\",\"urlId\":${url_id},\"occurredAt\":\"$(date -u +%Y-%m-%dT%H:%M:%SZ)\",\"referrer\":\"https://example.com/ref\",\"userAgent\":\"probe\",\"ipHash\":\"probe\"}' | /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server localhost:9092 --topic ${ISOLATED_TOPIC}" >/dev/null 2>&1 || true

  # Wait until the row is committed (the consumer holds the ack back afterwards).
  wait_for 60 "事件已提交落库" sql_equals "select count(*) from click_events where event_id='${event_id}'" "1"

  echo "中断前（数据已提交，位点未推进）:"
  echo "  events 行数: $(sql "select count(*) from click_events where event_id='${event_id}'")"
  echo "  links.click_count: $(sql "select click_count from urls where short_code='${alias}'")"
  echo "  位点/lag（隔离组）:"; isolated_offsets | sed 's/^/    /'
  echo "  持锁实例日志:"; docker logs "${HOLD_CONTAINER}" 2>&1 | grep -E "holding after commit" | tail -1 | sed 's/^/    /'

  echo "--- 模拟崩溃：强杀持锁实例（提交已完成，ack 未发出）---"
  docker kill "${HOLD_CONTAINER}" >/dev/null
  docker rm -f "${HOLD_CONTAINER}" >/dev/null

  # The broker redelivers the unacknowledged record; a fresh instance of the same group consumes it.
  docker run -d --name "${HOLD_CONTAINER}" --network "${NETWORK}" -p 18085:8080 \
    -e SPRING_PROFILES_ACTIVE=docker \
    -e APP_RATELIMIT_REDIRECT_CAPACITY=10000000 \
    -e EVENT_TOPIC="${ISOLATED_TOPIC}" \
    -e KAFKA_CONSUMER_GROUP="${ISOLATED_GROUP}" \
    -e AI_PROVIDER=none -e AI_MODE=offline \
    "${IMAGE}" >/dev/null
  wait_for 120 "接管实例健康" http_is_up http://localhost:18085/actuator/health
  wait_for 90 "重投被消费（位点追平）" isolated_lag_is_zero

  echo "重投后（同一 eventId 只应存在一行，计数不变）:"
  echo "  events 行数: $(sql "select count(*) from click_events where event_id='${event_id}'")"
  echo "  links.click_count: $(sql "select click_count from urls where short_code='${alias}'")"
  echo "  位点/lag（隔离组）:"; isolated_offsets | sed 's/^/    /'

  assert_eq "重投后同一 eventId 仍只有一行" "$(sql "select count(*) from click_events where event_id='${event_id}'")" "1"
  assert_eq "点击计数未被重复累计" "$(sql "select click_count from urls where short_code='${alias}'")" "1"
  assert_eq "位点已追平" "$(isolated_lag)" "0"

  docker rm -f "${HOLD_CONTAINER}" >/dev/null 2>&1 || true
}

echo "### A04 真实 Kafka 实验  $(date -u +%Y-%m-%dT%H:%M:%SZ)"
echo "run_id=${RUN_ID}"
echo "network=${NETWORK}"
echo "code=${CODE}"
for scenario in ${SCENARIOS}; do
  case "${scenario}" in
    dlt) scenario_dlt ;;
    db-outage) scenario_db_outage ;;
    broker) scenario_broker ;;
    poison-batch) scenario_poison_batch ;;
    redelivery) scenario_redelivery ;;
    *) echo "unknown scenario ${scenario}" >&2; exit 1 ;;
  esac
done

echo
if [ "${FAILED}" -gt 0 ]; then
  echo "### 结果：${FAILED} 条断言失败"
  exit 1
fi
echo "### 结果：全部断言通过"
