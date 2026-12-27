#!/bin/bash
set -euo pipefail
here=$(cd -- "$(dirname -- "$0")" && pwd)
out=${1:?output directory required}
mkdir -p "$out"
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
# Link against the name assigned to the unmodified bundled GLVND library.
# Only the dependency name from this link input is needed at runtime.
cc=${CC:-cc}
"$cc" -shared -nostdlib -x c /dev/null -o "$tmp/libEGL_g2_dispatch.so.1"
"$cc" -O2 -fPIC -shared -Wall -Wextra -Werror -Wl,-soname,libEGL.so.1 \
    -Wl,-z,defs,-z,relro,-z,now '-Wl,-rpath,$ORIGIN' -Wl,--no-as-needed -L"$tmp" \
    "$here/egl-stream.c" -l:libEGL_g2_dispatch.so.1 -pthread -ldl \
    -o "$out/libEGL.so.1"
LC_ALL=C readelf -d "$out/libEGL.so.1" | grep -F 'Shared library: [libEGL_g2_dispatch.so.1]'
