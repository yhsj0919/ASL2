#!/bin/bash
set -euo pipefail

# 切换镜头时保留 PipeWire 核心，避免每个客户端都要重新连接。
cleanup() {
    for pid in "${monitor:-}" "${wp_pid:-}" "$pw_pid"; do
        if [ -n "$pid" ]; then kill "$pid" 2>/dev/null || true; fi
    done
    wait || true
}
pipewire &
pw_pid=$!
trap cleanup EXIT
trap 'exit 0' TERM INT

for ((attempt=0; attempt<50; attempt++)); do
    if pw-cli info 0 >/dev/null 2>&1; then break; fi
    sleep .1
done
pw-cli info 0 >/dev/null

wireplumber &
wp_pid=$!
python3 -u -c "$1" &
monitor=$!
echo ASL_CAMERA_BUS_READY
wait -n
