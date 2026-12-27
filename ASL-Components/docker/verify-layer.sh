#!/bin/bash
set -euo pipefail
tag="ng-layer-qa:$$"
name="ng-layer-qa-$$"
second="ng-layer-qa:delta-$$"
flat="ng-layer-qa:flat-$$"
tmp=$(mktemp -d)
cleanup(){
    docker rm -f "$name" >/dev/null 2>&1 || :
    docker image rm "$flat" "$second" "$tag" >/dev/null 2>&1 || :
    rm -f "$tmp/image.tar" "$tmp/root.tar"
    rmdir "$tmp"
}
trap cleanup EXIT
docker run --name "$name" --network none --pull never -v /home/ng-attr-qa/bin:/check:ro ubuntu:24.04 bash -ec '
mkdir -p /outer/mid
cp /check/attr /tmp/attr
chmod +x /tmp/attr
/tmp/attr image-new'
docker commit "$name" "$tag"
docker rm "$name"
docker run --rm --network none "$tag" /tmp/attr image-read
docker run --name "$name" --network none "$tag" /tmp/attr image-change
docker commit "$name" "$second"
docker export "$name" > "$tmp/root.tar"
docker rm "$name"
docker import - "$flat" < "$tmp/root.tar"
docker run --rm --network none "$flat" /tmp/attr image-final
echo NG-FLAT-OK
docker save "$tag" "$second" > "$tmp/image.tar"
docker image rm "$second" "$tag"
docker load < "$tmp/image.tar"
docker run --rm --network none "$tag" /tmp/attr image-read
docker run --rm --network none "$second" /tmp/attr image-final
echo NG-LAYER-OK
