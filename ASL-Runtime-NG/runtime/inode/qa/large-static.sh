#!/bin/sh
# 在独立空间普通账号中验证托管 ELF。通过追加非加载数据复现旧的 16 MiB 上限，
# 同时保留 glibc 原版 TLS 启动代码，另验非执行位拒绝和原文件不被改写。
set -eu
test "$(id -u)" -ne 0
test "$(uname -m)" = aarch64
umask 077
dir=$(mktemp -d "$HOME/ng-elf.XXXXXXXX")
trap 'rm -rf -- "$dir"' EXIT
cd "$dir"
cat > check.c <<'C'
#include <stdio.h>
#include <unistd.h>
int main(void) {
    printf("uid=%ld\n", (long)getuid());
    return 0;
}
C
cc -static -O2 check.c -o small
cat small > large
truncate -s 17825809 large
chmod 700 large
sha256sum large > original
expected="uid=$(id -u)"
test "$(./small)" = "$expected"
test "$(./large)" = "$expected"
test "$(./large)" = "$expected"
chmod 600 large
python3 - <<'PY'
import errno, subprocess
try:
    subprocess.run(["./large"], check=True)
except PermissionError as e:
    assert e.errno == errno.EACCES
else:
    raise AssertionError("托管程序没有执行位仍可执行")
PY
sha256sum -c original
echo "PASS large static ARM64 ELF"
