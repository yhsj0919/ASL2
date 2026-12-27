#!/usr/bin/env bash
# Isolated acceptance space only. Never use a host or an existing Docker socket.
set -eu
umask 077
base=/tmp/ng-container16
cd "$base"
export PATH="$base/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin" GOMAXPROCS=2 GODEBUG=asyncpreemptoff=1
unset DOCKER_HOST DOCKER_CONTEXT DOCKER_TLS_VERIFY DOCKER_CERT_PATH CONTAINERD_ADDRESS
if [ "$1" = ui-install ]; then
    [ "$(id -u)" = 0 ] || exit 72
    umask 022
    for path in /usr/local /usr/local/bin /usr/local/lib /usr/local/lib/docker /usr/local/lib/docker/cli-plugins; do
        [ ! -L "$path" ] || exit 72
        mkdir -p "$path"
    done
    for path in /usr/local/libexec /usr/local/libexec/ng-upstream; do
        [ ! -L "$path" ] || exit 72
        mkdir -p "$path"
    done
    for file in docker dockerd ctr containerd containerd-shim-runc-v2 runc docker-proxy docker-compose docker-buildx ng-oci ng-compose; do
        target=/usr/local/bin/$file
        case "$file" in
            docker) target=/usr/local/libexec/ng-upstream/docker ;;
            docker-compose) target=/usr/local/libexec/ng-upstream/docker-compose ;;
            docker-buildx) target=/usr/local/lib/docker/cli-plugins/$file ;;
            ng-compose) target=/usr/local/lib/docker/cli-plugins/docker-compose ;;
        esac
        [ -f "bin/$file" ] && [ ! -L "bin/$file" ] && [ ! -L "$target" ] || exit 72
        if [ "$file" = ng-compose ] && [ -f "$target" ] && cmp -s "$target" bin/docker-compose; then
            stage=$(mktemp /usr/local/lib/docker/cli-plugins/.ng-compose.XXXXXX)
            cp bin/ng-compose "$stage"
            chmod 755 "$stage"
            mv -f "$stage" "$target"
        fi
        if [ ! -e "$target" ]; then
            cp --no-clobber "bin/$file" "$target"
            chmod 755 "$target"
        fi
        src=$(sha256sum "bin/$file")
        dst=$(sha256sum "$target")
        [ "${src%% *}" = "${dst%% *}" ] || exit 72
        echo "installed=$dst"
    done
    # The same NG adapter dispatches the CLI and Compose. Never replace
    # a different CLI owned by the guest package manager.
    target=/usr/local/bin/docker
    [ ! -L "$target" ] || exit 72
    if [ -e "$target" ]; then
        cmp -s "$target" bin/docker || cmp -s "$target" bin/ng-compose || exit 72
    fi
    stage=$(mktemp /usr/local/bin/.ng-docker.XXXXXX)
    cp bin/ng-compose "$stage"
    chmod 755 "$stage"
    mv -f "$stage" "$target"
    cmp -s "$target" bin/ng-compose || exit 72
    exit 0
