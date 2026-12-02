#!/usr/bin/env bash
# Server-side sampler for the cloud capacity run. Runs on the application host.
#
#   bash sampler.sh <seconds> <outCsv>
#
# Writes one CSV row every two seconds: container CPU/memory, the application counters, the consumer
# lag, the GC pause total, the connection pool and the Redis ops. The load driver writes the step
# boundaries to its own csv, so the two can be joined by timestamp afterwards.
set -uo pipefail

DURATION="${1:-600}"
OUT="${2:-/opt/smartlink/results/metrics.csv}"
APP_URL="${APP_URL:-http://172.23.196.81:8080}"
INTERVAL="${INTERVAL:-2}"

mkdir -p "$(dirname "${OUT}")"
echo "ts,app_cpu,app_mem_mb,pg_cpu,redis_cpu,kafka_cpu,lag,db_found,db_nf,cache_hit,cache_miss,r302,r404,r429,r200,gc_pause_sum,hikari_active,hikari_pending,redis_ops" > "${OUT}"

metric() { # metric <name> [tag]
  awk -v n="$1" -v t="${2:-}" 'index($0, n) == 1 && (t == "" || index($0, t)) { sum += $NF } END { printf "%.0f", sum + 0 }'
}

started=$(date +%s)
while true; do
  now=$(date +%s)
  if [ $(( now - started )) -ge "${DURATION}" ]; then break; fi

  stats=$(docker stats --no-stream --format '{{.Name}}|{{.CPUPerc}}|{{.MemUsage}}' 2>/dev/null)
  app_line=$(echo "${stats}" | grep '^urlshortener-app|' | head -1)
  pg_line=$(echo "${stats}" | grep '^urlshortener-postgres|' | head -1)
  redis_line=$(echo "${stats}" | grep '^urlshortener-redis|' | head -1)
  kafka_line=$(echo "${stats}" | grep '^urlshortener-kafka|' | head -1)

  cpu_of() { echo "$1" | cut -d'|' -f2 | tr -d '%' | awk '{printf "%.2f", $1+0}'; }
  mem_of() { echo "$1" | cut -d'|' -f3 | awk '{print $1}' | sed 's/MiB//; s/GiB/*1024/' | bc 2>/dev/null | awk '{printf "%.0f", $1}'; }

  prom=$(curl -s --max-time 5 "${APP_URL}/actuator/prometheus" 2>/dev/null)

  lag=$(echo "${prom}" | metric urlshortener_events_lag)
  db_found=$(echo "${prom}" | metric urlshortener_db_lookups_total 'result="found"')
  db_nf=$(echo "${prom}" | metric urlshortener_db_lookups_total 'result="not_found"')
  cache_hit=$(echo "${prom}" | metric urlshortener_cache_requests_total 'result="hit"')
  cache_miss=$(echo "${prom}" | metric urlshortener_cache_requests_total 'result="miss"')
  r302=$(echo "${prom}" | metric http_server_requests_seconds_count 'status="302"')
  r404=$(echo "${prom}" | metric http_server_requests_seconds_count 'status="404"')
  r429=$(echo "${prom}" | metric http_server_requests_seconds_count 'status="429"')
  r200=$(echo "${prom}" | metric http_server_requests_seconds_count 'status="200"')
  gc=$(echo "${prom}" | metric jvm_gc_pause_seconds_sum)
  hikari_active=$(echo "${prom}" | metric hikaricp_connections_active)
  hikari_pending=$(echo "${prom}" | metric hikaricp_connections_pending)
  redis_ops=$(docker exec urlshortener-redis redis-cli INFO stats 2>/dev/null | awk -F: '/instantaneous_ops_per_sec/ {gsub(/[^0-9]/,"",$2); print $2+0}')

  echo "${now},$(cpu_of "${app_line}"),$(mem_of "${app_line}"),$(cpu_of "${pg_line}"),$(cpu_of "${redis_line}"),$(cpu_of "${kafka_line}"),${lag},${db_found},${db_nf},${cache_hit},${cache_miss},${r302},${r404},${r429},${r200},${gc},${hikari_active},${hikari_pending},${redis_ops:-0}" >> "${OUT}"
  sleep "${INTERVAL}"
done

echo "sampled ${DURATION}s into ${OUT}"
