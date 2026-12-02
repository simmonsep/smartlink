#!/usr/bin/env bash
# Redirect benchmark: baseline (no bloom, no single-flight) vs optimized (both on), per scenario.
#
#   scripts/bench.sh                          # all three scenarios
#   SCENARIOS="missing" scripts/bench.sh      # one scenario
#   ROUNDS=3 scripts/bench.sh                 # three rounds per configuration, median reported
#   RUN_ID=lock-sweep scripts/bench.sh         # write into benchmarks/raw/lock-sweep
#
# Scenarios
#   missing      requests for a short code that does not exist; both sides answer 404. Proves the bloom
#                filter keeps PostgreSQL untouched.
#   hot-rebuild  same popular code, cache flushed before the burst; both sides answer 302. Proves the
#                single-flight lock collapses the cold burst into one database read.
#   hot-warm     same code, cache already warm; both sides answer 302. Regression guard for the normal path.
#
# Everything the plan asks for is recorded per round: requests, seconds, status codes, QPS,
# P50/P95/P99, error rate, the database lookups of the sampling window, cache hit rate, bloom rejections,
# the lock-wait fallbacks and the consumer lag. The switches are verified to be in effect, and the raw
# files are never overwritten: each run writes into its own directory.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"

if [ -z "${JAVA_HOME:-}" ] || [ ! -x "${JAVA_HOME}/bin/java" ]; then
  if command -v javac >/dev/null 2>&1; then
    JAVA_HOME="$(dirname "$(dirname "$(command -v javac)")")"
  else
    echo "JAVA_HOME is not set and no javac on PATH; export JAVA_HOME to a JDK 21" >&2
    exit 1
  fi
fi
JAVA="${JAVA_HOME}/bin/java"

# The app service is built, not pulled, so compose holds no image name for it: it is "<project>-app".
# An image id would go stale after every rebuild.
IMAGE="${IMAGE:-}"
if [ -z "${IMAGE}" ]; then
  PROJECT="$(cd "${REPO_ROOT}" && docker compose config --format json 2>/dev/null | python -c "import json,sys; print(json.load(sys.stdin)['name'])" 2>/dev/null || true)"
  if [ -n "${PROJECT}" ]; then
    IMAGE="${PROJECT}-app"
  fi
fi
if [ -z "${IMAGE}" ]; then
  echo "app image not found; run docker compose build first or set IMAGE=<image>" >&2
  exit 1
fi

# The compose network is derived from the project, never hard coded: the directory name changes with the
# workspace and a fixed name breaks on every other machine.
NETWORK="${NETWORK:-}"
if [ -z "${NETWORK}" ]; then
  NETWORK="$(cd "${REPO_ROOT}" && docker compose config --format json 2>/dev/null | python -c "import json,sys; d=json.load(sys.stdin); nets=d.get('networks') or {}; print(next(iter(nets.values())).get('name',''))" 2>/dev/null || true)"
fi
if [ -z "${NETWORK}" ]; then
  echo "compose network not found; set NETWORK=<docker network>" >&2
  exit 1
fi

CODE="${CODE:-smartdemo}"
MISSING_CODE="${MISSING_CODE:-zzzznotexist}"
SCENARIOS="${SCENARIOS:-missing hot-rebuild hot-warm}"
RUN_ID="${RUN_ID:-$(date +%Y%m%d-%H%M%S)}"
ROUNDS="${ROUNDS:-1}"
OUT="${REPO_ROOT}/benchmarks/raw/${RUN_ID}"
BASE_PORT="${BASE_PORT:-18082}"
OPT_PORT="${OPT_PORT:-18083}"
REDIS_CONTAINER="${REDIS_CONTAINER:-}"
# Label for the optimized side; set OPT_LABEL when overriding a knob so runs stay distinguishable.
OPT_LABEL="${OPT_LABEL:-optimized}"
mkdir -p "${OUT}"

if [ -z "${REDIS_CONTAINER}" ]; then
  REDIS_CONTAINER="$(cd "${REPO_ROOT}" && docker compose ps -q redis 2>/dev/null | head -1)"
  if [ -n "${REDIS_CONTAINER}" ]; then
    REDIS_CONTAINER="$(docker inspect -f '{{.Name}}' "${REDIS_CONTAINER}" 2>/dev/null | sed 's|^/||')"
  fi
fi
if [ -z "${REDIS_CONTAINER}" ]; then
  echo "redis container not found; set REDIS_CONTAINER=<name>" >&2
  exit 1
fi

