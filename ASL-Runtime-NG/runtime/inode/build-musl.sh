#!/bin/bash
# MUSL-04: 与 NG 常规 hook 使用同一源码，仅在临时构建树中适配 musl 头文件和初始化 ABI。
# 在 ARM64 Ubuntu 构建环境执行，/qa 使用 prepare-qa.py 的产物。
# 头文件来自 Ubuntu ports pool/universe/m/musl/musl-dev_1.2.5-3build1_arm64.deb。
set -eu
echo '8436abdaef50769edf60aee735d6f191372edbdc7b8fbb0458b2dd1fc86df5cd  /qa/musl-dev.deb' | sha256sum -c -
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
cd "$work"
dpkg-deb -x /qa/musl-dev.deb .
tar -xf /qa/ng-native.tar --strip-components=2
tar -xf /qa/ng-addon.tar
sed -i 's/\r$//' *.py *.c *.sh *.patch hook/*.c gosys/*.c
for patch in nativeguest-unix-socket-root-alias.patch nativeguest-early-readlink.patch nativeguest-spawn-shell.patch; do patch -s -p1 < "$patch"; done
python3 integrate.py
# MUSL-07: musl 的 accept4(...,0) 可能回到旧 accept，Android 应用内返回 ENOSYS。
# 保留 accept 原有的零标志及地址回写，直接使用 Android 支持的 accept4 ABI。
python3 - <<'PY'
from pathlib import Path
p = Path("hook/sockets.c")
s = p.read_text()
start = s.index("int accept(int sockfd, struct sockaddr *addr, socklen_t *addrlen) {")
end = s.index("\n}", start)
assert 'orig_accept4' in s[start:end]
p.write_text(s[:s.index("{", start)+1] + """
    return (int)call_orig_syscall(SYS_accept4, sockfd, (long)addr, (long)addrlen, 0, 0, 0);""" + s[end:])
PY
# MUSL-08：musl 不支持 GLOB_ALTDIRFUNC，libc 内部枚举绕过客体路径转换，
# 导致 rpcd 等应用无法读取 ACL。将原版 glob 与 globfree 成对链接进桥，
# 让 opendir/stat 走 NG 接口，保留原有匹配、排序与内存释放规则。
# https://musl.libc.org/releases/musl-1.2.5.tar.gz
echo 'a9a118bbe84d8764da0ea0d28b3ab3fae8477fc7e4085d90102b8596fc7c75e4  /qa/musl125.tar.gz' | sha256sum -c -
echo "#define _GNU_SOURCE" > ng-glob.c
tar -xOf /qa/musl125.tar.gz musl-1.2.5/src/regex/glob.c >> ng-glob.c
sed -i '/^int glob(/,/^}/d; /^int glob64(/,/^}/d' hook/fileops.c
# musl 的构造函数没有 argc/argv/envp，禁止读取未定义寄存器。
sed -i '/static void init_ddnatv_hook_early(int argc, char \*\*argv) {/a\    argc=0;argv=NULL;' hook/setup.c
sed -i '/static void ng_read_launch_identity(int argc, char \*\*argv, char \*\*envp) {/a\    envp=environ;' hook/identity.c
sed -i '/^#define _GNU_SOURCE/a\typedef long Lmid_t; typedef int __rlimit_resource_t; char *canonicalize_file_name(const char *);\n#define NETDB_INTERNAL (-1)' ddnatv-hook.c
sed -i 's/struct stat64/struct stat/g;s/struct dirent64/struct dirent/g' *.c hook/*.c
echo 'void __chk_fail(void) { abort(); }' >> ddnatv-hook.c
# 直接调用动态加载器时 AT_PHDR 可能指向加载器。取主映像的 PHDR，
# 仍由 NG 原有 maps 校验核对设备号和 inode，不能通过 argv[0] 决定身份。
cat > ms-head.h <<'EOF'
#include <link.h>
static int ng_main_phdr(struct dl_phdr_info *info, size_t n, void *out) {
    *(uintptr_t *)out=(uintptr_t)info->dlpi_phdr;
    return 1;
}

EOF
sed -i '1i#include "ms-head.h"' identity-ng.c
sed -i 's/uintptr_t ph=getauxval(AT_PHDR);/uintptr_t ph=0;dl_iterate_phdr(ng_main_phdr,\&ph);/' identity-ng.c
inc=$PWD/usr/include/aarch64-linux-musl
for sub in linux asm-generic mtd;do ln -sfn /usr/include/$sub $inc/$sub;done
ln -sfn /usr/include/aarch64-linux-gnu/asm $inc/asm
gcc -mno-outline-atomics -nostdinc -isystem $inc -isystem $(gcc -print-file-name=include) -std=gnu11 -shared -fPIC -O2 -nostdlib -Wl,-z,max-page-size=16384 -o /qa/ng-musl.so ddnatv-hook.c -D__strchrnul=strchrnul ng-glob.c
