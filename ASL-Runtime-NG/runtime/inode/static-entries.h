#pragma once
#include <dirent.h>
#include <stddef.h>
#include <sys/uio.h>
#include "static-dirent.h"

struct ng_directory_read {
    int fd;
    uintptr_t buffer;
    unsigned size;
};

// 静态程序常直接按 d_type 决定是否复制。托管文件在宿主是引用链接，
// 忽略链接的复制器就会漏掉普通文件。只订正原 getdents64 成功返回的记录，
// 不重新枚举、不 seek，保留 dup 共享位置和独立 open 的游标。
static void ng_directory_return(pid_t tid, const struct ng_directory_read *call, long result) {
    if (result <= 0 || (unsigned long)result > call->size ||
        call->buffer > UINTPTR_MAX - result) return;
    const size_t header = offsetof(struct dirent64, d_name);
    const size_t type_at = offsetof(struct dirent64, d_type);
    _Static_assert(offsetof(struct dirent64, d_ino) == 0 &&
                   sizeof(ino64_t) == 8 && offsetof(struct dirent64, d_name) == 19,
                   "ARM64 linux_dirent64");
    int dir = -1;
    struct ng_dirent_store store = {-1, -1};
#ifdef __ANDROID__
    const char *root = getenv("DDNATV_ROOT");
#else
    const char *root = g_ddnatv_root;
#endif
    uintptr_t address = call->buffer;
    while (result > 0) {
        union { uint64_t align; char data[8192]; } batch;
        size_t want = (size_t)result < sizeof(batch) ? (size_t)result : sizeof(batch);
#ifdef __ANDROID__
        struct iovec local = {batch.data, want}, remote = {(void *)address, want};
        ssize_t n = process_vm_readv(tid, &local, 1, &remote, 1, 0);
#else
        ssize_t n = ng_guest_copy(tid, batch.data, address, want, 0);
#endif
        if (n <= 0) break;
        size_t pos = 0;
        while (pos + header < (size_t)n) {
            struct dirent64 *d = (void *)(batch.data + pos);
            size_t len = d->d_reclen;
            if (len <= header || len % 8 || len > (size_t)n - pos) break;
            uintptr_t entry = address + pos;
            pos += len;
            if (d->d_type != DT_LNK && d->d_type != DT_UNKNOWN) continue;
            // 返回缓冲仍可能被同进程其他线程改写。只允许一个普通文件名，
            // 只写回类型与 inode，不覆盖偏移、长度、名称或未返回的区域。
            const char *name = batch.data + pos - len + header;
            size_t length = strnlen(name, len - header);
            if (!length || length == len - header || length > NAME_MAX ||
                strchr(name, '/') || !strcmp(name, ".") || !strcmp(name, "..")) continue;
            if (dir < 0) {
#ifdef __ANDROID__
                char path[64];
                snprintf(path, sizeof(path), "/proc/%d/fd/%d", tid, call->fd);
                dir = open(path, O_DIRECTORY | O_PATH | O_CLOEXEC);
#else
                dir = ng_child_fd(tid, call->fd, 1);
#endif
                if (dir < 0) return;
            }
            uint64_t ino;
            if (!ng_dirent_identity(&store, root, dir, name, d->d_ino, &ino)) continue;
            unsigned char type = DT_REG;
#ifdef __ANDROID__
            struct iovec src[] = {{&ino, sizeof(ino)}, {&type, 1}};
            struct iovec dst[] = {{(void *)entry, sizeof(ino)}, {(void *)(entry + type_at), 1}};
            if (process_vm_writev(tid, src, 2, dst, 2, 0) != sizeof(ino) + 1) goto out;
#else
            if (ng_guest_copy(tid, &ino, entry, sizeof(ino), 1) != sizeof(ino) ||
                ng_guest_copy(tid, &type, entry + type_at, 1, 1) != 1) goto out;
#endif
        }
        if (!pos) break;
        address += pos;
        result -= (long)pos;
    }
out:
    ng_dirent_release(&store);
    if (dir >= 0) close(dir);
}
