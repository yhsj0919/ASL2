#!/bin/sh
# 在 ARM64 glibc 发行版内生成独立图形会话组件，或用 CC 指定交叉编译器。
set -eu
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
exec "${CC:-cc}" -fPIC -O2 -std=gnu11 -Wl,-z,max-page-size=16384 \
    -Wall -Wextra -Werror -shared "$here/guest_sysv.c" -o "${1:-libng-sysv.so}"
