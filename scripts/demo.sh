#!/usr/bin/env bash
# Reproduces the demo path against a running stack: health, register, create, 302, 404, 410, 429,
# analytics and the AI report. Re-runnable: each run registers a new user, uses a new alias and a new
# client IP, so nothing collides with a previous run.
#
# Usage: scripts/demo.sh [baseUrl]        VERBOSE=1 prints the full JSON bodies.
set -euo pipefail

BASE_URL="${1:-http://localhost:8080}"
SUFFIX="$(date +%s | tail -c 5)"
EMAIL="demo-${SUFFIX}@example.com"
ALIAS="demo${SUFFIX}"
CLIENT_IP="203.0.113.$(( RANDOM % 200 + 10 ))"

step() { printf '\n---- %s ----\n' "$1"; }
field() { grep -o "\"$1\":[^,}]*" | head -1; }

step "1. health"
HEALTH=$(curl -s -o /dev/null -w '%{http_code}' "${BASE_URL}/actuator/health")
STATUS=$(curl -s "${BASE_URL}/actuator/health" | grep -o '"status":"[A-Z]*"' | tail -1 | cut -d'"' -f4)
printf 'GET /actuator/health -> %s  {"status":"%s"}\n' "${HEALTH}" "${STATUS}"

step "2. register"
TOKEN=$(curl -s -X POST "${BASE_URL}/api/v1/auth/register" -H 'Content-Type: application/json' \
  -d "{\"email\":\"${EMAIL}\",\"password\":\"password123\"}" \
  | sed -n 's/.*"accessToken":"\([^"]*\)".*/\1/p')
[ -n "${TOKEN}" ] || { echo "register failed"; exit 1; }
printf 'token: %s...  (%d chars)\n' "${TOKEN:0:22}" "${#TOKEN}"

step "3. create a short link"
BODY=$(curl -s -X POST "${BASE_URL}/api/v1/urls" -H 'Content-Type: application/json' \
  -H "Authorization: Bearer ${TOKEN}" \
  -d "{\"longUrl\":\"https://example.com/demo\",\"customAlias\":\"${ALIAS}\"}" \
  -w ' HTTP %{http_code}')
if [ -n "${VERBOSE:-}" ]; then printf '%s\n' "${BODY}"; else printf '%s\n' "${BODY}" | cut -c1-190; fi

step "4. follow it: 302"
for _ in 1 2 3; do curl -s -o /dev/null "${BASE_URL}/${ALIAS}"; done
curl -s -D - -o /dev/null "${BASE_URL}/${ALIAS}" \
  | sed -n '1p;/^[Ll]ocation:/p;/^[Xx]-[Cc]ontent-[Tt]ype/p'

step "5. unknown code: 404"
curl -s -o /dev/null -w 'GET /nosuchkey -> %{http_code}\n' "${BASE_URL}/nosuchkey"

step "6. expired link: 410"
EXPIRES=$(date -u -d '+2 seconds' +%Y-%m-%dT%H:%M:%SZ 2>/dev/null || date -u -v+2S +%Y-%m-%dT%H:%M:%SZ)
curl -s -X POST "${BASE_URL}/api/v1/urls" -H 'Content-Type: application/json' \
  -H "Authorization: Bearer ${TOKEN}" \
  -d "{\"longUrl\":\"https://example.com/short-lived\",\"customAlias\":\"exp${SUFFIX}\",\"expiresAt\":\"${EXPIRES}\"}" \
  -o /dev/null -w 'create expiring link -> %{http_code}\n'
sleep 3
printf 'GET /exp%s -> ' "${SUFFIX}"
curl -s -o /dev/null -w '%{http_code}\n' "${BASE_URL}/exp${SUFFIX}"

step "7. anonymous create quota: 5 per minute, then 429"
if [ -z "${SKIP_QUOTA_WAIT:-}" ]; then
  WAIT=$(( 61 - 10#$(date +%S) ))
  printf 'waiting %ss for a fresh minute window ...\n' "${WAIT}"
  sleep "${WAIT}"
fi
for i in $(seq 1 7); do
  code=$(curl -s -o /dev/null -w '%{http_code}' -X POST "${BASE_URL}/api/v1/urls" \
    -H 'Content-Type: application/json' -H "X-Forwarded-For: ${CLIENT_IP}" \
    -d "{\"longUrl\":\"https://example.com/quota-${i}\"}")
  printf '%s ' "${code}"
done
printf '\n'

step "8. analytics"
STATS=$(curl -s "${BASE_URL}/api/v1/urls/${ALIAS}/analytics?granularity=HOUR" \
  -H "Authorization: Bearer ${TOKEN}")
if [ -n "${VERBOSE:-}" ]; then
  printf '%s\n' "${STATS}"
else
  printf 'totalClicks=%s  pv=%s  buckets=%s  lag=%s\n' \
    "$(printf '%s' "${STATS}" | field totalClicks | cut -d: -f2)" \
    "$(printf '%s' "${STATS}" | grep -o '"pv":[0-9]*' | head -1 | cut -d: -f2)" \
    "$(printf '%s' "${STATS}" | grep -o '"bucket"' | wc -l | tr -d ' ')" \
    "$(printf '%s' "${STATS}" | grep -o '"lag":[0-9]*' | head -1 | cut -d: -f2)"
fi

step "9. AI report"
REPORT=$(curl -s -X POST "${BASE_URL}/api/ai/analysis" -H 'Content-Type: application/json' \
  -H "Authorization: Bearer ${TOKEN}" \
  -d "{\"shortKey\":\"${ALIAS}\",\"question\":\"这个短链最近的流量有什么变化？\"}")
if [ -n "${VERBOSE:-}" ]; then
  printf '%s\n' "${REPORT}"
else
  printf 'status=%s  findings=%s  evidence=%s\n' \
    "$(printf '%s' "${REPORT}" | field status | cut -d: -f2 | tr -d '"')" \
    "$(printf '%s' "${REPORT}" | grep -o '"evidenceIds"' | wc -l | tr -d ' ')" \
    "$(printf '%s' "${REPORT}" | grep -o '"id":"E' | wc -l | tr -d ' ')"
  printf 'summary: '
  printf '%s' "${REPORT}" | sed -n 's/.*"summary":"\([^"]*\)".*/\1/p' | sed 's/。.*/。/'
  printf '\n'
fi
