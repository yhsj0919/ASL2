#pragma once

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <sys/xattr.h>
#include <time.h>
#include <unistd.h>
#include "../inode/alias-peers.h"

// 已迁移空间直接使用稀疏表。旧客体或需要回退时才使用监督器位图。
// 仅证明“没有第二个名字”。同代内创建的是全新 ID，删除只减少名字，
// ng_link 发布已有 ID 的别名之前必须在排他锁下先撤销 alias_key。
struct ng_alias_snapshot {
    int names;
    unsigned char uncertain[sizeof(((struct ng_peers *)0)->uncertain)];
    struct ng_removals index;
};

static void ng_alias_snapshot_close(struct ng_alias_snapshot *s) {
    if (!s) return;
    close(s->names);
    free(s);
}

// 玄戒上约 8 万条名字在降频时会略超 250 ms。中途丢弃后，客体持有
// 排他锁逐条跨监督器重读，代价达数秒。只有确实在推进的后台预读可
// 再用一个时间片，慢存储、同步探测和停止路径不延长等待。
static inline int ng_alias_expired(unsigned entries, int background, int64_t elapsed_ns) {
    return elapsed_ns >= (background && entries >= 32768 ? 500000000LL : 250000000LL);
}

static int ng_alias_names(const char *base) {
    if (!base || *base != '/') return -1;
    const int flags = O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW;
    const char *const path[] = {"var", "lib", "ng-inode", "names"};
    int fd = open(base, flags);
    for (size_t i = 0; fd >= 0 && i < sizeof(path) / sizeof(*path); i++) {
        int next = openat(fd, path[i], flags);
        close(fd);
        fd = next;
    }
    return fd;
}

// 快照只能证明“一个已解析的名字没有别名”。对旧 FD、真实多名对象和
// 位图碰撞仍须精确计数。让监督器分批读原始目录，避免 10 万个引用
// 分别触发 10 万次客体 syscall 往返。调用者始终持有原来的 names 锁，
// 此处不等待锁，不接收客体路径，不把本次计数作为其他调用的快照。
struct ng_alias_cursor {
    DIR *dir;
    pid_t tid;
    uint32_t serial;
    int count;
    uint64_t id;
};

static inline void ng_alias_close_cursor(struct ng_alias_cursor *c) {
    if (c->dir) closedir(c->dir);
    c->dir = NULL;
}

static inline long ng_alias_step(struct ng_alias_cursor *c, pid_t tid, const char *base,
                                 uint64_t dev, uint64_t ino, uint64_t id, uint64_t resume) {
    if (!resume) {
        if (c->dir && c->tid != tid) return -EBUSY;
        ng_alias_close_cursor(c);
        int fd = ng_alias_names(base);
        if (fd < 0) return -EIO;
        struct stat st;
        if (fstat(fd, &st) || st.st_dev != dev || st.st_ino != ino || !(c->dir = fdopendir(fd))) {
            close(fd);
            return -ESTALE;
        }
        c->tid = tid;
        c->id = id;
        c->count = 0;
        ++c->serial;
    } else if (!c->dir || c->tid != tid || resume != (UINT64_C(1) << 32 | c->serial)) {
        return -ESTALE;
    }
    for (unsigned i = 0; i < 256; ++i) {
        errno = 0;
        struct dirent *entry = readdir(c->dir);
        if (!entry) {
            long value = errno ? -EIO : c->count;
            ng_alias_close_cursor(c);
            return value;
        }
        const char *name = entry->d_name;
        if (!strcmp(name, ".") || !strcmp(name, "..")) continue;
        char target[17] = {0};
        if (readlinkat(dirfd(c->dir), name, target, sizeof(target)) != 16 ||
            strspn(target, "0123456789abcdef") != 16 || c->count == INT32_MAX) {
            ng_alias_close_cursor(c);
            return -EIO;
        }
        if (strtoull(target, NULL, 16) == c->id) ++c->count;
    }
    return (UINT64_C(1) << 32) | c->serial;
}

static int ng_peer_compare(const void *a, const void *b) {
    uint64_t x = ((const struct ng_peer *)a)->id, y = ((const struct ng_peer *)b)->id;
    return (x > y) - (x < y);
}

// 迁移旧空间时只遍历一次目录。按 ID 分组保留所有重复项（包括第一条），
// 不用有碰撞的位图来枚举候选。临时内存有上限，失败仍可使用原来的位图。
static void ng_alias_import(int names, struct ng_peers *p, struct ng_peer *all, size_t used,
                            const uint64_t generation[2]) {
    if (used) qsort(all, used, sizeof(*all), ng_peer_compare);
    for (size_t i = 0; i < used; ++i) {
        if ((i && all[i-1].id == all[i].id) || (i+1 < used && all[i+1].id == all[i].id))
            ng_peer_add(p, all[i].id, all[i].token);
    }
    ng_peers_write(names, p, generation);
}

