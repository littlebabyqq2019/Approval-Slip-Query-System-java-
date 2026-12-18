#!/bin/bash
set -euo pipefail

B_HOST="${B_HOST:?请设置 B_HOST（B 电脑网卡2 的 IP）}"
INTERVAL="${SYNC_INTERVAL:-900}"
YEAR="${CURRENT_YEAR:-$(date +%Y)}"

cat > /app/sync-config.properties <<EOF
remote.host=${B_HOST}
remote.port=9092
remote.user=sa
remote.password=
local.url.prefix=jdbc:h2:tcp://127.0.0.1:9093/./
local.user=sa
local.password=
years=${YEAR}
EOF

cd /app

# 本地缓存 H2 服务：数据落到 /app/data（挂载到宿主机 data 目录）
java -cp /app/h2-1.4.200.jar org.h2.tools.Server \
  -tcp -tcpPort 9093 -tcpAllowOthers -ifNotExists -baseDir /app/data &
H2_PID=$!
trap 'kill "$H2_PID" 2>/dev/null || true' EXIT

sleep 3
echo "H2 缓存服务已启动：9093，baseDir=/app/data，同步年度=${YEAR}，间隔=${INTERVAL}s"

while true; do
  echo "===== $(date '+%F %T') 开始同步 ====="
  java -cp "/app/h2-1.4.200.jar:/app/sync-classes" H2CacheSync || true
  echo "===== $(date '+%F %T') 同步结束，${INTERVAL} 秒后再次同步 ====="
  sleep "$INTERVAL"
done
