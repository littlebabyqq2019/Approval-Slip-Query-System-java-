#!/bin/bash
set -uo pipefail

B_HOST="${B_HOST:?请设置 B_HOST（B 电脑网卡2 的 IP）}"
SETTINGS=/app/data/sync_settings.json
TRIGGER=/app/data/sync_trigger

# 首次运行写入默认设置，避免读取不存在的文件
if [ ! -f "$SETTINGS" ]; then
  cat > "$SETTINGS" <<EOF
{"intervalMinutes":15,"yearMode":"auto","year":$(date +%Y),"autoSwitch":true}
EOF
fi

# 用 sed 读取，未匹配时返回 0，避免 pipefail 导致脚本退出
json_str() {
  [ -f "$2" ] || return 0
  sed -n 's/.*"'"$1"'"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' "$2" | head -1
}
json_int() {
  [ -f "$2" ] || return 0
  sed -n 's/.*"'"$1"'"[[:space:]]*:[[:space:]]*\([0-9][0-9]*\).*/\1/p' "$2" | head -1
}

read_settings() {
  local mode year minutes
  mode="$(json_str yearMode "$SETTINGS")"
  year="$(json_int year "$SETTINGS")"
  minutes="$(json_int intervalMinutes "$SETTINGS")"
  if [ -z "$minutes" ]; then
    INTERVAL="${SYNC_INTERVAL:-900}"
  else
    if [ "$minutes" -lt 1 ]; then minutes=1; fi
    if [ "$minutes" -gt 120 ]; then minutes=120; fi
    INTERVAL=$((minutes * 60))
  fi
  if [ "$mode" = "manual" ] && [[ "$year" =~ ^[0-9]{4}$ ]]; then
    YEAR="$year"
  else
    YEAR="$(date +%Y)"
  fi
}

# 本地缓存 H2 服务：数据落到 /app/data（挂载到宿主机 data 目录）
java -cp /app/h2-1.4.200.jar org.h2.tools.Server \
  -tcp -tcpPort 9093 -tcpAllowOthers -ifNotExists -baseDir /app/data &
H2_PID=$!
trap 'kill "$H2_PID" 2>/dev/null || true' EXIT

sleep 3
read_settings
echo "H2 缓存服务已启动：9093，baseDir=/app/data，同步年度=${YEAR}，间隔=${INTERVAL}s"

NEXT_RUN=0
while true; do
  read_settings
  NOW="$(date +%s)"
  if [ -f "$TRIGGER" ]; then
    rm -f "$TRIGGER"
    echo "===== $(date '+%F %T') 手动触发同步 ====="
    NEXT_RUN=0
  fi
  if [ "$NOW" -ge "$NEXT_RUN" ]; then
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
    echo "===== $(date '+%F %T') 开始同步（年度=${YEAR}，间隔=${INTERVAL}s） ====="
    (cd /app && java -cp "/app/h2-1.4.200.jar:/app/sync-classes" H2CacheSync) || true
    NEXT_RUN=$(( $(date +%s) + INTERVAL ))
  fi
  LEFT=$(( NEXT_RUN - $(date +%s) ))
  if [ "$LEFT" -gt 5 ]; then LEFT=5; fi
  if [ "$LEFT" -lt 1 ]; then LEFT=1; fi
  sleep "$LEFT"
done
