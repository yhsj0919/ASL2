#!/bin/bash
set -euo pipefail
base=/run/asl-docker
work=$(mktemp -d "$base/native.XXXXXXXX")
ns=${work##*/}
nd(){ docker -H "unix://$work/d.sock" "$@"; }
cleanup(){
 nd image rm ubuntu:24.04 >/dev/null 2>&1 || :
 kill "$daemon" 2>/dev/null || :
 wait "$daemon" || :
 ctr -a "$base/ctr.sock" namespaces rm "$ns" 2>/dev/null || :
 ctr -a "$base/ctr.sock" namespaces rm "$ns-p" 2>/dev/null || :
 tail -8 "$work/log"
 case "$work" in /run/asl-docker/native.????????) rm -rf -- "$work";; esac
}
NG_NETLINK_MODE=loopback NG_MOUNT_VIEW=private NG_PEER_VIEW=tree GOMAXPROCS=2 GODEBUG=asyncpreemptoff=1 dockerd --config-file="$base/daemon.json" --containerd="$base/ctr.sock" --containerd-namespace="$ns" --containerd-plugins-namespace="$ns-p" --host="unix://$work/d.sock" --group="$(id -gn)" --data-root="$work/data" --exec-root="$work/exec" --pidfile="$work/pid" --storage-driver=native --feature containerd-snapshotter=true --bridge=none --iptables=false --ip6tables=false --ip-forward=false --ip-masq=false --add-runtime=ng=/usr/local/bin/ng-oci --default-runtime=ng --no-new-privileges >"$work/log" 2>&1 &
daemon=$!
trap cleanup EXIT
for i in {1..80};do test -f "$work/log" && grep -q 'API listen' "$work/log" && break;kill -0 "$daemon" || break;sleep .1;done
driver=$(nd info --format '{{.Driver}} {{.DriverStatus}}')
echo "$driver"
[[ "$driver" == "native "*io.containerd.snapshotter.v1* ]]
docker save ubuntu:24.04 >"$work/img"
nd load -i "$work/img"
nd run --rm --pull never --network none ubuntu:24.04 /bin/bash -ec 'echo native >/tmp/test;test "$(cat /tmp/test)" = native;echo NG-NATIVE-WRITE'
echo NG-NATIVE-OK
