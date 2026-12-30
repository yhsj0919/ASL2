#!/bin/bash
# 在客体普通用户终端运行，参数是原版 fsnotifier 的绝对路径。
# 不传宿主路径、不映射测试 sysctl。独立进程经客体路径写入。
set -eu
watcher=${1:?provide an absolute path to fsnotifier}
base=$(mktemp -d "$HOME/.ng-watch.XXXXXXXX")
trap 'rm -rf -- "$base"' EXIT
mkdir "$base/root"
coproc WATCH { timeout 15 "$watcher"; }
pid=$WATCH_PID
exec 3>&"${WATCH[1]}" 4<&"${WATCH[0]}"
printf 'ROOTS\n%s\n#\n' "$base/root" >&3
read -rt 5 line <&4 && [[ $line == UNWATCHEABLE ]] || exit 1
read -rt 5 line <&4 && [[ $line == "#" ]] || exit 1
(
    printf 'test\n' >"$base/root/a"
    mv "$base/root/a" "$base/root/b"
    rm "$base/root/b"
)
for expected in CREATE:a CHANGE:a DELETE:a CREATE:b DELETE:b; do
    while :; do
        read -rt 5 event <&4
        read -rt 5 path <&4
        printf '%s %s\n' "$event" "$path"
        if [[ $event == "${expected%:*}" && $path == "$base/root/${expected#*:}" ]]; then break; fi
    done
done
printf 'EXIT\n' >&3
wait "$pid"
