#!/bin/sh
# 以客体普通用户运行。插件由当前用户即时生成，覆盖显式路径、权限、
# 复用文件描述符、$ORIGIN 依赖及可选的 glibc 独立加载命名空间。
set -eu
test "$(id -u)" -ne 0
dir=$(mktemp -d /tmp/ng-dlopen.XXXXXXXX)
trap 'rm -rf -- "$dir"' EXIT
cd "$dir"
mkdir first second
for name in first second; do
    value=11
    if [ "$name" = second ]; then value=22; fi
    printf 'int ng_value(void) { return %d; }\n' "$value" |
        cc -x c -shared -nostdlib -fPIC -o "$name/plugin.so" -
done
cp second/plugin.so denied.so
chmod 000 denied.so
chmod 0444 first/plugin.so
ln -s first/plugin.so alias.so
printf 'int ng_dep(void) { return 33; }\n' |
    cc -x c -shared -fPIC -nostdlib -Wl,-soname,libng-qadep.so -o libng-qadep.so -
printf 'extern int ng_dep(void); int ng_value(void) {return ng_dep();}\n' |
    cc -x c -shared -fPIC -nostdlib -o nested.so - -L. -Wl,-rpath,'$ORIGIN' -lng-qadep

cc -x c - -o dl-test -ldl <<'C'
#define _GNU_SOURCE
#include <assert.h>
#include <dirent.h>
#include <dlfcn.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/stat.h>
#include <unistd.h>

static int descriptors(void) {
    DIR *dir = opendir("/proc/self/fd");
    assert(dir);
    int n = 0;
    while (readdir(dir)) n++;
    closedir(dir);
    return n;
}
static int value(void *handle) {
    if (!handle) {
        const char *error = dlerror();
        fprintf(stderr, "dlopen: %s\n", error ? error : "permission or metadata error");
    }
    assert(handle);
    int (*get)(void) = dlsym(handle, "ng_value");
    assert(get);
    return get();
}
int main(void) {
    assert(geteuid() != 0);
    void *self = dlopen(NULL, RTLD_NOW);
    assert(self && !dlclose(self));
#ifdef __GLIBC__
    void *libc = dlopen("libc.so.6", RTLD_NOW);
    assert(libc && dlsym(libc, "close") && !dlclose(libc));
#endif
    int before = descriptors();
    assert(!dlopen("./first/plugin.so", RTLD_NOW | RTLD_NOLOAD));
    void *first = dlopen("./first/plugin.so", RTLD_NOW);
    assert(value(first) == 11);
    void *second = dlopen("./second/plugin.so", RTLD_LAZY);
    assert(value(second) == 22 && value(first) == 11);
    void *alias = dlopen("./alias.so", RTLD_NOW | RTLD_NOLOAD);
    assert(alias == first && !dlclose(alias));
    for (int i = 0; i < 32; i++) assert(!dlopen("./denied.so", RTLD_NOW));
    assert(!chmod("denied.so", 0400));
    void *allowed = dlopen("./denied.so", RTLD_NOW);
    assert(value(allowed) == 22 && !dlclose(allowed));
    assert(!rename("first/plugin.so", "moved.so"));
    char absolute[PATH_MAX];
    assert(realpath("./moved.so", absolute));
    void *moved = dlopen(absolute, RTLD_NOW);
    assert(value(moved) == 11 && !dlclose(moved));
    void *nested = dlopen("./nested.so", RTLD_NOW);
    assert(value(nested) == 33 && !dlclose(nested));
#ifdef __GLIBC__
    void *other = dlmopen(LM_ID_NEWLM, "./second/plugin.so", RTLD_NOW);
    assert(value(other) == 22 && !dlclose(other));
#endif
    assert(!dlclose(first) && !dlclose(second));
    assert(before == descriptors());
    puts("PASS dlopen lookup, permissions, address identity, RUNPATH and descriptor cleanup");
}
C
./dl-test