FAILED=0
assert_eq() {
  if [ "$2" = "$3" ]; then echo "  [PASS] $1 = $2"; else echo "  [FAIL] $1 = $2 (expected $3)"; FAILED=$((FAILED + 1)); fi
}
assert_ge() {
  if [ "$2" -ge "$3" ]; then echo "  [PASS] $1 = $2 (>= $3)"; else echo "  [FAIL] $1 = $2 (expected >= $3)"; FAILED=$((FAILED + 1)); fi
}

# The benchmark instances get their own topic and consumer group: joining the production group would
# steal partitions from the running application, which silently moves click events and trace spans.
BENCH_TOPIC="${BENCH_TOPIC:-smartlink.url-clicks.bench}"
BENCH_GROUP="${BENCH_GROUP:-smartlink-stats-bench}"

cleanup_instances() {
  docker rm -f smartlink-baseline smartlink-optimized >/dev/null 2>&1 || true
}
trap cleanup_instances EXIT

start_instance() {
  local name="$1" port="$2"
  shift 2
  docker rm -f "${name}" >/dev/null 2>&1 || true
  docker run -d --name "${name}" --network "${NETWORK}" -p "${port}:8080" \
    -e SPRING_PROFILES_ACTIVE=docker \
    -e APP_RATELIMIT_REDIRECT_CAPACITY=10000000 \
    -e EVENT_TOPIC="${BENCH_TOPIC}" \
    -e KAFKA_CONSUMER_GROUP="${BENCH_GROUP}" \
    -e AI_PROVIDER=none -e AI_MODE=offline \
    "$@" "${IMAGE}" >/dev/null
  for _ in $(seq 1 40); do
    if [ "$(curl -s -o /dev/null -w '%{http_code}' --max-time 3 "http://localhost:${port}/actuator/health")" = "200" ]; then
      return 0
    fi
    sleep 3
  done
  echo "${name} did not become healthy on :${port}" >&2
  return 1
}

metric() { # metric <port> <name> <tag-filter>
  curl -s "http://localhost:$1/actuator/prometheus" 2>/dev/null \
    | awk -v name="$2" -v tag="$3" 'index($0, name) == 1 && index($0, tag) { sum += $NF } END { printf "%d", sum + 0 }'
}

snapshot() { # snapshot <port> -> counters of the app instance
  echo "$(metric "$1" urlshortener_db_lookups_total 'result="found"') \
$(metric "$1" urlshortener_db_lookups_total 'result="not_found"') \
$(metric "$1" urlshortener_cache_requests_total 'result="miss"') \
$(metric "$1" urlshortener_cache_requests_total 'result="hit"') \
$(metric "$1" urlshortener_bloom_lookups_total 'result="blocked"') \
$(metric "$1" urlshortener_cache_requests_total 'result="lock_timeout_db"') \
$(metric "$1" urlshortener_events_lag '')"
}

flush_ratelimits() {
  docker exec "${REDIS_CONTAINER}" sh -c \
    'redis-cli --scan --pattern "urlshortener:ratelimit:*" | xargs -r redis-cli del' >/dev/null 2>&1 || true
}

flush_cache() { # flush_cache <shortCode>
  docker exec "${REDIS_CONTAINER}" redis-cli del "urlshortener:url:$1" >/dev/null 2>&1 || true
}

run_one() { # run_one <scenario> <config> <port> <url> <threads> <duration> <expected> <round>
  local scenario="$1" config="$2" port="$3" url="$4" threads="$5" duration="$6" expected="$7" round="$8"
  local name="${scenario}-${config}-${threads}t-r${round}"
  local before after
  local db_found_before db_nf_before miss_before hit_before blocked_before fallback_before lag_before
  local db_found db_nf miss hit blocked fallback lag

  flush_ratelimits
  local warmup=10
  if [ "${scenario}" = "hot-rebuild" ]; then
    # A warmup would repopulate the cache and destroy the cold-burst premise.
    warmup=0
  fi
  if [ "${warmup}" -gt 0 ]; then
    # The warmup runs here, not inside the load generator: otherwise its traffic would land in the
    # counter window and the cache hit rate would exceed 100 percent.
    "${JAVA}" "${REPO_ROOT}/benchmarks/LoadRunner.java" "${url}" "${threads}" "${warmup}" 0 \
      "${OUT}/${name}-warmup.jtl" "${name}-warmup" "${expected}" >/dev/null
  fi
  if [ "${scenario}" = "hot-rebuild" ]; then
    flush_cache "${CODE}"
  fi

  before="$(snapshot "${port}")"
  set -- ${before}
  db_found_before=$1; db_nf_before=$2; miss_before=$3; hit_before=$4; blocked_before=$5; fallback_before=$6; lag_before=$7

  "${JAVA}" "${REPO_ROOT}/benchmarks/LoadRunner.java" "${url}" "${threads}" "${duration}" 0 \
    "${OUT}/${name}.jtl" "${name}" "${expected}" | tee "${OUT}/${name}.txt"

  after="$(snapshot "${port}")"
  set -- ${after}
  db_found=$(( $1 - db_found_before ))
  db_nf=$(( $2 - db_nf_before ))
  miss=$(( $3 - miss_before ))
  hit=$(( $4 - hit_before ))
  blocked=$(( $5 - blocked_before ))
  fallback=$(( $6 - fallback_before ))
  lag=$7

  local requests
  requests=$(grep -oE "samples=[0-9]+" "${OUT}/${name}.txt" | head -1 | cut -d= -f2)
  local total=$(( requests > 0 ? requests : 1 ))

  {
    echo "scenario=${scenario} config=${config} threads=${threads} duration=${duration}s round=${round} expected=${expected}"
    echo "requests=${requests}"
    echo "db_lookup_found_delta=${db_found}"
    echo "db_lookup_not_found_delta=${db_nf}"
    echo "cache_miss_delta=${miss}"
    echo "cache_hit_delta=${hit}"
    echo "cache_hit_rate=$(awk -v h="${hit}" -v t="${total}" 'BEGIN { printf "%.4f", (t > 0 ? h / t : 0) }')"
    echo "bloom_blocked_delta=${blocked}"
    echo "lock_timeout_fallback_delta=${fallback}"
    echo "lock_wait=${OPT_LOCK_WAIT:-200ms}"
    echo "consumer_lag=${lag}"
  } | tee "${OUT}/${name}.metrics"
  echo
}

median_of() { # median_of <column> <file...>
  local column="$1"; shift
  for file in "$@"; do
    grep -E "^${column}=" "${file}" | tail -1 | cut -d= -f2
  done | sort -n | awk '{values[NR] = $1} END {
    if (NR == 0) { print 0; exit }
    if (NR % 2 == 1) { print values[(NR + 1) / 2]; exit }
    printf "%.1f\n", (values[NR / 2] + values[NR / 2 + 1]) / 2
  }'
}

