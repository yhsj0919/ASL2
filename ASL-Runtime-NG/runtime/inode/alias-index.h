#pragma once

#include <errno.h>
#include <stdint.h>
#include <sys/file.h>
#include <sys/types.h>

// 安装插件时，另一线程可能在目录 FD 等待 flock 期间 fork。即使父进程
// 稍后才拿到锁，子进程也已共享同一个打开文件描述，单独 close 不会释放锁。
// 仅用于本次已成功获取的内部目录锁，不能解开客体自行持有的文件锁。
static inline void ng_directory_unlock(int fd) {
    int saved = errno;
    while (flock(fd, LOCK_UN) < 0 && errno == EINTR) {}
    errno = saved;
}

static const char alias_key[] = "user.ng.alias.v1";
enum { NG_ID_COLUMNS = 4, NG_ID_BYTES = 32768 };
typedef unsigned char ng_id_bits[NG_ID_COLUMNS][NG_ID_BYTES];
struct ng_removals {
    dev_t device;
    ino_t directory;
    int ready;
    uint64_t generation[2];
    ng_id_bits seen, aliases;
};

// 保持原来的 256 KiB 总预算。随机 ID 每隔 16 位取 18 位索引到一列。
// seen 全部命中才加入 aliases，第二次遇到同一 ID 时一定命中。
// 两级位图都只置位，碰撞至多使本可直接删除的对象回退到完整扫描。
static inline int ng_id_present(ng_id_bits bits, uint64_t key, int insert) {
    int present = 1;
    for (unsigned i = 0; i < NG_ID_COLUMNS; ++i) {
        unsigned char *byte = &bits[i][(key >> 3) & (NG_ID_BYTES - 1)];
        unsigned mask = 1u << (key & 7);
        if (!(*byte & mask)) {
            if (!insert) return 0;
            *byte |= mask;
            present = 0;
        }
        key = (key >> 16) | (key << 48);
    }
    return present;
}
