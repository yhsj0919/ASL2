#!/bin/bash
set -euo pipefail

# The supervisor owns the entire publisher tree and its two private pipes.
# Preserve stdin explicitly for the background GStreamer source.
exec 3<&0
subscriber=
cleanup() {
    local pid
    for pid in "$subscriber" "${monitor:-}" "${publisher:-}" "${wp_pid:-}" "$pw_pid"; do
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

latest_serial() {
    pw-cli ls Node 2>/dev/null | awk -F '"' -v previous="$1" '
        /^[[:space:]]*id / { serial = 0 }
        /object.serial = / { serial = $2 + 0 }
        /node.name = "asl_camera"/ && serial > best && serial > previous { best = serial }
        END { if (best > 0) print best }
    '
}

previous=$(latest_serial 0) || previous=
wireplumber &
wp_pid=$!
gst-launch-1.0 -q fdsrc is-live=true do-timestamp=true ! jpegparse ! jpegdec ! videoconvert ! \
    videorate ! video/x-raw,format=YUY2,framerate=10/1 ! pipewiresink mode=provide sync=false use-bufferpool=true stream-properties='props,media.class=Video/Source,media.role=Camera,node.name=asl_camera,node.description=Android-Camera' <&3 &

publisher=$!
exec 3<&-
# Bind to the new publisher even if an older session has not finished cleanup.
for ((attempt=0; attempt<50; attempt++)); do
    serial=$(latest_serial "${previous:-0}") || serial=
    if [ -n "$serial" ]; then
        gst-launch-1.0 -q pipewiresrc target-object="$serial" stream-properties="props,node.name=asl_camera_keepalive" ! \
            video/x-raw,format=YUY2,framerate=10/1 ! fakesink sync=false async=false &
        subscriber=$!
        break
    fi
    kill -0 "$publisher" 2>/dev/null || exit 69
    sleep .1
done
[ -n "$subscriber" ] || exit 69
python3 -u -c "$1" &
monitor=$!
wait -n