spread_of() { # spread_of <column> <file...> -> relative spread between the rounds
  local column="$1"; shift
  for file in "$@"; do
    grep -E "^${column}=" "${file}" | tail -1 | cut -d= -f2
  done | sort -n | awk '{values[NR] = $1; sum += $1} END {
    if (NR < 2) { print "n/a"; exit }
    mean = sum / NR
    printf "%.1f%%", (mean > 0 ? (values[NR] - values[1]) / mean * 100 : 0)
  }'
}

summarise() { # summarise <name> <round files...>
  local name="$1"; shift
  {
    echo "config_summary=${name} rounds=${#}"
    echo "median_db_lookups=$(median_of db_lookup_found_delta "$@")"
    echo "median_db_lookups_not_found=$(median_of db_lookup_not_found_delta "$@")"
    echo "median_bloom_blocked=$(median_of bloom_blocked_delta "$@")"
    echo "median_lock_fallbacks=$(median_of lock_timeout_fallback_delta "$@")"
    echo "median_cache_hit_rate=$(median_of cache_hit_rate "$@")"
    echo "median_consumer_lag=$(median_of consumer_lag "$@")"
    echo "spread_db_lookups=$(spread_of db_lookup_found_delta "$@")"
    echo "spread_bloom_blocked=$(spread_of bloom_blocked_delta "$@")"
  } | tee "${OUT}/${name}.summary"
  echo
}

echo "== baseline instance: bloom off + single-flight off =="
start_instance smartlink-baseline "${BASE_PORT}" \
  -e APP_BLOOM_ENABLED=false -e APP_CACHE_SINGLE_FLIGHT_ENABLED=false
echo "== optimized instance: defaults =="
start_instance smartlink-optimized "${OPT_PORT}" -e APP_CACHE_LOCK_WAIT="${OPT_LOCK_WAIT:-500ms}"

