#!/bin/bash
# Isolated QA daemon only. GNU tar creates the restricted directory
# without ever making the host test workspace inaccessible.
set -euo pipefail
tag="ng-dircheck:qa-$$"
tmp=$(mktemp -d)
trap 'docker image rm "$tag" >/dev/null 2>&1 || true; rm -f "$tmp/input.tar" "$tmp/saved.tar" "$tmp/layer.tar"; rmdir "$tmp/tree/private/inner" "$tmp/tree/private" "$tmp/tree" "$tmp"' EXIT
cd "$tmp"
mkdir -p tree/private/inner
tar -cf input.tar --no-recursion --mode=0755 tree
tar -rf input.tar --no-recursion --mode=0000 tree/private
tar -rf input.tar --no-recursion --mode=0555 tree/private/inner
docker import - "$tag" < input.tar
docker image save "$tag" > saved.tar
blobs=$(tar -tf saved.tar)
for blob in $blobs; do
    case "$blob" in blobs/sha256/?*|*/layer.tar) ;; *) continue ;; esac
    tar -xOf saved.tar -- "$blob" > layer.tar
    listing=$(tar -tvf layer.tar 2>/dev/null) || continue
    grep -Eq '^d--------- .* tree/private/?$' <<< "$listing" || continue
    grep -Eq '^dr-xr-xr-x .* tree/private/inner/?$' <<< "$listing" || continue
    echo NG-DIR-MODE-OK
    exit 0
done
echo "Exported layer missing expected directory modes" >&2
exit 1
