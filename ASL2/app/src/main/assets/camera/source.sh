#!/bin/bash
set -euo pipefail
umask 077
export HOME="$1" USER="$2" LOGNAME="$2"
cd "$HOME"

# The supervisor owns the entire publisher tree and its two private pipes.
# Preserve stdin explicitly for the background GStreamer source.
exec 3<&0
subscriber=
cleanup() {
    local pid
    for pid in "$subscriber" "${publisher:-}"; do
        if [ -n "$pid" ]; then kill "$pid" 2>/dev/null || true; fi
    done
    wait || true
}
trap cleanup EXIT
trap 'exit 0' TERM INT

latest_serial() {
    pw-cli ls Node 2>/dev/null | awk -F '"' -v previous="$1" -v node="asl_camera_$NG_CAMERA_FACING" '
        /^[[:space:]]*id / { serial = 0 }
        /object.serial = / { serial = $2 + 0 }
        /node.name = / && $2 == node && serial > best && serial > previous { best = serial }
        END { if (best > 0) print best }
    '
}

previous=$(latest_serial 0) || previous=
# 交接时允许旧节点短时并存，新的节点按方向重新协商宽高。
caps="video/x-raw,format=I420,width=$NG_CAMERA_WIDTH,height=$NG_CAMERA_HEIGHT,framerate=$NG_CAMERA_FPS/1"
# mode=provide 会让视频源自己驱动 PipeWire 图。转屏、换镜重连时曾在约
# 16 帧后耗尽发送缓冲，写端阻塞。让独立时钟回收缓冲，采集仍按传感器节拍。
gst-launch-1.0 -q fdsrc is-live=true do-timestamp=true blocksize=65536 ! \
    rawvideoparse format=i420 width="$NG_CAMERA_WIDTH" height="$NG_CAMERA_HEIGHT" framerate="$NG_CAMERA_FPS/1" ! \
    "$caps" ! pipewiresink mode=default sync=false async=false enable-last-sample=false use-bufferpool=true stream-properties="props,media.class=Video/Source,media.role=Camera,node.autoconnect=false,node.driver=false,priority.session=$NG_CAMERA_PRIORITY,node.name=asl_camera_$NG_CAMERA_FACING,node.description=Android-$NG_CAMERA_FACING,api.libcamera.location=$NG_CAMERA_FACING" <&3 &

publisher=$!
exec 3<&-
# Bind to the new publisher even if an older session has not finished cleanup.
# 首次安装相机应用需要重扫 GStreamer 插件，冷启动可能超过 5 秒。
for ((attempt=0; attempt<150; attempt++)); do
    serial=$(latest_serial "${previous:-0}") || serial=
    if [ -n "$serial" ]; then
        echo "PipeWire video source ready, serial=$serial" >&2
        gst-launch-1.0 -q pipewiresrc target-object="$serial" stream-properties="props,node.name=asl_camera_keepalive" ! \
            "$caps" ! fakesink sync=false async=false enable-last-sample=false &
        subscriber=$!
        break
    fi
    kill -0 "$publisher" 2>/dev/null || exit 69
    sleep .1
done
[ -n "$subscriber" ] || { echo "PipeWire video source startup timed out" >&2; exit 69; }
wait -n
