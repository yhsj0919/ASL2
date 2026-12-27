#!/bin/bash
# Run only against an isolated QA daemon with the ARM64 Ubuntu image loaded.
set -euo pipefail
v=$(docker volume create)
w=
cleanup(){
    docker volume rm "$v" >/dev/null
    if [ -n "$w" ]; then docker volume rm "$w" >/dev/null; fi
}
trap cleanup EXIT
w=$(docker volume create)
run(){ docker run --rm --pull never --network none "$@"; }
run -v "$v:/store" -v "$w:/src" ubuntu:24.04 bash -ec '
test "$(readlink /bin)" = usr/bin
ln -s /etc /tmp/nglink
test "$(readlink /tmp/nglink)" = /etc
cd /tmp
find /etc -maxdepth 0
find . -maxdepth 0
test "$(pwd -P)" = /tmp
echo NG-LINK-CWD-OK
echo initial >/src/test
chmod 640 /src/test
mv /src/test /store/test
test ! -e /src/test
test "$(stat -c %a /store/test)" = 640
sed -i s/initial/persistent/ /store/test
test "$(stat -c %a /store/test)" = 640
echo NG-METADATA-OK'
run --workdir /usr -e PATH=bin ubuntu:24.04 pwd | grep -x /usr
run --workdir /usr ubuntu:24.04 ./bin/pwd | grep -x /usr
echo NG-RELATIVE-OK
run -v "$v:/store:ro" ubuntu:24.04 bash -ec '
grep " /store ro " /proc/self/mountinfo
test "$(cat /store/test)" = persistent
test -r /store/test
if test -w /store/test; then exit 40; fi
if echo bad >/store/test; then exit 41; fi
if mkdir /store/child; then exit 42; fi
if rm /store/test; then exit 43; fi
cd /store
if echo bad >test; then exit 44; fi
if chmod 777 test; then exit 45; fi
test "$(cat test)" = persistent
echo NG-RO-OK'
run -v "$v:/store" ubuntu:24.04 bash -ec 'test "$(cat /store/test)" = persistent; echo ok >/store/test'
echo NG-LINUX-OK
