#!/usr/bin/env bash
# Isolated acceptance space only. Never use a host or an existing Docker socket.
set -eu
umask 077
base=/tmp/ng-container16
cd "$base"
export PATH="$base/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin" GOMAXPROCS=2
unset DOCKER_HOST DOCKER_CONTEXT DOCKER_TLS_VERIFY DOCKER_CERT_PATH CONTAINERD_ADDRESS
export USER="$2" LOGNAME="$2"
if [ "$1" = engine ]; then export USER=root LOGNAME=root; fi
echo "CASE=$1 uid=$(id -u) gid=$(id -g) user=$USER"
work=/tmp/ng-c16-$USER
export HOME="$work/home" DOCKER_CONFIG="$work/config" XDG_RUNTIME_DIR="$work/run"
export XDG_CONFIG_HOME="$work/settings" XDG_DATA_HOME="$work/data" TMPDIR="$work/tmp"
if [ "$1" = cleanup ]; then
    if [ -f "$work/.ng-docker-qa" ]; then rm -rf -- "$work"; fi
    exit 0
fi
if [ ! -e "$work" ]; then mkdir -m700 "$work"; touch "$work/.ng-docker-qa"; fi
[ -f "$work/.ng-docker-qa" ] && [ ! -L "$work" ] || exit 73
mkdir -p "$HOME" "$DOCKER_CONFIG/cli-plugins" "$XDG_RUNTIME_DIR" "$XDG_CONFIG_HOME" "$XDG_DATA_HOME" "$TMPDIR"
cd "$work"
run() {
    echo "+ $*"
    local rc=0
    timeout -k 2s 8s "$@" 2>&1 || rc=$?
    echo "rc=$rc"
}
case "$1" in
    client)
        for tool in docker dockerd containerd runc rootlesskit docker-compose docker-buildx; do
            command -v "$tool"
            run "$tool" --version
        done
        for plugin in compose buildx; do
            ln -snf "$base/bin/docker-$plugin" "$DOCKER_CONFIG/cli-plugins/docker-$plugin"
        done
        run docker context create ng-check --docker "host=unix://$XDG_RUNTIME_DIR/docker.sock"
        run docker context use ng-check
        run docker context inspect ng-check --format '{{.Endpoints.docker.Host}}'
        run docker context ls
        run docker --host "unix://$XDG_RUNTIME_DIR/docker.sock" version
        run docker compose version
        run docker buildx version
        printf 'services:\n  check:\n    image: alpine:3.23\n    network_mode: none\n' > compose.yaml
        run docker compose --project-name ngcheck -f "$work/compose.yaml" config
        run docker buildx bake --print -f "$work/compose.yaml"
        run docker context use default
        run docker context rm ng-check
        ;;
    rootless)
        for tool in newuidmap newgidmap slirp4netns fuse-overlayfs; do command -v "$tool" || echo "missing=$tool"; done
        for file in /etc/subuid /etc/subgid; do
            grep "^$USER:" "$file" || echo "no-range=$file"
        done
        run rootlesskit --net=host /usr/bin/true
        run dockerd-rootless-setuptool.sh check
        run dockerd-rootless.sh --host="unix://$XDG_RUNTIME_DIR/docker.sock" --data-root="$work/engine" --exec-root="$work/exec" --pidfile="$work/daemon.pid" --storage-driver=vfs --bridge=none --iptables=false --ip6tables=false --ip-forward=false --ip-masq=false
        ;;
    engine)
        [ "$(id -u)" = 0 ]
        run dockerd --host="unix://$XDG_RUNTIME_DIR/docker.sock" --data-root="$work/engine" --exec-root="$work/exec" --pidfile="$work/daemon.pid" --storage-driver=vfs --bridge=none --iptables=false --ip6tables=false --ip-forward=false --ip-masq=false
        ;;
esac
