#!/usr/bin/env bash
# Seeds a demo dataset: one user, one link with traffic spread over the last two windows.
# Usage: scripts/seed.sh [baseUrl] [token]
set -euo pipefail

BASE_URL="${1:-http://localhost:8080}"
TOKEN="${2:-}"
# 别名长度上限 20；带上时间戳保证脚本可重复运行
ALIAS="${3:-smartdemo$(date +%s)}"

if [[ -z "${TOKEN}" ]]; then
  # Preflight: never pretend a run happened when the service is not reachable.
if [ "$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 "${BASE_URL}/actuator/health")" != "200" ]; then
  echo "the application is not reachable at ${BASE_URL} - start it with:" >&2
  echo "  docker compose -f docker-compose.yml -f docker-compose.local.yml up -d --build" >&2
  exit 1
fi

echo "registering demo user..."
  TOKEN=$(curl -s -X POST "${BASE_URL}/api/v1/auth/register" \
    -H 'Content-Type: application/json' \
    -d '{"email":"seed@example.com","password":"password123"}' \
    | sed -n 's/.*"accessToken":"\([^"]*\)".*/\1/p')
  if [[ -z "${TOKEN}" ]]; then
    TOKEN=$(curl -s -X POST "${BASE_URL}/api/v1/auth/login" \
      -H 'Content-Type: application/json' \
      -d '{"email":"seed@example.com","password":"password123"}' \
      | sed -n 's/.*"accessToken":"\([^"]*\)".*/\1/p')
  fi
fi

echo "creating link..."
curl -s -X POST "${BASE_URL}/api/v1/urls" \
  -H 'Content-Type: application/json' \
  -H "Authorization: Bearer ${TOKEN}" \
  -d "{\"longUrl\":\"https://example.com/smartlink-demo\",\"customAlias\":\"${ALIAS}\"}"
echo

echo "generating traffic..."
for i in $(seq 1 60); do
  curl -s -o /dev/null -H 'Referer: https://twitter.com' "${BASE_URL}/${ALIAS}" || true
done

echo "waiting for consumer to catch up..."
sleep 5

echo "analytics:"
curl -s "${BASE_URL}/api/v1/urls/${ALIAS}/analytics?granularity=HOUR" \
  -H "Authorization: Bearer ${TOKEN}"
echo
echo "alias: ${ALIAS}"
echo "token: ${TOKEN}"
