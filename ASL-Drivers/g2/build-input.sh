set -eu
cd /qa/ng-input
for proto in presentation-time xdg-shell linux-dmabuf; do
    name=$proto
    if [ "$proto" = linux-dmabuf ]; then name=linux-dmabuf-v1; fi
    xml=/usr/share/wayland-protocols/stable/$proto/$name.xml
    wayland-scanner client-header "$xml" "$name-client-protocol.h"
    wayland-scanner private-code "$xml" "$name.c"
done
cc -O2 -DNG_INPUT_QA -o input-egl wayland-egl-probe.c xdg-shell.c presentation-time.c linux-dmabuf-v1.c -pthread -lwayland-egl -lwayland-client -lEGL -lGLESv2
