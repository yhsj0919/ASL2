#!/bin/sh
# 在融合应用相同的客体监督环境下以普通用户执行。只计默认浏览器设置事务，
# 不启动浏览器。每组都使用新的主目录，避免上一组生成的关联改变下一组耗时。
# sh xdg-browser.sh [asl|generic|both]
set -eu
umask 077

case ${1:-both} in
    asl|generic) modes=$1 ;;
    both) modes='asl generic' ;;
    *) echo 'usage: sh xdg-browser.sh [asl|generic|both]' >&2; exit 2 ;;
esac
if [ "$(id -u)" = 0 ]; then
    echo '请使用空间普通用户执行' >&2
    exit 2
fi
for tool in xdg-settings xdg-mime date mktemp; do
    command -v "$tool" >/dev/null || { echo "missing $tool" >&2; exit 2; }
done

desktop=google-chrome.desktop
work=$(mktemp -d /tmp/asl-xdg-browser.XXXXXXXX)
cleanup() {
    case "$work" in /tmp/asl-xdg-browser.????????) rm -rf -- "$work" ;; esac
}
trap cleanup 0
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

failed=0
for mode in $modes; do
    export HOME="$work/$mode"
    export XDG_CONFIG_HOME="$HOME/.config" XDG_DATA_HOME="$HOME/.local/share"
    export XDG_CACHE_HOME="$HOME/.cache" XDG_STATE_HOME="$HOME/.local/state"
    export XDG_RUNTIME_DIR="$HOME/run" TMPDIR="$HOME/tmp"
    mkdir -p "$XDG_CONFIG_HOME" "$XDG_DATA_HOME/applications" "$XDG_CACHE_HOME" \
        "$XDG_STATE_HOME" "$XDG_RUNTIME_DIR" "$TMPDIR"
    # 只读系统应用目录。隔离会话总线与显示，避免探测到另一个桌面并调用其设置服务。
    export XDG_CURRENT_DESKTOP=ASL XDG_CONFIG_DIRS=/etc/xdg
    export XDG_DATA_DIRS=/usr/local/share:/usr/share
    export DBUS_SESSION_BUS_ADDRESS="unix:path=$XDG_RUNTIME_DIR/no-bus"
    unset DISPLAY WAYLAND_DISPLAY DESKTOP DESKTOP_SESSION BROWSER KDE_FULL_SESSION \
        KDE_SESSION_VERSION GNOME_DESKTOP_SESSION_ID MATE_DESKTOP_SESSION_ID LXQT_SESSION_CONFIG DE
    if [ "$mode" = generic ]; then export DE=generic; fi

    start=$(date +%s%3N)
    rc=0
    xdg-settings set default-web-browser "$desktop" || rc=$?
    end=$(date +%s%3N)
    printf 'mode=%s set_ms=%s set_rc=%s\n' "$mode" "$((end - start))" "$rc"
    if [ "$rc" -ne 0 ]; then failed=1; fi
    # Ubuntu 的 generic 分支还注册 about、unknown，单独执行 check 会漏掉这两项。
    for mime in text/html x-scheme-handler/http x-scheme-handler/https \
        x-scheme-handler/about x-scheme-handler/unknown; do
        rc=0
        actual=$(xdg-mime query default "$mime") || rc=$?
        printf 'mode=%s mime=%s default=%s query_rc=%s\n' "$mode" "$mime" "$actual" "$rc"
        if [ "$rc" -ne 0 ] || [ "$actual" != "$desktop" ]; then failed=1; fi
    done
done
exit "$failed"
