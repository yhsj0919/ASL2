#pragma once

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <sys/xattr.h>
#include <time.h>
#include <unistd.h>
#include "../inode/alias-index.h"

// 图形应用冷启动时，主进程和工作进程第一次清理临时文件会分别
// 读取数万个 names 链接。监督器在放行前只读一次，位图不映射给客体。
// 仅证明“没有第二个名字”。同代内创建的是全新 ID，删除只减少名字，
// ng_link 发布已有 ID 的别名之前必须在排他锁下先撤销 alias_key。
struct ng_alias_snapshot {
    int names;
    struct ng_removals index;
};

static void ng_alias_snapshot_close(struct ng_alias_snapshot *s) {
    if (!s) return;
    close(s->names);
    free(s);
}

static struct ng_alias_snapshot *ng_alias_snapshot_open(const char *base) {
    if (!base || *base != '/') return NULL;
    const int flags = O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW;
    const char *const path[] = {"var", "lib", "ng-inode", "names"};
    int fd = open(base, flags);
    for (size_t i = 0; fd >= 0 && i < sizeof(path) / sizeof(*path); i++) {
        int next = openat(fd, path[i], flags);
        close(fd);
        fd = next;
    }
    if (fd < 0) return NULL;
    // 别让其他会话持锁影响应用启动。另开游标，closedir 同时释放共享锁。
    int scan = openat(fd, ".", flags);
    DIR *dir = scan < 0 ? NULL : fdopendir(scan);
    if (!dir) {
        if (scan >= 0) close(scan);
        close(fd);
        return NULL;
    }
    struct ng_alias_snapshot *s = NULL;
    struct stat st;
    uint64_t gen[2];
    struct timespec start;
    if (flock(scan, LOCK_SH | LOCK_NB) || clock_gettime(CLOCK_MONOTONIC, &start) || fstat(fd, &st) ||
        fgetxattr(fd, alias_key, gen, sizeof(gen)) != sizeof(gen) ||
        !(gen[0] || gen[1])) goto fail;
    s = calloc(1, sizeof(*s));
    if (!s) goto fail;
    s->names = fd;
    s->index.device = st.st_dev;
    s->index.directory = st.st_ino;
    memcpy(s->index.generation, gen, sizeof(gen));
    for (unsigned i = 0;; i++) {
        // 不让超大目录或冷存储长期占住共享锁。预算只限制预读，
        // 读不完时不发布部分索引，需要链接计数的调用仍读完整现场。
        if (i && !(i % 512)) {
            struct timespec now;
            if (clock_gettime(CLOCK_MONOTONIC, &now) ||
                (now.tv_sec - start.tv_sec) * 1000000000LL + now.tv_nsec - start.tv_nsec >= 250000000LL)
                goto fail;
        }
        errno = 0;
        struct dirent *entry = readdir(dir);
        if (!entry) {
            if (errno) goto fail;
            break;
        }
        const char *name = entry->d_name;
        if (!strcmp(name, ".") || !strcmp(name, "..")) continue;
        // 旧记录的名字不一定是十六进制，仍须计入。遇到坏记录整份作废。
        char id[17];
        if (readlinkat(scan, name, id, sizeof(id)) != 16) goto fail;
        id[16] = 0;
        if (strspn(id, "0123456789abcdef") != 16) goto fail;
        uint64_t key = strtoull(id, NULL, 16);
        if (ng_id_present(s->index.seen, key, 1))
            ng_id_present(s->index.aliases, key, 1);
    }
    closedir(dir);
    return s;
fail:
    closedir(dir);
    close(fd);
    free(s);
    return NULL;
}

static int ng_alias_unique(struct ng_alias_snapshot *s, uint64_t dev, uint64_t ino, uint64_t id) {
    // 调用者已在锁内解析了实际名字。这里不能再等待锁，也不接收路径或客体 FD。
    uint64_t gen[2];
    return s && s->index.device == dev && s->index.directory == ino &&
        fgetxattr(s->names, alias_key, gen, sizeof(gen)) == sizeof(gen) &&
        !memcmp(gen, s->index.generation, sizeof(gen)) &&
        !ng_id_present(s->index.aliases, id, 0);
}
