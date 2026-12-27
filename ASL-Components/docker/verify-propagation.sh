#!/bin/bash
set -eu
vols=()
cleanup(){ if (("${#vols[@]}"));then docker volume rm "${vols[@]}" >/dev/null;fi; }
trap cleanup EXIT
for i in 0 1 2;do vols[i]=$(docker volume create);done
run(){
    docker run --pull never --rm --network none -v "${vols[0]}:/source" -v "${vols[1]}:/source/inner" -v "${vols[2]}:/new" -v /home/ng-attr-qa/bin:/check:ro "$@"
}
run ubuntu:24.04 bash -ec 'cp /check/attr /tmp/attr;chmod +x /tmp/attr;/tmp/attr deny'
run --cap-add SYS_ADMIN ubuntu:24.04 bash -ec '
mkdir /peer /child /source/sub
echo yes >/source/inner/pre
echo yes >/new/marker
cp /check/attr /tmp/attr;chmod +x /tmp/attr;/tmp/attr mount'
echo NG-PROP-OK