fi
if [[ "$1" = ui-* ]]; then
    export USER="$2" LOGNAME="$2" HOME="/home/$2" PATH=/usr/local/bin:/usr/bin:/bin
    [ "$(id -u)" != 0 ] && [ -S /run/docker.sock ] || exit 72
    engine() { timeout -k 1 12 docker --host unix:///run/docker.sock "$@"; }
    engine info --format '{{.ServerVersion}} {{.Driver}}'
    image=localhost/asl-ng-busybox:1
    name=asl-ng-ui-qa-51
    if [ "$1" = ui-seed ]; then
        ! engine inspect "$name" >/dev/null 2>&1 || exit 72
        ! engine image inspect "$image" >/dev/null 2>&1 || exit 72
        engine image load -i "$base/busybox.tar"
        [ "$(engine image inspect "$image" --format '{{.Id}}')" = sha256:8d0a32e9610e865b3cc248c071be252cfdc25c992c242f2e5ca41c5a8e51e3de ]
        engine create --runtime=ng --read-only --ipc=none --network host --security-opt=no-new-privileges --cap-drop ALL \
            --pull never --name "$name" --label dev.asl.ng.trial=ui-51 --annotation dev.asl.ng.inetd=18762 \
            "$image" httpd -i -h /
    elif [ "$1" = ui-check ]; then
        [ "$(engine inspect "$name" --format '{{index .Config.Labels "dev.asl.ng.trial"}}')" = ui-51 ] || exit 72
        if [ "$(engine inspect "$name" --format '{{.State.Running}}')" = true ]; then
            timeout -k 1 3 /usr/bin/bash -c 'exec 7<>/dev/tcp/127.0.0.1/18762 || exit 1; printf "GET /sample.txt HTTP/1.0\r\nHost: localhost\r\n\r\n" >&7; cat <&7'
        fi
    elif [ "$1" = ui-clean ]; then
        [ "$(engine inspect "$name" --format '{{index .Config.Labels "dev.asl.ng.trial"}}')" = ui-51 ] || exit 72
        engine rm "$name"
        engine image rm "$image"
    fi
    engine ps -a --no-trunc
    exit 0
fi
# Prepare only this trial's empty runtime directories in the test guest.
# These directories have to belong to the account running the daemon.
if [ "$1" = setup-uid ] || [ "$1" = reset-uid ]; then
    [ "$(id -u)" = 0 ] && [ "$3" -ge 10000 ] && [ "$4" -ge 10000 ] || exit 72
    [ ! -L /run ] && [ ! -L /run/containerd ] || exit 72
    for dir in /run/containerd/fifo /run/containerd/s; do
        [ ! -L "$dir" ] && [ -d "$dir" ] && [ -z "$(ls -A "$dir")" ] || exit 72
    done
    [ "$(ls -A /run/containerd)" = $'fifo\ns' ] || exit 72
    if [ "$1" = setup-uid ]; then
        python3 -B - "$3" "$4" <<'PY'
import os, sys
uid, gid = map(int, sys.argv[1:])
for path in ('/run/containerd', '/run/containerd/fifo', '/run/containerd/s'):
    os.chown(path, uid, gid, follow_symlinks=False)
    owner = os.lstat(path)
    if (owner.st_uid, owner.st_gid) != (uid, gid):
        raise RuntimeError((path, owner.st_uid, owner.st_gid))
PY
        mkdir -p "$base/fixture"
        tar -xOf "$base/hello.oci.tar" "blobs/sha256/d8505190b8aa01d04d36bdb8ece86e380de52ada8177e13f4260ec74b97dc084" \
            | tar -xOf - hello > "$base/fixture/hello"
        chmod 755 "$base/fixture/hello" "$base/fixture"
    else
        chown 0:0 /run/containerd /run/containerd/fifo /run/containerd/s
        rm -f -- "$base/fixture/hello"
        rmdir "$base/fixture"
    fi
    stat -c '%n %u %g %a' /run/containerd /run/containerd/fifo /run/containerd/s
    exit 0
fi
export USER="$2" LOGNAME="$2"
if [ "$1" = engine ] || [ "$1" = cleanup-engine ]; then export USER=root LOGNAME=root; fi
if [ "$1" = native-uid ] || [ "$1" = cleanup-uid ]; then export USER=appuid LOGNAME=appuid; fi
echo "CASE=$1 uid=$(id -u) gid=$(id -g) user=$USER"
work=/tmp/ng-c16-$USER
export HOME="$work/home" DOCKER_CONFIG="$work/config" XDG_RUNTIME_DIR="$work/run"
export XDG_CONFIG_HOME="$work/settings" XDG_DATA_HOME="$work/data" TMPDIR="$work/tmp"
if [ "$1" = cleanup ] || [ "$1" = cleanup-engine ] || [ "$1" = cleanup-uid ]; then
    if [ -f "$work/.ng-docker-qa" ] && [ ! -L "$work" ]; then rm -rf -- "$work"; fi
    [ ! -e "$work" ] && [ ! -L "$work" ] || exit 73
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
    linux-languages)
        [ "$(id -u)" != 0 ] || exit 72
        [ -s "$base/java.tar" ] && [ -s "$base/languages.tar" ] || exit 72
        # Run the same bytecode directly as the ordinary user. No daemon,
        # no OCI profile, and nothing installed into the guest system.
        native=$(mktemp -d "$work/native.XXXXXX")
        trap 'rm -rf -- "$native"' EXIT
        tar -xOf "$base/java.tar" layer.tar | tar -xf - -C "$native" usr/lib/jvm/java-21-openjdk-arm64 sample/NgCheck.class
        tar -xOf "$base/languages.tar" layer.tar | tar -xf - -C "$native" ng-c ng-cpp ng-lua ng-go
        java="$native/usr/lib/jvm/java-21-openjdk-arm64/bin/java"
        cd "$native"
        run id
        run /usr/bin/python3.14 -B -c 'print("NG-PYTHON-OK")'
        run /usr/bin/perl -e 'print "NG-PERL-OK\n"'
        run "$native/ng-c"
        run "$native/ng-cpp"
        run "$native/ng-lua" -e 'print("NG-LUA-OK",6*7)'
        ls -ld "$native/ng-go" "$java" "$native/usr/lib/jvm/java-21-openjdk-arm64/lib/libjli.so"
        direct() {
            local rc=0
            echo "+ $*"
            "$@" 2>&1 || rc=$?
            echo "rc=$rc"
        }
        direct "$native/ng-go"
        direct "$java" -version
        direct "$java" -XX:+PrintFlagsFinal -version | grep -E 'UseSVE |MaxVectorSize |^rc=|warning:'
        direct "$java" -cp "$native/sample" NgCheck
        export JAVA_HOME="$native/usr/lib/jvm/java-21-openjdk-arm64"
        export LD_LIBRARY_PATH="$JAVA_HOME/lib:$JAVA_HOME/lib/server"
        direct "$java" -cp "$native/sample" NgCheck
        if command -v node >/dev/null; then run node -e 'console.log("NG-NODE-OK")'; fi
        if command -v ruby >/dev/null; then run ruby -e 'puts "NG-RUBY-OK"'; fi
        cd "$work"
        ;;
    caps)
        "$base/bin/netcheck"
        ;;
    repeat)
        for round in {1..10}; do
            docker --version >/dev/null
            docker compose version >/dev/null
            docker buildx version >/dev/null
            echo "plugin-round=$round"
        done
        ;;
    client)
        for tool in docker dockerd containerd runc rootlesskit docker-compose; do
            command -v "$tool"
            run "$tool" --version
        done
        run docker-buildx version
        for plugin in compose buildx; do
            ln -snf "$base/bin/docker-$plugin" "$DOCKER_CONFIG/cli-plugins/docker-$plugin"
        done
        run docker context create ng-check --docker "host=unix://$XDG_RUNTIME_DIR/docker.sock"
        run docker context use ng-check
        run docker context inspect ng-check --format '{{.Endpoints.docker.Host}}'
        run docker context ls
        run docker --host "unix://$XDG_RUNTIME_DIR/docker.sock" version
        run docker --help | grep -Ei 'invalid|compose|buildx|metadata|failed|fork/exec' || true
        run docker compose version
        run docker buildx version
        printf 'services:\n  check:\n    image: alpine:3.23\n    network_mode: none\n' > compose.yaml
        run docker compose --project-name ngcheck -f "$work/compose.yaml" config
        printf 'target "default" { context = "." }\n' > docker-bake.hcl
        run docker buildx bake --print -f "$work/docker-bake.hcl"
        run docker-compose --project-name ngcheck -f "$work/compose.yaml" config
        run docker-buildx bake --print -f "$work/docker-bake.hcl"
        bundle="$work/ng-qa-$$.dockercontext"
        run docker context export ng-check "$bundle"
        run docker context use default
        run docker context rm ng-check
        run docker context import ng-copy "$bundle"
        run docker context inspect ng-copy --format '{{.Endpoints.docker.Host}}'
        run docker context rm ng-copy
        rm -f -- "$bundle"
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
    engine|native-uid)
        mode=$1
        endpoint="unix://$XDG_RUNTIME_DIR/docker.sock"
        set -- --host="$endpoint" --data-root="$work/engine" --exec-root="$work/exec" \
            --pidfile="$work/daemon.pid" --storage-driver=vfs --bridge=none \
            --iptables=false --ip6tables=false --ip-forward=false --ip-masq=false
        if [ "$mode" = engine ]; then
            [ "$(id -u)" = 0 ]
            export NG_NETLINK_MODE=loopback NG_MOUNT_VIEW=private NG_PEER_VIEW=tree
            echo "network-view=$NG_NETLINK_MODE"
        else
            [ "$(id -u)" != 0 ]
        fi
        # Separate state from the daemon's managed containerd.
        mkdir -p "$work/ctr" "$work/ctr-state"
        sock="$XDG_RUNTIME_DIR/c-$$.sock"
        config=()
        if [ "$mode" = native-uid ]; then
            printf 'version = 3\n[grpc]\nuid = %s\ngid = %s\n[ttrpc]\nuid = %s\ngid = %s\n' \
                "$(id -u)" "$(id -g)" "$(id -u)" "$(id -g)" > "$work/user.toml"
            config=(--config "$work/user.toml")
        fi
        timeout -k 3s 30s containerd "${config[@]}" --root="$work/ctr" --state="$work/ctr-state" \
            --address="$sock" --log-level=info >containerd.log 2>&1 &
        task=$!
        trap 'kill "$task" 2>/dev/null || true; wait "$task" 2>/dev/null || true' EXIT
        for _ in {1..100}; do
            if grep -q 'successfully booted' containerd.log || ! kill -0 "$task" 2>/dev/null; then break; fi
            sleep .05
        done
        if [ ! -S "$sock" ]; then tail -n 7 containerd.log; exit 76; fi
        run ctr --address "$sock" version
        run ctr --address "$sock" namespaces list
        image=localhost/asl-ng-hello:1
        client=(ctr --address "$sock" --namespace "ng-qa-$$")
        run "${client[@]}" containers list
        run "${client[@]}" images import --local --no-unpack "$base/hello.oci.tar"
        run "${client[@]}" images ls -q
        if "${client[@]}" images ls -q | grep -qxF "$image"; then
            archive="$work/export-$$.tar"
            run "${client[@]}" images export --local "$archive" "$image"
            if [ -s "$archive" ]; then
                for digest in \
                    d8505190b8aa01d04d36bdb8ece86e380de52ada8177e13f4260ec74b97dc084 \
                    478f1304788d0309e8fdbecca76262b4482722e84607f8d782e0507ca13f97d9 \
                    2fd7159c6550d6a64ba5b44b8ceef24188dc5c18ed427be903c16e66b47d0993; do
                    observed=$(tar -xOf "$archive" "blobs/sha256/$digest" | sha256sum)
                    [ "${observed%% *}" = "$digest" ] || { echo "mismatch $digest"; exit 77; }
                    echo "verified=$digest"
                done
            fi
            # Demonstrate the same ELF directly through NG. Never treat this as
            # OCI execution. The tested kernel traps containerd's native mount.
            if [ "$mode" = native-uid ]; then
                fixture="$base/fixture"
            else
                fixture="$work/rootfs-$$"
                mkdir -m700 "$fixture"
                tar -xOf "$archive" "blobs/sha256/d8505190b8aa01d04d36bdb8ece86e380de52ada8177e13f4260ec74b97dc084" \
                    | tar -xOf - hello > "$fixture/hello"
                chmod 755 "$fixture/hello"
            fi
            run "$fixture/hello"
            owner=1000:1000
            if [ "$mode" = native-uid ]; then owner="$(id -u):$(id -g)"; fi
            run "${client[@]}" containers create --rootfs --read-only --user "$owner" "$fixture" "hello-$$" /hello
            if [ "${NG_TRIAL_START_TASK:-0}" = 1 ]; then
                run "${client[@]}" tasks start "hello-$$"
                if [ "$mode" = native-uid ] && ctr run --help | grep -q -- '--null-io'; then
                    run "${client[@]}" run --null-io --rm --rootfs --read-only --user "$owner" "$fixture" "silent-$$" /hello
                fi
            fi
            run "${client[@]}" tasks list
            run "${client[@]}" containers list
            run "${client[@]}" containers remove "hello-$$"
            run "${client[@]}" images rm --sync "$image"
        fi
        for _ in {1..20}; do
            if ! "${client[@]}" content ls -q 2>/dev/null | grep -q sha256; then break; fi
            sleep .05
        done
        run ctr --address "$sock" namespaces remove "ng-qa-$$"
        if [ "$mode" = native-uid ]; then
            grep -E 'level=error|[Ss]him disconnected' containerd.log | tail -n 5 || true
            exit 0
        fi
        if [ -x "$base/bin/ng-oci" ]; then
            set -- "$@" --add-runtime="ng=$base/bin/ng-oci"
        fi
        dockerd "$@" --containerd="$sock" >engine.log 2>&1 &
        engine=$!
        trap 'kill "$engine" "$task" 2>/dev/null || true; wait "$engine" "$task" 2>/dev/null || true' EXIT
        for _ in {1..60}; do
            if grep -q 'API listen' engine.log || ! kill -0 "$engine" 2>/dev/null; then break; fi
            sleep .05
        done
        grep -E 'listening|panic:|failed to start|API listen|initial namespace|level=error|network controller' engine.log || tail -n 8 engine.log
        if grep -q 'API listen' engine.log; then
            run docker -H "$endpoint" version
            run docker -H "$endpoint" ps -a
            run docker -H "$endpoint" info --format '{{.ServerVersion}} {{.Driver}} {{.Containers}}'
            run docker -H "$endpoint" images
            run docker -H "$endpoint" network ls
            run docker -H "$endpoint" volume create "ng-qa-$$"
            run docker -H "$endpoint" volume inspect "ng-qa-$$" --format '{{.Name}} {{.Driver}}'
            run docker -H "$endpoint" volume rm "ng-qa-$$"
            # VFS uses the classic docker-save manifest. Keep exactly the
            # same executable, OCI config and filesystem blob as ctr.
            mkdir -p "$work/input"
            tar -xf "$base/hello.oci.tar" -C "$work/input"
            printf '%s\n' '[{"Config":"blobs/sha256/478f1304788d0309e8fdbecca76262b4482722e84607f8d782e0507ca13f97d9","RepoTags":["localhost/asl-ng-hello:1"],"Layers":["blobs/sha256/d8505190b8aa01d04d36bdb8ece86e380de52ada8177e13f4260ec74b97dc084"]}]' > "$work/input/manifest.json"
            tar -cf "$work/hello.docker.tar" -C "$work/input" manifest.json blobs
            run docker -H "$endpoint" image load -i "$work/hello.docker.tar"
            if docker -H "$endpoint" image inspect "$image" >/dev/null 2>&1; then
                run docker -H "$endpoint" image inspect "$image" --format '{{.Os}}/{{.Architecture}} {{.Id}}'
                run docker -H "$endpoint" image save -o "$work/saved.tar" "$image"
                run docker -H "$endpoint" create --pull=never --network none --name "ng-hello-$$" "$image"
                if docker -H "$endpoint" container inspect "ng-hello-$$" >/dev/null 2>&1; then
                    if [ "$image" = localhost/asl-ng-hello:1 ]; then
                        run docker -H "$endpoint" start -a "ng-hello-$$"
                    fi
                    run docker -H "$endpoint" ps -a
                    run docker -H "$endpoint" rm "ng-hello-$$"
                fi
                if [ -x "$base/bin/ng-oci" ] && [ "$image" = localhost/asl-ng-hello:1 ]; then
                    # Docker "none" still bind-mounts a netns FD. NG's offline
                    # batch runtime installs a kernel socket deny filter before
                    # exec. "host" requests no Docker network provisioning.
                    run docker -H "$endpoint" run --pull=never --name "ng-oci-$$" --runtime=ng \
                        --read-only --ipc=none --network host --security-opt=no-new-privileges --cap-drop ALL "$image"
                    run docker -H "$endpoint" inspect --format '{{.State.Status}} {{.State.ExitCode}} {{.State.Error}}' "ng-oci-$$"
                    run docker -H "$endpoint" logs "ng-oci-$$"
                    run docker -H "$endpoint" rm "ng-oci-$$"
                    if [ -s "$base/busybox.tar" ]; then
                        busy=localhost/asl-ng-busybox:1
                        run docker -H "$endpoint" image load -i "$base/busybox.tar"
                        opts=(docker -H "$endpoint" run --rm --pull=never --runtime=ng --read-only --ipc=none
                            --network host --security-opt=no-new-privileges --cap-drop ALL "$busy")
                        run "${opts[@]}" echo NG-BUSYBOX-OK
                        run "${opts[@]}" id -u
                        run "${opts[@]}" id -g
                        run "${opts[@]}" cat /sample.txt
                        run "${opts[@]}" sh -c 'exit 37'
                        run "${opts[@]}" wget -T 1 -O - http://127.0.0.1:9/
                        port=18761
                        server="ng-http-$$"
                        run docker -H "$endpoint" run -d --pull=never --name "$server" --runtime=ng --read-only \
                            --ipc=none --network host --security-opt=no-new-privileges --cap-drop ALL \
                            --annotation "dev.asl.ng.inetd=$port" "$busy" httpd -i -h /
                        sleep .15
                        if [ "$(docker -H "$endpoint" inspect --format '{{.State.Running}}' "$server" 2>/dev/null || true)" = true ]; then
                            echo "NG_HTTP_READY"
                            run /usr/bin/bash -c 'exec 7<>/dev/tcp/127.0.0.1/18761 || exit 1; printf "GET /sample.txt HTTP/1.0\r\nHost: localhost\r\n\r\n" >&7; cat <&7'
                            sleep .6
                            run docker -H "$endpoint" stop -t 2 "$server"
                            echo "NG_HTTP_STOPPED"
                        fi
                        run docker -H "$endpoint" logs "$server"
                        run docker -H "$endpoint" inspect --format '{{.State.Status}} {{.State.ExitCode}} {{.State.Error}}' "$server"
                        run docker -H "$endpoint" rm "$server"
                        ln -snf "$base/bin/docker-compose" "$DOCKER_CONFIG/cli-plugins/docker-compose"
                        cat > "$work/compose.yaml" <<'YAML'
