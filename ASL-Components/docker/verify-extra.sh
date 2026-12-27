#!/bin/bash
set -eu
run(){ docker run --pull never --network none -v /home/ng-attr-qa/bin:/check:ro "$@"; }
probe='cp /check/attr /tmp/attr;chmod +x /tmp/attr;exec /tmp/attr'
run --rm ubuntu:24.04 bash -ec "$probe allow"
run --rm --cap-drop SETFCAP ubuntu:24.04 bash -ec "$probe drop"
run --rm --tmpfs /outer/mid:rw,size=4m ubuntu:24.04 bash -ec "cp /check/attr /tmp/attr;chmod +x /tmp/attr;/tmp/attr image-new;/tmp/attr named;/tmp/attr image-read"
run --rm --tmpfs /readonly:ro ubuntu:24.04 bash -ec 'test -d /readonly; if touch /readonly/file;then exit 1;fi;echo TMPFS-RO-OK'
vol=$(docker volume create)
cleanup(){
 if [ -n "${cid:-}" ];then docker logs "$cid";docker rm -f "$cid" >/dev/null;fi
 docker volume rm "$vol" >/dev/null
}
trap cleanup EXIT
cid=$(run -d --cap-add SYS_ADMIN -v "$vol:/source" ubuntu:24.04 bash -ec "mkdir /source/sub;$probe watch")
run --rm --cap-add SYS_ADMIN -v "$vol:/source" -v /new ubuntu:24.04 bash -ec "echo yes >/new/marker;$probe send"
test "$(docker wait "$cid")" = 0
echo NG-EXTRA-OK
