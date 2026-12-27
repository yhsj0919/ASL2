#!/bin/bash
# Run against an isolated daemon with verify-attrs.c compiled to /home/ng-attr-qa/bin/attr.
set -eu
volumes=()
cleanup(){
    if (("${#volumes[@]}")); then docker volume rm "${volumes[@]}" >/dev/null; fi
}
trap cleanup EXIT
for i in 0 1 2; do volumes[i]=$(docker volume create); done
run(){
    docker run --user "${2:-0:0}" --network none --rm --pull never \
        -v "${volumes[0]}:/outer:ro" -v "${volumes[1]}:/outer/mid" \
        -v "${volumes[2]}:/outer/mid/inner:ro" -v /home/ng-attr-qa/bin:/check:ro \
        ubuntu:24.04 bash -ec "$1"
}
run '
test ! -w /outer
echo data >/outer/mid/ok
cd /outer/mid/inner
test "$(cat ../ok)" = data
cp /check/attr /tmp/attr
chmod +x /tmp/attr
/tmp/attr'
run 'test "$(cat /outer/mid/file)" = safe; if echo bad >/outer/mid/file; then exit 5; fi' 1234:1234
run 'if cat /outer/mid/file 2>/tmp/denial; then exit 6; fi
grep -q "Permission denied" /tmp/denial' 1235:1235
run '
cp /check/attr /tmp/attr
chmod +x /tmp/attr
cp -a /outer/mid/file /tmp/saved
/tmp/attr again
cp -a /tmp/saved /outer/mid/copy
mv /outer/mid/copy /outer/mid/file
/tmp/attr again'
echo NG-ACL-OK
