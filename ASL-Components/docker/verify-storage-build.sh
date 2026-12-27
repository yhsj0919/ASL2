#!/bin/bash
set -euo pipefail
base=/run/asl-docker
work=$(mktemp -d "$base/native.XXXXXXXX")
ns=${work##*/}
nd(){ docker -H "unix://$work/d.sock" "$@"; }
mounted=0
cleanup(){
 if ((mounted));then umount "$work/merged" && mounted=0;fi
 docker -H "unix://$base/daemon.sock" image rm "ng-check:$ns" >/dev/null 2>&1 || :
 nd builder prune -af || :
 nd image rm ng-check:$ns ubuntu:24.04 >/dev/null 2>&1 || :
 kill "$daemon" 2>/dev/null || :
 wait "$daemon" || :
 ctr -a "$base/ctr.sock" namespaces rm "$ns" 2>/dev/null || :
 ctr -a "$base/ctr.sock" namespaces rm "$ns-p" 2>/dev/null || :
 tail -8 "$work/log"
 ((mounted==0)) || return 1
 case "$work" in /run/asl-docker/native.????????) rm -rf -- "$work";; esac
}
PATH="$base/build-bin:$PATH" NG_NETLINK_MODE=loopback NG_MOUNT_VIEW=private NG_PEER_VIEW=tree GOMAXPROCS=2 GODEBUG=asyncpreemptoff=1 dockerd --config-file="$base/daemon.json" --containerd="$base/ctr.sock" --containerd-namespace="$ns" --containerd-plugins-namespace="$ns-p" --host="unix://$work/d.sock" --group="$(id -gn)" --data-root="$work/data" --exec-root="$work/exec" --pidfile="$work/pid" --storage-driver=native --feature containerd-snapshotter=true --bridge=none --iptables=false --ip6tables=false --ip-forward=false --ip-masq=false --add-runtime=ng=/usr/local/bin/ng-oci --default-runtime=ng --no-new-privileges >"$work/log" 2>&1 &
daemon=$!
trap cleanup EXIT
for i in {1..80};do test -f "$work/log" && grep -q 'API listen' "$work/log" && break;kill -0 "$daemon" || break;sleep .1;done
driver=$(nd info --format '{{.Driver}} {{.DriverStatus}}')
echo "$driver"
[[ "$driver" == "native "*io.containerd.snapshotter.v1* ]]
docker save ubuntu:24.04 >"$work/img"
nd load -i "$work/img"
mkdir "$work/src"
echo "$ns" >"$work/src/input"
cat >"$work/src/Dockerfile" <<EOF
FROM ubuntu:24.04
WORKDIR /project-$ns
COPY input .
RUN --mount=type=tmpfs,target=/scratch cp input /scratch/a && cat /scratch/a > result
CMD ["cat","result"]
EOF
export DOCKER_BUILDKIT=1 BUILDKIT_PROGRESS=plain
measure(){
 local backend=$1
 shift
 local start end pass
 for pass in cold warm;do
   start=$(date +%s%N)
   "$@" build --network=host -t "ng-check:$ns" "$work/src" >"$work/$backend-$pass" 2>&1 || { tail -24 "$work/$backend-$pass";return 1; }
   end=$(date +%s%N)
   grep -E 'CACHED|RUN |exporting|writing image' "$work/$backend-$pass" || :
   if [[ "$pass" = cold ]];then
     grep -q 'RUN .*scratch' "$work/$backend-$pass"
   else
     grep -q 'CACHED' "$work/$backend-$pass"
   fi
   echo "TIME $backend $pass $(((end-start)/1000000)) ms"
 done
 test "$("$@" run --rm --pull never --network none "ng-check:$ns")" = "$ns"
 echo "RUN-OK $backend"
}
vfs(){ docker -H "unix://$base/daemon.sock" "$@"; }
checkpoint(){
 echo "DISK $1 $ns"
 for _ in {1..450};do
   if test -f "$work/$1.ready";then return;fi
   sleep .1
 done
 return 1
}
cd "$work"
mkdir lower upper diff merged
echo initial >lower/token
if mount -t overlay overlay -o "lowerdir=$work/lower,upperdir=$work/upper,workdir=$work/diff" "$work/merged";then
 mounted=1
 test "$(cat merged/token)" = initial
 echo changed >merged/token
 test "$(cat lower/token)" = initial
 test "$(cat upper/token)" = changed
 umount "$work/merged"
 mounted=0
 echo OVERLAY-COW-OK
else
 echo OVERLAY-UNAVAILABLE
fi
ctr -a "$base/ctr.sock" plugins ls | grep -E 'snapshotter.*(overlayfs|native)' || :
test "$(vfs info --format '{{.Driver}}')" = vfs
checkpoint start
measure native nd
checkpoint afterNative
measure vfs vfs
checkpoint afterVfs
echo NG-BENCH-OK