#NG_COMPOSE_FIXTURE
YAML
                        echo COMPOSE_BEGIN
                        compose=(docker -H "$endpoint" compose --project-name "ng-qa-$$" --file "$work/compose.yaml")
                        run "${compose[@]}" config --images
                        run "${compose[@]}" up --pull never --no-build -d
                        run "${compose[@]}" ps
                        if [ -n "$("${compose[@]}" ps --status running -q 2>/dev/null || true)" ]; then
                            echo "NG_HTTP_READY"
                            run /usr/bin/bash -c 'exec 7<>/dev/tcp/127.0.0.1/18761 || exit 1; printf "GET /sample.txt HTTP/1.0\r\nHost: localhost\r\n\r\n" >&7; cat <&7'
                            sleep .3
                        fi
                        run "${compose[@]}" down --timeout 2
                        echo NG_HTTP_STOPPED
                        echo COMPOSE_END
                        run docker -H "$endpoint" image rm "$busy"
                    fi
                fi
                run docker -H "$endpoint" image rm "$image"
                if [ -s "$work/saved.tar" ]; then
                    run docker -H "$endpoint" image load -i "$work/saved.tar"
                    run docker -H "$endpoint" image inspect "$image" --format 'reloaded={{.Id}}'
                    run docker -H "$endpoint" image rm "$image"
                fi
                if [ -s "$base/languages.tar" ] && [ -x "$base/bin/ng-oci" ]; then
                    img=localhost/asl-ng-langs:1
                    run docker -H "$endpoint" image load -i "$base/languages.tar"
                    lang=(docker -H "$endpoint" run --rm --pull=never --runtime=ng --read-only --ipc=none --network host --security-opt=no-new-privileges --cap-drop ALL)
                    run "${lang[@]}" --entrypoint /ng-c "$img"
                    run "${lang[@]}" --entrypoint /ng-cpp "$img"
                    run "${lang[@]}" --entrypoint /ng-lua "$img" -e 'print("NG-LUA-OK",6*7)'
                    run "${lang[@]}" -e GOTRACEBACK=none --entrypoint /ng-go "$img"
                    run "${lang[@]}" --entrypoint /python3.14 "$img" -c 'print("NG-PYTHON-OK")'
                    run "${lang[@]}" --entrypoint /perl "$img" -e 'print "NG-PERL-OK\n"'
                    run docker -H "$endpoint" image rm "$img"
                fi
                if [ -s "$base/java.tar" ] && [ -x "$base/bin/ng-oci" ]; then
                    jre=localhost/asl-ng-jre:21
                    echo JRE_BEGIN
                    run docker -H "$endpoint" image load -i "$base/java.tar"
                    run docker -H "$endpoint" image inspect "$jre" --format '{{.Os}}/{{.Architecture}} {{.Id}}'
                    run docker -H "$endpoint" run --rm --pull=never --runtime=ng --network host --read-only \
                        --ipc=none --security-opt=no-new-privileges --cap-drop ALL "$jre"
                    echo JVM_CPU_BEGIN
                    run docker -H "$endpoint" run --rm --pull=never --runtime=ng --network host --read-only \
                        --ipc=none --security-opt=no-new-privileges --cap-drop ALL "$jre" -XX:+PrintFlagsFinal -version \
                        | grep -E 'UseSVE |MaxVectorSize |^rc=|warning:|^Error'
                    echo JVM_CPU_END
                    run docker -H "$endpoint" image rm "$jre"
                    echo JRE_END
                fi
            fi
        fi
        kill "$engine" 2>/dev/null || true
        code=0
        wait "$engine" 2>/dev/null || code=$?
        trap 'kill "$task" 2>/dev/null || true; wait "$task" 2>/dev/null || true' EXIT
        echo "daemon-exit=$code"
        grep -E 'SIGSYS|Daemon shutdown|failed to (shutdown|unmount)|[Ss]hutdown complete' engine.log || true
        ;;
esac
