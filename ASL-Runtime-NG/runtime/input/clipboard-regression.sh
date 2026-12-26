set -eu
distro=$1
case "$distro" in debian|fedora) ;; *) exit 2 ;; esac
. /etc/os-release
test "$ID" = "$distro"
qa=/tmp/ng-clipboard-qa
cube=
owner=
cleanup() {
    if [ -n "$owner" ]; then kill "$owner" 2>/dev/null || true; fi
    if [ -n "$cube" ]; then kill "$cube" 2>/dev/null || true; fi
    wait
}
trap cleanup EXIT
trap 'exit 143' TERM INT HUP
"$qa/vkcube" --wsi wayland --width 800 --height 600 >"$qa/cube.log" 2>&1 &
cube=$!
expected="Android-$distro-剪贴板"
for attempt in $(seq 1 40); do
    received=$(timeout 1 "$qa/wl-paste" --no-newline --type 'text/plain;charset=utf-8' 2>/dev/null || true)
    if [ "$received" = "$expected" ]; then break; fi
    sleep .15
done
if [ "$received" != "$expected" ]; then
    printf '%s Android to Linux FAIL\n' "$distro"
    exit 1
fi
kill -0 "$cube"
printf '%s Android to Linux PASS\n' "$distro"
"$qa/wl-copy" --foreground --type 'text/plain;charset=utf-8' "Linux-$distro-回传" &
owner=$!
sleep 2
