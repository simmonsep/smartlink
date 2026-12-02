#!/usr/bin/env bash
# Machine A: prepare the instance that machine B will hammer.
#
#   bash scripts/capacity-prepare.sh
#
# Starts a dedicated instance on port 18083 (published on all interfaces so the second machine can reach
# it), seeds a short code, then prints everything the second machine needs: the LAN address, the short
# code and the firewall command. Run scripts/capacity-server-collector.sh in a second window afterwards.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PORT="${PORT:-18083}"
NAME="${NAME:-smartlink-cap}"
BASE_URL="${BASE_URL:-http://localhost:8080}"

cd "${REPO_ROOT}"

if [ ! -d bench-remote ]; then
  echo "bench-remote/ is missing; run this from the repository" >&2
  exit 1
fi

# The app image is "<compose project>-app".
PROJECT="$(docker compose config --format json 2>/dev/null | python -c "import json,sys; print(json.load(sys.stdin)['name'])" 2>/dev/null || true)"
if [ -z "${PROJECT}" ]; then
  echo "could not read the compose project name" >&2
  exit 1
fi
IMAGE="${IMAGE:-${PROJECT}-app}"

NETWORK="${NETWORK:-$(docker compose config --format json 2>/dev/null | python -c "import json,sys; d=json.load(sys.stdin); nets=d.get('networks') or {}; print(next(iter(nets.values())).get('name',''))" 2>/dev/null || true)}"
if [ -z "${NETWORK}" ]; then
  echo "could not read the compose network name" >&2
  exit 1
fi

echo "== 1. 确认依赖服务在运行 =="
for service in postgres redis kafka; do
  state="$(docker compose ps --format '{{.State}}' "${service}" 2>/dev/null | head -1)"
  if [ "${state}" != "running" ]; then
    echo "  ${service} 没有运行，先执行："
    echo "  docker compose -f docker-compose.yml -f docker-compose.local.yml up -d"
    exit 1
  fi
  echo "  ${service}: running"
done

echo
echo "== 2. 启动压测实例（端口 ${PORT}，对局域网开放）=="
docker rm -f "${NAME}" >/dev/null 2>&1 || true
docker run -d --name "${NAME}" --network "${NETWORK}" -p "${PORT}:8080" \
  -e SPRING_PROFILES_ACTIVE=docker \
  -e APP_RATELIMIT_REDIRECT_CAPACITY=100000000 \
  -e EVENT_TOPIC=smartlink.url-clicks.capacity \
  -e KAFKA_CONSUMER_GROUP=smartlink-stats-capacity \
  -e AI_PROVIDER=none -e AI_MODE=offline \
  "${IMAGE}" >/dev/null

for _ in $(seq 1 40); do
  if [ "$(curl -s -o /dev/null -w '%{http_code}' --max-time 3 "http://localhost:${PORT}/actuator/health")" = "200" ]; then
    echo "  实例已就绪: http://localhost:${PORT}"
    break
  fi
  sleep 3
done
if [ "$(curl -s -o /dev/null -w '%{http_code}' --max-time 3 "http://localhost:${PORT}/actuator/health")" != "200" ]; then
  echo "  实例没有起来，查看日志: docker logs ${NAME}" >&2
  exit 1
fi

echo
echo "== 3. 造一个热短码（走压测实例，避免污染主实例的消费组）=="
ALIAS="cap$(date +%s)"
TOKEN="$(curl -s -X POST "http://localhost:${PORT}/api/v1/auth/register" -H 'Content-Type: application/json' \
  -d "{\"email\":\"${ALIAS}@example.com\",\"password\":\"password123\"}" \
  | sed -n 's/.*"accessToken":"\([^"]*\)".*/\1/p')"
curl -s -o /dev/null -X POST "http://localhost:${PORT}/api/v1/urls" -H 'Content-Type: application/json' \
  -H "Authorization: Bearer ${TOKEN}" \
  -d "{\"longUrl\":\"https://example.com/${ALIAS}\",\"customAlias\":\"${ALIAS}\"}"
for _ in $(seq 1 5); do curl -s -o /dev/null "http://localhost:${PORT}/${ALIAS}"; done
sleep 3
echo "  短码: ${ALIAS}"

echo
echo "== 4. 局域网地址 =="
# 本机常有多个网卡（Wi-Fi、手机热点、VMware、WSL）。只打印一个地址会误导，所以全部列出并标注出口网卡；
# 第二台电脑必须连在"下面某一个地址所在的网络"里。
LAN_IP="$(python -c "import socket
s=socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
try:
    s.connect(('8.8.8.8',80)); print(s.getsockname()[0])
except OSError:
    print('')
finally:
    s.close()")"
echo "  出口网卡（默认路由）: ${LAN_IP:-未识别}"
echo "  全部网卡（第二台电脑要连的是下面某一个所在的网络）:"
python -c "
import subprocess, re
output = subprocess.run(['ipconfig'], capture_output=True, text=True, encoding='gbk', errors='replace').stdout
adapter = None
for line in output.splitlines():
    stripped = line.strip()
    if stripped.endswith(':') and ('适配器' in stripped or 'adapter' in stripped.lower()):
        adapter = stripped.rstrip(':').strip()
    match = re.search(r'IPv4[^:]*:\s*([0-9.]+)', line)
    if match and adapter:
        address = match.group(1)
        if address.startswith(('127.', '169.254.')):
            continue
        print('    %-16s %s' % (address, adapter))
"

echo
echo "== 5. 从本机通过局域网地址自测（验证端口确实对外监听）=="
if [ -n "${LAN_IP}" ]; then
  echo "  健康检查: $(curl -s -o /dev/null -w '%{http_code}' --max-time 5 "http://${LAN_IP}:${PORT}/actuator/health")"
  echo "  跳转:     $(curl -s -o /dev/null -w '%{http_code}' --max-time 5 "http://${LAN_IP}:${PORT}/${ALIAS}")"
fi

echo
echo "============================================================"
echo " 第一台电脑已就绪"
echo "============================================================"
echo " 局域网地址 : ${LAN_IP}"
echo " 端口       : ${PORT}"
echo " 短码       : ${ALIAS}"
echo
echo " 接下来两件事："
echo
echo " ① 放行防火墙（需要管理员权限的 PowerShell，执行一次即可）："
echo "    New-NetFirewallRule -DisplayName \"SmartLink 压测 ${PORT}\" -Direction Inbound -Protocol TCP -LocalPort ${PORT} -Action Allow"
echo
echo " ② 另开一个窗口采集服务端指标（第二台电脑开始压测时它要有数据）："
echo "    TARGET_PORT=${PORT} bash scripts/capacity-server-collector.sh 300"
echo
echo " ③ 把 bench-remote 整个文件夹拷到第二台电脑，双击 run-bench.bat"
echo "============================================================"
