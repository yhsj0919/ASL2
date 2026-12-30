// 在有写权限的 Linux 临时目录运行。加 -DNG_SCOPED_ABI 再跑一次。
// cc -Wall -Wextra -Werror -O2 qa/index-scan.c -o index-scan
#define _GNU_SOURCE
#include <assert.h>
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <string.h>
#include <sys/syscall.h>
#include <unistd.h>

// INODE-SCAN: 走和 NG 共享库相同的内核目录读取入口。首次读取模拟信号
// 中断，后续使用真实内核返回的多批次目录记录，复用普通和受监督删除用例。
static int reads_raw;
static long call_orig_syscall(long nr, unsigned long fd, unsigned long buffer,
                              unsigned long size, unsigned long a, unsigned long b, unsigned long c) {
    assert(nr == SYS_getdents64 && !a && !b && !c);
    if (!reads_raw++) { errno = EINTR; return -1; }
    return syscall(nr, fd, buffer, size);
}

// 这些调用可能重入客体文件查询。旧版在 names 排他锁中调用它们。
#pragma GCC poison fdopendir readdir dlsym
#define NG_STORE_READLINK readlinkat
#define main run_index_checks
#ifdef NG_SCOPED_ABI
#include "../index-unlink-test.c"
#else
#include "../batch-unlink-test.c"
#endif
#undef main

int main(void) {
    assert(run_index_checks() == 0);
    assert(reads_raw > 3);
    struct ng_raw_cursor cursor = {.end = 24};
    struct dirent entry;
    // 零长度、跨越本批边界和文件名没有结束符时，必须停止扫描并报错。
    unsigned short lengths[] = {0, 40, 24};
    for (unsigned i = 0; i < sizeof(lengths) / sizeof(lengths[0]); ++i) {
        memset(cursor.bytes, 'x', cursor.end);
        memcpy(cursor.bytes + offsetof(struct dirent, d_reclen), &lengths[i], sizeof(lengths[i]));
        assert(ng_raw_entry(-1, &cursor, &entry) == -1 && errno == EIO && !cursor.pos);
    }
    puts("PASS raw index scan, EINTR and invalid directory records");
    return 0;
}
