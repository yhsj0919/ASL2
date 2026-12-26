#!/bin/bash
set -euo pipefail
cd -- "$(dirname -- "$0")"
out=${1:?output directory}
gcc -O2 -fPIC -Wall -Wextra -Werror -shared -pthread \
    -Wl,-soname,libng-devices.so.1 -Wl,-z,max-page-size=16384 \
    m2m-client.c -o "$out/libng-devices.so.1"
sha256sum "$out/libng-devices.so.1"
