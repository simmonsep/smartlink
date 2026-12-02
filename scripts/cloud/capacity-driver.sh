#!/usr/bin/env bash
# Load driver for the cloud capacity run. Runs on the load-generator host.
#
#   bash capacity-driver.sh <host> <port> <shortCode> <outDir> [threads...]
#
# Example:
#   bash capacity-driver.sh <server-private-ip> 8080 smartdemo1796206814 results 20 50 100 200 400
#
# Step 0 calibrates the generator itself against a nearly free endpoint; without that number the
# capacity curve cannot be attributed to the server. Every step writes its own .jtl and an HTML
# dashboard, and the step boundaries are appended to steps.csv so the server-side sampler can be
# sliced per step.
set -uo pipefail

HOST="${1:?host}"
PORT="${2:?port}"
CODE="${3:?short code}"
OUT="${4:-results}"
shift 4 || true
THREADS_LIST=("$@")
if [ ${#THREADS_LIST[@]} -eq 0 ]; then
  THREADS_LIST=(20 50 100 200 400)
fi

DURATION="${DURATION:-60}"
RAMPUP="${RAMPUP:-5}"
CEILING_DURATION="${CEILING_DURATION:-30}"
JMETER="${JMETER:-/tmp/apache-jmeter-5.6.3/bin/jmeter}"
JMX="${JMX:-./smartlink-redirect.jmx}"
LOADRUNNER="${LOADRUNNER:-./LoadRunner.java}"
JAVA_BIN="${JAVA_BIN:-java}"

mkdir -p "${OUT}"
BASE="http://${HOST}:${PORT}"
echo "step,threads,start_epoch,end_epoch,kind" > "${OUT}/steps.csv"

echo "=== 1/3 发压端自身上限（${CEILING_DURATION}s @ 32 线程，打健康检查）==="
if [ -f "${LOADRUNNER}" ]; then
  "${JAVA_BIN}" "${LOADRUNNER}" "${BASE}/actuator/health" 32 "${CEILING_DURATION}" 5 \
    "${OUT}/generator-ceiling.jtl" generator-ceiling 200 | tee "${OUT}/generator-ceiling.txt"
else
  echo "LoadRunner.java 不在当前目录，跳过上限校准（容量结论将不可用）"
fi

echo
echo "=== 2/3 阶梯容量（JMeter，每档 ${DURATION}s）==="
step=0
for threads in "${THREADS_LIST[@]}"; do
  step=$((step + 1))
  start=$(date +%s)
  echo "---- step ${step}: ${threads} 线程 ----"
  HEAP="-Xms2g -Xmx4g" "${JMETER}" -n -t "${JMX}" \
    -l "${OUT}/step${step}-${threads}t.jtl" \
    -j "${OUT}/step${step}-${threads}t.jmeter.log" \
    -e -o "${OUT}/report-step${step}-${threads}t" \
    -Jhost="${HOST}" -Jport="${PORT}" -Jcode="${CODE}" \
    -Jthreads="${threads}" -Jduration="${DURATION}" -Jrampup="${RAMPUP}" 2>&1 | grep -E "summary =|Err:|error|An error" | tail -3
  end=$(date +%s)
  echo "step${step},${threads},${start},${end},jmeter" >> "${OUT}/steps.csv"
  echo "  用时 $((end - start))s，明细: ${OUT}/step${step}-${threads}t.jtl"
done

echo
echo "=== 3/3 汇总（从 jtl 计算，含响应码分布）==="
python3 - "${OUT}" <<'PY'
import csv, glob, os, sys
from collections import Counter

out = sys.argv[1]
rows = list(csv.DictReader(open(os.path.join(out, "steps.csv"))))
print(f"{'step':>6} {'threads':>8} {'样本':>9} {'QPS':>9} {'P50':>7} {'P95':>7} {'P99':>8} {'错误率':>7} 响应码")
for row in rows:
    if row["kind"] != "jmeter":
        continue
    path = os.path.join(out, f"step{row['step']}-{row['threads']}t.jtl")
    if not os.path.exists(path):
        continue
    elapsed, codes = [], Counter()
    with open(path, newline="", encoding="utf-8") as handle:
        for sample in csv.DictReader(handle):
            try:
                elapsed.append(int(sample["elapsed"]))
                codes[sample["responseCode"]] += 1
            except (KeyError, ValueError):
                continue
    if not elapsed:
        continue
    elapsed.sort()
    total = len(elapsed)
    seconds = max(1, int(row["end_epoch"]) - int(row["start_epoch"]) - 2)  # minus ramp-up slack
    def pct(p):
        return elapsed[min(total - 1, int(total * p))]
    ok = codes.get("302", 0)
    print(f"{row['step']:>6} {row['threads']:>8} {total:>9} {total/seconds:>9.0f} "
          f"{pct(0.50):>6}ms {pct(0.95):>6}ms {pct(0.99):>7}ms "
          f"{(total-ok)*100.0/total:>6.2f}% {dict(codes)}")
PY

echo
echo "结果目录: ${OUT}"
echo "把整个目录拷回第一台机器：scp -r ${OUT} smartlink-server:/opt/smartlink/results/"