static struct ng_alias_snapshot *ng_alias_scan(const char *base, const int *stopping) {
    const int flags = O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW;
    int fd = ng_alias_names(base);
    if (fd < 0) return NULL;
    // 别让其他会话持锁影响应用启动。另开游标，关闭前显式释放共享锁。
    int scan = openat(fd, ".", flags);
    DIR *dir = scan < 0 ? NULL : fdopendir(scan);
    if (!dir) {
        if (scan >= 0) close(scan);
        close(fd);
        return NULL;
    }
    struct ng_alias_snapshot *s = NULL;
    struct ng_peer *all = NULL;
    size_t used = 0, capacity = 0;
    int collecting = 1;
    struct ng_peers peers;
    int locked = 0;
    struct stat st;
    uint64_t gen[2];
    struct timespec start;
    // 解包和浏览器清理缓存可能已经持有排他锁。只在预读线程短暂重试，
    // 监督器必须始终能放行持锁线程的系统调用，不能阻塞等锁。
    for (int attempt = 0; flock(scan, LOCK_SH | LOCK_NB); ++attempt) {
        if (!stopping || errno != EWOULDBLOCK || attempt >= 24 ||
            __atomic_load_n(stopping, __ATOMIC_ACQUIRE)) goto fail;
        usleep(10000);
    }
    locked = 1;
    if (clock_gettime(CLOCK_MONOTONIC, &start) || fstat(fd, &st)) goto fail;
    ssize_t size = fgetxattr(fd, alias_key, gen, sizeof(gen));
    // 还原的空间没有运行时代际。仅后台迁移允许创建缺失的代际，
    // 其他读者用 XATTR_CREATE 竞争，不能覆盖损坏或已更新的记录。
    if (stopping && size < 0 && errno == ENODATA && !getentropy(gen, sizeof(gen))) {
        if (fsetxattr(fd, alias_key, gen, sizeof(gen), XATTR_CREATE) && errno != EEXIST) goto fail;
        size = fgetxattr(fd, alias_key, gen, sizeof(gen));
    }
    if (size != sizeof(gen) || !(gen[0] || gen[1])) goto fail;
    s = calloc(1, sizeof(*s));
    if (!s) goto fail;
    s->names = fd;
    s->index.device = st.st_dev;
    s->index.directory = st.st_ino;
    memcpy(s->index.generation, gen, sizeof(gen));
    // 只有本线程自己取得 names 共享锁才能装载或发布。客体发起的分批
    // 计数不具备这个保证，不能据其结果更新跨进程索引。
    // 同步 snapshot_open 是显式的全目录一致性检查，必须仍能检出坏条目。
    if (stopping && ng_peers_read(fd, &peers, &st, gen)) {
        memcpy(s->uncertain, peers.uncertain, sizeof(s->uncertain));
        for (size_t i = 0; i < peers.used; ++i)
            ng_id_present(s->index.aliases, peers.items[i].id, 1);
        goto ready;
    }
    memset(&peers, 0, sizeof(peers));
    peers.device = st.st_dev;
    peers.directory = st.st_ino;
    for (unsigned i = 0;; i++) {
        // 不让超大目录或冷存储长期占住共享锁。预算只限制预读，
        // 读不完时不发布部分索引，需要链接计数的调用仍读完整现场。
        if (i && !(i % 512)) {
            struct timespec now;
            if ((stopping && __atomic_load_n(stopping, __ATOMIC_ACQUIRE)) ||
                clock_gettime(CLOCK_MONOTONIC, &now) ||
                ng_alias_expired(i, stopping != NULL,
                    (now.tv_sec - start.tv_sec) * 1000000000LL + now.tv_nsec - start.tv_nsec))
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
        if (!collecting) continue;
        if (strlen(name) != 16 || strspn(name, "0123456789abcdef") != 16) {
            ng_peer_defer(&peers, key);
            continue;
        }
        if (used == capacity) {
            // 一次性迁移的临时数组最多占 8 MiB。超出或分配失败时
            // 仍完成原始位图，绝不提交缺项或饱和的候选表。
            if (capacity == 524288) { collecting = 0; continue; }
            capacity = capacity ? capacity * 2 : 4096;
            void *next = realloc(all, capacity * sizeof(*all));
            if (!next) { collecting = 0; continue; }
            all = next;
        }
        all[used++] = (struct ng_peer){key, strtoull(name, NULL, 16)};
    }
    if (collecting && !(stopping && __atomic_load_n(stopping, __ATOMIC_ACQUIRE)))
        ng_alias_import(scan, &peers, all, used, gen);
    free(all);
ready:
    ng_directory_unlock(scan);
    closedir(dir);
    return s;
fail:
    free(all);
    if (locked) ng_directory_unlock(scan);
    closedir(dir);
    close(fd);
    free(s);
    return NULL;
}

static inline struct ng_alias_snapshot *ng_alias_snapshot_open(const char *base) {
    return ng_alias_scan(base, NULL);
}

static int ng_alias_current(struct ng_alias_snapshot *s, uint64_t dev, uint64_t ino) {
    uint64_t gen[2];
    return s && s->index.device == dev && s->index.directory == ino &&
        fgetxattr(s->names, alias_key, gen, sizeof(gen)) == sizeof(gen) &&
        !memcmp(gen, s->index.generation, sizeof(gen));
}

static int ng_alias_unique(struct ng_alias_snapshot *s, uint64_t dev, uint64_t ino, uint64_t id) {
    // 调用者已在锁内解析了实际名字。这里不能再等待锁，也不接收路径或客体 FD。
    return ng_alias_current(s, dev, ino) &&
        !ng_peer_unknown(s->uncertain, id) &&
        !ng_id_present(s->index.aliases, id, 0);
}

// 大空间的预读曾串行阻塞每次 exec。一次锁冲突或 link 换代还会让整个
// 会话永久退回逐条计数。每棵进程树最多一个短期读取线程，失败时按需
// 重试。只有监督线程访问 current，pending 在 join 后才可发布。
struct ng_alias_loader {
    const char *base;
    pthread_t worker;
    int active, done, stopping;
    time_t retry_at;
    struct ng_alias_snapshot *current, *pending;
};

static void *ng_alias_read(void *arg) {
    struct ng_alias_loader *loader = arg;
    loader->pending = ng_alias_scan(loader->base, &loader->stopping);
    __atomic_store_n(&loader->done, 1, __ATOMIC_RELEASE);
    return NULL;
}

static void ng_alias_start(struct ng_alias_loader *loader, const char *base) {
    struct timespec now;
    if (!base || loader->active || clock_gettime(CLOCK_MONOTONIC, &now) ||
        now.tv_sec < loader->retry_at) return;
    loader->retry_at = now.tv_sec + 2;
    loader->base = base;
    loader->done = 0;
    loader->active = !pthread_create(&loader->worker, NULL, ng_alias_read, loader);
}

// 启动路径只判断需不需要后台迁移。不能在监督主线程等待 names 锁，
// 也不能将这里无锁读取的结果拿去决定链接数。每次实际访问都在原锁内
// 重新校验。旧 ABI 需要单名位图时，ng_alias_lookup 仍可按需启动线程。
static inline void ng_alias_prepare(struct ng_alias_loader *loader, const char *base) {
    loader->base = base;
    int fd = ng_alias_names(base);
    if (fd < 0) return;
    struct stat st;
    struct ng_peers peers;
    uint64_t gen[2];
    int ready = !fstat(fd, &st) && fgetxattr(fd, alias_key, gen, sizeof(gen)) == sizeof(gen) &&
                ng_peers_read(fd, &peers, &st, gen);
    close(fd);
    if (!ready) ng_alias_start(loader, base);
}

static inline int ng_alias_lookup(struct ng_alias_loader *loader, uint64_t dev, uint64_t ino, uint64_t id) {
    if (loader->active && __atomic_load_n(&loader->done, __ATOMIC_ACQUIRE)) {
        pthread_join(loader->worker, NULL);
        loader->active = 0;
        loader->current = loader->pending;
        loader->pending = NULL;
    }
    if (loader->current) {
        if (ng_alias_unique(loader->current, dev, ino, id)) return 1;
        // 多名命中需要精确计数，不应触发重建。忽略不同目录的查询。
        if (loader->current->index.device != dev || loader->current->index.directory != ino ||
            ng_alias_current(loader->current, dev, ino)) return 0;
        ng_alias_snapshot_close(loader->current);
        loader->current = NULL;
    }
    ng_alias_start(loader, loader->base);
    return 0;
}

static inline void ng_alias_stop(struct ng_alias_loader *loader) {
    if (loader->active) {
        __atomic_store_n(&loader->stopping, 1, __ATOMIC_RELEASE);
        pthread_join(loader->worker, NULL);
    }
    ng_alias_snapshot_close(loader->pending);
    ng_alias_snapshot_close(loader->current);
}
