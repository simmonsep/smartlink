#!/usr/bin/env bash
# Remote load sweep - run this on the SECOND machine, against the app running on the first one.
#
#   scripts/bench-remote.sh <targetHost> <shortCode> [threads...]
#
# Example (machine B, machine A is 10.17.152.23):
#   bash bench-remote.sh 10.17.152.23 smartdemo123456 20 50 100 200
#
# Requirements on machine B: a JDK 21 (same as machine A) and the files benchmarks/LoadRunner.java and
# scripts/bench-remote.sh. No other dependency, no build step.
#
# The sweep separates the three possible bottlenecks:
#   1. the load generator  -> the "generator ceiling" run hits a nearly free endpoint and shows what this
#      machine can push at all
#   2. the network         -> the recorded round trip time
#   3. the server          -> the point where the throughput curve flattens while the round trip grows
set -euo pipefail

HOST="${1:?usage: bench-remote.sh <targetHost> <shortCode> [threads...]}"
CODE="${2:?usage: bench-remote.sh <targetHost> <shortCode> [threads...]}"
shift 2
THREADS=("$@")
if [ ${#THREADS[@]} -eq 0 ]; then
  THREADS=(20 50 100 200)
fi

PORT="${PORT:-18083}"
DURATION="${DURATION:-45}"
WARMUP="${WARMUP:-15}"
SCRIPT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
LOADGEN="${SCRIPT_DIR}/benchmarks/LoadRunner.java"
OUT_DIR="${OUT_DIR:-./bench-remote-$(date +%Y%m%d-%H%M%S)}"

if [ ! -f "${LOADGEN}" ]; then
  LOADGEN="./LoadRunner.java"
fi
if [ ! -f "${LOADGEN}" ]; then
  echo "LoadRunner.java not found; copy it next to this script" >&2
  exit 1
fi

JAVA="${JAVA_HOME:+$JAVA_HOME/bin/java}"
if [ -z "${JAVA}" ]; then
  JAVA="$(command -v java || true)"
fi
if [ -z "${JAVA}" ]; then
  echo "no java found; set JAVA_HOME to a JDK 21" >&2
  exit 1
fi

mkdir -p "${OUT_DIR}"

echo "### 远端容量压测（发压端 = 本机）"
echo "时间: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
echo "目标: http://${HOST}:${PORT}/${CODE}"
echo
echo "== 1) 发压端硬件与运行时 =="
{
  echo "os: $(uname -a 2>/dev/null || echo unknown)"
  echo "cpu: $(getconf _NPROCESSORS_ONLN 2>/dev/null || echo '?') logical processors"
  echo "java: $("${JAVA}" -version 2>&1 | head -1)"
} | tee "${OUT_DIR}/client-environment.txt"

echo
echo "== 2) 网络往返时延（客户端 → 服务器）=="
if command -v ping >/dev/null 2>&1; then
  ping -n 10 "${HOST}" 2>/dev/null | tail -2 || ping -c 10 "${HOST}" 2>/dev/null | tail -2
else
  echo "ping not available"
fi

echo
echo "== 3) 发压端自身上限（打一个几乎零开销的端点）=="
"${JAVA}" "${LOADGEN}" "http://${HOST}:${PORT}/actuator/health" 32 "${DURATION}" 10 \
  "${OUT_DIR}/generator-ceiling.jtl" generator-ceiling 200 || true

echo
echo "== 4) 跳转路径容量曲线 =="
for threads in "${THREADS[@]}"; do
  "${JAVA}" "${LOADGEN}" "http://${HOST}:${PORT}/${CODE}" "${threads}" "${DURATION}" "${WARMUP}" \
    "${OUT_DIR}/hot-warm-remote-${threads}t.jtl" "hot-warm-remote-${threads}t" 302
done

echo
echo "== 5) 把 ${OUT_DIR} 整个目录拷回第一台机器 =="
echo "（连同第一台机器上同时采集的 docker stats 与 /actuator/prometheus 快照一起归档）"
