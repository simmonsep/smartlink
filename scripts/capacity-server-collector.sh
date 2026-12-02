#!/usr/bin/env bash
# Server-side collector - run this on the FIRST machine while the second machine is pushing load.
#
#   scripts/capacity-server-collector.sh [seconds]
#
# Records what the server side did while the load was applied: container CPU and memory, the app's own
# counters and the database side. Together with the client's numbers (bench-remote.sh) this tells which
# layer saturated.
set -euo pipefail

SECONDS_TO_RUN="${1:-180}"
OUT="${OUT_DIR:-benchmarks/remote-$(date +%Y%m%d-%H%M%S)}"
APP_PORT="${APP_PORT:-8080}"
TARGET_PORT="${TARGET_PORT:-18083}"
mkdir -p "${OUT}"

echo "采集服务端指标 ${SECONDS_TO_RUN}s → ${OUT}"
{
  echo "server-environment:"
  echo "  date: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "  cpu: $(getconf _NPROCESSORS_ONLN 2>/dev/null || echo '?') logical processors"
  echo "  mem: $(awk '/MemTotal/ {printf "%.1f GB", $2/1048576}' /proc/meminfo 2>/dev/null || sysctl -n hw.memsize 2>/dev/null | awk '{printf "%.1f GB", $1/1073741824}' || echo '?')"
  echo "  docker: $(docker --version 2>/dev/null || echo '?')"
  echo "  postgres: $(docker exec urlshortener-postgres postgres --version 2>/dev/null | head -1 || echo '?')"
  echo "  jvm: $(docker exec urlshortener-app java -version 2>&1 | head -1 || echo '?')"
} | tee "${OUT}/server-environment.txt"

# container resource usage
docker stats --no-stream --format '{{.Name}} {{.CPUPerc}} {{.MemUsage}}' \
  urlshortener-app urlshortener-postgres urlshortener-redis > "${OUT}/docker-stats.txt" 2>&1 &
STATS_PID=$!

# application counters, sampled every 10 seconds
: > "${OUT}/prometheus-snapshots.txt"
for _ in $(seq 1 $((SECONDS_TO_RUN / 10))); do
  {
    echo "--- $(date -u +%Y-%m-%dT%H:%M:%SZ)"
    curl -s "http://localhost:${APP_PORT}/actuator/prometheus" \
      | grep -E "^urlshortener_(cache_requests|db_lookups|events_consumed|events_produced|ai_tool_calls|http_server_requests_seconds_count)" \
      | grep -v "^#"
  } >> "${OUT}/prometheus-snapshots.txt"
  sleep 10
done

kill "${STATS_PID}" 2>/dev/null || true

# the instance that is actually under test
{
  echo "--- target instance counters (port ${TARGET_PORT})"
  curl -s "http://localhost:${TARGET_PORT}/actuator/prometheus" \
    | grep -E "^urlshortener_(cache_requests|db_lookups|http_server_requests)" | grep -v "^#"
} >> "${OUT}/prometheus-snapshots.txt" 2>&1 || true

echo "完成：${OUT}"
echo "把该目录与第二台机器的 bench-remote-* 目录一起归档。"
