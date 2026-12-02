#!/usr/bin/env bash
# Reproduces the demo path against a running stack: 302, 404, 410, 429, analytics, MCP and AI report.
# Usage: scripts/demo.sh [baseUrl]
set -euo pipefail

BASE_URL="${1:-http://localhost:8080}"
EMAIL="demo-$(date +%s)@example.com"

echo "== register =="
TOKEN=$(curl -s -X POST "${BASE_URL}/api/v1/auth/register" -H 'Content-Type: application/json' \
  -d "{\"email\":\"${EMAIL}\",\"password\":\"password123\"}" \
  | sed -n 's/.*"accessToken":"\([^"]*\)".*/\1/p')
echo "token length: ${#TOKEN}"

echo "== create =="
curl -s -X POST "${BASE_URL}/api/v1/urls" -H 'Content-Type: application/json' \
  -H "Authorization: Bearer ${TOKEN}" \
  -d '{"longUrl":"https://example.com/demo","customAlias":"demolink"}' -w '\nHTTP %{http_code}\n'

echo "== 302 =="
curl -s -o /dev/null -w 'GET /demolink -> %{http_code}\n' "${BASE_URL}/demolink"

echo "== 404 =="
curl -s -o /dev/null -w 'GET /nosuchkey -> %{http_code}\n' "${BASE_URL}/nosuchkey"

echo "== 410 (expired) =="
EXPIRES=$(date -u -d '+2 seconds' +%Y-%m-%dT%H:%M:%SZ 2>/dev/null || date -u -v+2S +%Y-%m-%dT%H:%M:%SZ)
curl -s -X POST "${BASE_URL}/api/v1/urls" -H 'Content-Type: application/json' \
  -H "Authorization: Bearer ${TOKEN}" \
  -d "{\"longUrl\":\"https://example.com/short-lived\",\"customAlias\":\"expirelink\",\"expiresAt\":\"${EXPIRES}\"}" \
  -o /dev/null -w 'create expiring link -> %{http_code}\n'
sleep 3
curl -s -o /dev/null -w 'GET /expirelink -> %{http_code}\n' "${BASE_URL}/expirelink"

echo "== 429 (anonymous create quota) =="
echo "   预期 5 次 201 后 429；若正好跨过一分钟窗口边界，可能出现 6 次（固定窗口语义，见 docs/architecture.md 第 5 节）"
for i in $(seq 1 7); do
  code=$(curl -s -o /dev/null -w '%{http_code}' -X POST "${BASE_URL}/api/v1/urls" \
    -H 'Content-Type: application/json' -H "X-Forwarded-For: 203.0.113.7" \
    -d "{\"longUrl\":\"https://example.com/quota-${i}\"}")
  printf '%s ' "${code}"
done
echo

echo "== analytics =="
curl -s "${BASE_URL}/api/v1/urls/demolink/analytics?granularity=HOUR" \
  -H "Authorization: Bearer ${TOKEN}" | head -c 600
echo

echo "== AI analysis =="
curl -s -X POST "${BASE_URL}/api/ai/analysis" -H 'Content-Type: application/json' \
  -H "Authorization: Bearer ${TOKEN}" \
  -d '{"shortKey":"demolink","question":"这个短链最近的流量有什么变化？"}' | head -c 900
echo
echo "token: ${TOKEN}"