for scenario in ${SCENARIOS}; do
  case "${scenario}" in
    missing)
      for threads in 10 20; do
        base_files=(); opt_files=()
        for round in $(seq 1 "${ROUNDS}"); do
          run_one missing baseline "${BASE_PORT}" "http://localhost:${BASE_PORT}/${MISSING_CODE}" "${threads}" 30 404 "${round}"
          base_files+=("${OUT}/missing-baseline-${threads}t-r${round}.metrics")
          run_one missing "${OPT_LABEL}" "${OPT_PORT}" "http://localhost:${OPT_PORT}/${MISSING_CODE}" "${threads}" 30 404 "${round}"
          opt_files+=("${OUT}/missing-${OPT_LABEL}-${threads}t-r${round}.metrics")
        done
        summarise "missing-baseline-${threads}t" "${base_files[@]}"
        summarise "missing-${OPT_LABEL}-${threads}t" "${opt_files[@]}"

        # The switches have to be in effect, otherwise the comparison means nothing.
        base_blocked=$(median_of bloom_blocked_delta "${base_files[@]}")
        opt_blocked=$(median_of bloom_blocked_delta "${opt_files[@]}")
        base_lookups=$(median_of db_lookup_not_found_delta "${base_files[@]}")
        opt_lookups=$(median_of db_lookup_not_found_delta "${opt_files[@]}")
        assert_eq "基线：布隆未启用（拦截次数）" "${base_blocked}" "0"
        assert_ge "优化版：布隆拦截生效" "${opt_blocked}" "1"
        assert_ge "基线：缺失短码确实查了库" "${base_lookups}" "1"
        assert_eq "优化版：缺失短码不查库" "${opt_lookups}" "0"
      done
      ;;
    hot-rebuild)
      base_files=(); opt_files=()
      for round in $(seq 1 "${ROUNDS}"); do
        run_one hot-rebuild baseline "${BASE_PORT}" "http://localhost:${BASE_PORT}/${CODE}" 30 2 302 "${round}"
        base_files+=("${OUT}/hot-rebuild-baseline-30t-r${round}.metrics")
        run_one hot-rebuild "${OPT_LABEL}" "${OPT_PORT}" "http://localhost:${OPT_PORT}/${CODE}" 30 2 302 "${round}"
        opt_files+=("${OUT}/hot-rebuild-${OPT_LABEL}-30t-r${round}.metrics")
      done
      summarise "hot-rebuild-baseline-30t" "${base_files[@]}"
      summarise "hot-rebuild-${OPT_LABEL}-30t" "${opt_files[@]}"

      base_lookups=$(median_of db_lookup_found_delta "${base_files[@]}")
      opt_lookups=$(median_of db_lookup_found_delta "${opt_files[@]}")
      base_fallbacks=$(median_of lock_timeout_fallback_delta "${base_files[@]}")
      base_spread=$(spread_of db_lookup_found_delta "${base_files[@]}")
      opt_spread=$(spread_of db_lookup_found_delta "${opt_files[@]}")
      # The baseline number depends on how many threads race before the first cache fill lands, so it
      # varies a lot; the single-flight side is deterministic. The mechanism is proven by the difference
      # and by the fact that the optimized side always ends up with exactly one read.
      assert_ge "单飞生效：优化版回源次数少于基线" "$(( base_lookups - opt_lookups ))" "1"
      assert_eq "单飞生效：优化版冷突发只回源一次" "${opt_lookups}" "1"
      echo "  基线回源 ${base_lookups} 次（轮次波动 ${base_spread}）/ 优化版 ${opt_lookups} 次（波动 ${opt_spread}）"
      echo "  基线锁超时降级 ${base_fallbacks} 次"
      ;;
    hot-warm)
      base_files=(); opt_files=()
      for round in $(seq 1 "${ROUNDS}"); do
        run_one hot-warm baseline "${BASE_PORT}" "http://localhost:${BASE_PORT}/${CODE}" 10 20 302 "${round}"
        base_files+=("${OUT}/hot-warm-baseline-10t-r${round}.metrics")
        run_one hot-warm "${OPT_LABEL}" "${OPT_PORT}" "http://localhost:${OPT_PORT}/${CODE}" 10 20 302 "${round}"
        opt_files+=("${OUT}/hot-warm-${OPT_LABEL}-10t-r${round}.metrics")
      done
      summarise "hot-warm-baseline-10t" "${base_files[@]}"
      summarise "hot-warm-${OPT_LABEL}-10t" "${opt_files[@]}"

      base_lookups=$(median_of db_lookup_found_delta "${base_files[@]}")
      opt_lookups=$(median_of db_lookup_found_delta "${opt_files[@]}")
      assert_eq "热缓存：基线不回源" "${base_lookups}" "0"
      assert_eq "热缓存：优化版不回源" "${opt_lookups}" "0"
      ;;
    *)
      echo "unknown scenario: ${scenario}" >&2
      exit 1
      ;;
  esac
done

echo
echo "raw data and counter deltas in ${OUT}"
if [ "${FAILED}" -gt 0 ]; then
  echo "### 结果：${FAILED} 条断言失败"
  exit 1
fi
echo "### 结果：全部断言通过"
