#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <sys/xattr.h>
#include <unistd.h>
#include <stdlib.h>
#include <dirent.h>
#include <inttypes.h>
#include <stddef.h>
#include <sys/syscall.h>

// Token and generation IDs use at most 16 bytes. getentropy also works
// on glibc before 2.36 and fails closed if the kernel cannot provide them.
static void ng_random_bytes(void *buffer, size_t size) {
    if (getentropy(buffer, size) != 0) abort();
}

// Each directory contains private "names" and "objects" subdirectories.
// Only the namespace operations hold a lock. Returned data FDs are ordinary files.
struct ng_owner { uint32_t uid, gid; };
struct ng_store { int names, objects; };
static const char owner_key[] = "user.ng.owner.v1";
static const char mode_key[] = "user.ng.mode.v1";
static const char count_key[] = "user.ng.nlink.v1";
// A private generation on the index directory, never on a guest data FD.
// Invalidate under the names lock before publishing another name for an
// existing object. A crash here can only force a fresh scan. New objects
// have fresh, unique IDs and cannot add a reference to an existing object.
#include "alias-peers.h"

static int valid_name(const char *name) {
    if (!*name || strchr(name, '/') || !strcmp(name, ".") || !strcmp(name, "..")) {
        errno = EINVAL;
        return 0;
    }
    return 1;
}

static int ng_init(struct ng_store *store, int root) {
    int flags = O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW;
    store->names = openat(root, "names", flags);
    if (store->names < 0 && errno == ENOENT) {
        if (mkdirat(root, "names", 0700) && errno != EEXIST) return -1;
        store->names = openat(root, "names", flags);
    }
    if (store->names < 0) return -1;
    store->objects = openat(root, "objects", flags);
    if (store->objects < 0 && errno == ENOENT
            && (!mkdirat(root, "objects", 0700) || errno == EEXIST))
        store->objects = openat(root, "objects", flags);
    if (store->objects < 0) {
        int error = errno;
        close(store->names);
        errno = error;
        return -1;
    }
    return 0;
}

static int ng_lock(struct ng_store *store, int operation) {
    // Separate open descriptions also serialize callers in the same process.
    int fd = openat(store->names, ".", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (fd >= 0 && flock(fd, operation)) {
        int error = errno;
        close(fd);
        errno = error;
        return -1;
    }
    return fd;
}

static int ng_finish(int fd, int result) {
    int error = errno;
    close(fd);
    errno = error;
    return result;
}

static int ng_finish_lock(int fd, int result) {
    ng_directory_unlock(fd);
    return ng_finish(fd, result);
}

static int ng_resolve(int names, const char *name, char id[17]) {
    if (!valid_name(name)) return -1;
#ifdef NG_STORE_READLINK
    // Internal index entries are IDs. They are not guest symlink targets.
    ssize_t len = NG_STORE_READLINK(names, name, id, 17);
#else
    ssize_t len = readlinkat(names, name, id, 17);
#endif
    if (len < 0) return -1;
    if (len == 16) {
        id[16] = 0;
        if (strspn(id, "0123456789abcdef") == 16) return 0;
    }
    errno = EIO;
    return -1;
}

#ifdef NG_SCOPED_ABI
static void ng_note_new_name(int names, const char *id, const char *token);
#endif

static int ng_create(struct ng_store *store, const char *name, struct ng_owner owner, mode_t mode, int flags) {
    if (!valid_name(name)) return -1;
    int lock = ng_lock(store, LOCK_EX);
    if (lock < 0) return -1;
    char id[17];
    uint64_t random_id;
    ng_random_bytes(&random_id, sizeof(random_id));
    snprintf(id, sizeof(id), "%016" PRIx64, random_id);
    int fd = openat(store->objects, id, O_RDWR | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
    if (fd < 0) return ng_finish_lock(lock, -1);
    int data = -1;
    if (fsetxattr(fd, owner_key, &owner, sizeof(owner), XATTR_CREATE)
            || fsetxattr(fd, mode_key, &mode, sizeof(mode), XATTR_CREATE)
            || (data = openat(store->objects, id, flags | O_NOFOLLOW)) < 0
            || symlinkat(id, store->names, name)) {
        int error = errno;
        if (data >= 0) close(data);
        close(fd);
        unlinkat(store->objects, id, 0);
        errno = error;
        return ng_finish_lock(lock, -1);
    }
    // Only one name can exist while the initial publication holds LOCK_EX.
    // Only stat may use this cache. Unlink counts the actual index entries.
    int count = 1;
    int saved = errno;
    fsetxattr(fd, count_key, &count, sizeof(count), XATTR_CREATE);
#ifdef NG_SCOPED_ABI
    ng_note_new_name(store->names, id, name);
#endif
    errno = saved;
    close(fd);
    return ng_finish_lock(lock, data);
}

static int ng_open(struct ng_store *store, const char *name, int flags) {
    // Linux 允许用 O_PATH|O_DIRECTORY 探测末级文件类型，返回 ENOTDIR
    // 才能让调用方继续按普通文件打开。保留 O_DIRECTORY 给内核判断，
    // 不要把它当作非法参数。名字不存在时仍返回 ENOENT。
    if (flags & O_CREAT) { errno = EINVAL; return -1; }
    int lock = ng_lock(store, LOCK_SH);
    if (lock < 0) return -1;
    char id[17];
    int fd = -1;
    if (!ng_resolve(store->names, name, id))
        fd = openat(store->objects, id, flags | O_NOFOLLOW);
    return ng_finish_lock(lock, fd);
}

// Invalidate before changing names. An interrupted operation leaves a cache
// miss, so the next stat rebuilds the count from the authoritative names.
static int ng_invalidate_count(struct ng_store *store, const char *id) {
    int fd = openat(store->objects, id, O_PATH | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return -1;
#ifdef NG_REMOVE_COUNT
    int result = NG_REMOVE_COUNT(fd, count_key);
#else
    struct stat st;
    if (fstat(fd, &st) || !S_ISREG(st.st_mode)) { errno = EIO; return ng_finish(fd, -1); }
    char pin[64];
    snprintf(pin, sizeof(pin), "/proc/self/fd/%d", fd);
    int result = removexattr(pin, count_key);
#endif
    if (result && errno == ENODATA) result = 0;
    return ng_finish(fd, result);
}

static int ng_private_token(const char *token) {
    return strlen(token) == 16 && strspn(token, "0123456789abcdef") == 16;
}

// 所有入口（含静态助手和普通终端）都在 names 锁内按同一份目录身份
// 和代际读取。旧库 link 会先移除 alias_key，因此绝不单独信任 peers。
static int ng_peers_load(int names, struct ng_peers *p) {
    struct stat st;
    uint64_t gen[2];
    int saved = errno;
#ifdef NG_STORE_FSTAT
    int rc = NG_STORE_FSTAT(names, &st);
#else
    int rc = fstat(names, &st);
#endif
    int valid = !rc && fgetxattr(names, alias_key, gen, sizeof(gen)) == sizeof(gen) &&
                ng_peers_read(names, p, &st, gen);
    errno = saved;
    return valid;
}

// 负命中只对本次已解析的名字有效。没有路径的 FD 可能已脱链，
// 只有实际解析出至少一个候选才可回答。非 ENOENT 错误保留原流程。
static int ng_peers_count(int names, const char *id, const char *known, struct ng_peers *p) {
    if ((known && !ng_private_token(known)) || !ng_peers_load(names, p)) return 0;
    uint64_t key = strtoull(id, NULL, 16);
    if (ng_peer_unknown(p->uncertain, key)) return 0;
    int saved = errno, live = known != NULL, matches = 0, included = 0;
    for (size_t i = 0; i < p->used; ++i) {
        if (p->items[i].id != key) continue;
        char token[17], current[17];
        snprintf(token, sizeof(token), "%016" PRIx64, p->items[i].token);
        ++matches;
        if (known && !strcmp(known, token)) { included = 1; continue; }
        if (!ng_resolve(names, token, current)) live += !strcmp(current, id);
        else if (errno != ENOENT) { live = 0; break; }
    }
    errno = saved;
    return known && matches && !included ? 0 : live;
}

static void ng_peers_retire(int names, struct ng_peers *p, const char *id, const char *name,
                            int last) {
    uint64_t key = strtoull(id, NULL, 16), token = strtoull(name, NULL, 16);
    size_t before = p->used;
    for (size_t i = 0; i < p->used;) {
        if (p->items[i].id == key && (last || p->items[i].token == token))
            p->items[i] = p->items[--p->used];
        else ++i;
    }
    // 成功删除后才压缩，留下最后一个候选供无路径的 fstat 使用。
    // 写失败仅留下过期候选，读取时会重新核对，无需撤销实际 unlink。
    if (before != p->used) {
        int saved = errno;
        ng_peers_write(names, p, p->generation);
        errno = saved;
    }
}

static void ng_record_name(struct ng_removals *batch, const char *id) {
    uint64_t key = strtoull(id, NULL, 16);
    if (ng_id_present(batch->seen, key, 1))
        ng_id_present(batch->aliases, key, 1);
}

static int ng_only_name(struct ng_removals *batch, const char *id) {
    return batch && batch->ready && !ng_id_present(batch->aliases, strtoull(id, NULL, 16), 0);
}

// Only the supervised launcher traps every readlinkat. Keep a bounded
// process-local memo of immutable private symlink targets. These slots
// alone cannot establish an exact count or even the existence of a name.
// The directory generation also covers a deleted and recreated alias
// getting the same token and the same recycled symlink inode number.
#ifdef NG_SCOPED_ABI
struct ng_link_entry { uint64_t ino, token; char id[16]; };
// A populated Plasma space can have over 22,000 names. Overflowing the
// 8K table caused thousands of supervised readlinkat calls per unlink.
// Keep the live enumeration and generation checks even for hot entries.
#define NG_LINK_SLOTS 65536u
// fontconfig 等程序会对临时文件创建硬链接、检查链接数再删除。受监督
// 会话每次重扫大空间要做约十万次 readlinkat。只记锁内证明过的完整
// 候选集，不信任数据 FD 上可修改的 nlink 属性。代内删除和恢复只会
// 减少名字，查询时仍逐个核对。新链接发布前一定撤销旧代。
struct ng_short_names { char id[17], first[17], second[17]; };
struct ng_link_index {
    struct ng_removals removals;
    struct ng_short_names recent[8];
    int slots_used;
    struct ng_link_entry slots[NG_LINK_SLOTS];
};
static struct ng_link_index ng_links;
static unsigned char ng_links_busy;

static struct ng_short_names *ng_recent_slot(const char *id) {
    return &ng_links.recent[(unsigned char)id[15] & 7];
}

static struct ng_link_index *ng_link_index_acquire(int names, int exclusive, const char *wanted) {
    // A contending caller, or a fork while another thread owns this
    // scratch space, falls back to the ordinary scan. Never wait here.
    if (__atomic_test_and_set(&ng_links_busy, __ATOMIC_ACQUIRE)) return NULL;
    // 未记录的对象不增加系统调用，仍优先使用监督器的共享索引。
    if (wanted && strcmp(ng_recent_slot(wanted)->id, wanted)) goto unavailable;
    struct stat st;
#ifdef NG_STORE_FSTAT
    if (NG_STORE_FSTAT(names, &st)) goto unavailable;
#else
    if (fstat(names, &st)) goto unavailable;
#endif
    uint64_t current[2];
    ssize_t n = fgetxattr(names, alias_key, current, sizeof(current));
    if (n < 0 && errno != ENODATA) goto unavailable;
    if (n != sizeof(current) || !(current[0] || current[1])) {
        if (!exclusive) goto unavailable;
        ng_random_bytes(current, sizeof(current));
        if (!(current[0] || current[1]) ||
                fsetxattr(names, alias_key, current, sizeof(current), 0)) goto unavailable;
    }
    struct ng_removals *batch = &ng_links.removals;
    if (batch->device != st.st_dev || batch->directory != st.st_ino ||
            memcmp(current, batch->generation, sizeof(current))) {
        // 只使用短命候选的进程不必写入整张 2 MiB 零初始化表，
        // 避免每个子进程首次托管文件或跨进程换代就分配私有脏页。
        if (ng_links.slots_used) {
            memset(ng_links.slots, 0, sizeof(ng_links.slots));
            ng_links.slots_used = 0;
        }
        memset(ng_links.recent, 0, sizeof(ng_links.recent));
        batch->ready = 0;
        batch->device = st.st_dev;
        batch->directory = st.st_ino;
        memcpy(batch->generation, current, sizeof(current));
    }
    return &ng_links;
unavailable:
    __atomic_clear(&ng_links_busy, __ATOMIC_RELEASE);
    return NULL;
}

// 仅供以排他方式发布新对象的两条路径调用，不能由读取 nlink 推断。
static void ng_note_new_name(int names, const char *id, const char *token) {
    if (!ng_private_token(token)) return;
    int saved = errno;
    if (ng_link_index_acquire(names, 1, NULL)) {
        struct ng_short_names *slot = ng_recent_slot(id);
        memcpy(slot->id, id, 17);
        memcpy(slot->first, token, 17);
        slot->second[0] = 0;
        __atomic_clear(&ng_links_busy, __ATOMIC_RELEASE);
    }
    errno = saved;
}

// 持 names 锁及 ng_links_busy。known 非空时已经在本次锁内解析至 id。
// 删除不会换代，另一个 token 可能已被删除或分配给了新对象。
// 无存活名字、索引损坏及读取异常均回退，不能把访问失败当成删除。
static int ng_recent_live(int names, const char *id, const char *known) {
    const struct ng_short_names *slot = ng_recent_slot(id);
    if (strcmp(slot->id, id) || (known && strcmp(known, slot->first) &&
            strcmp(known, slot->second))) return 0;
    const char *tokens[] = {slot->first, slot->second};
    int live = 0;
    for (int i = 0; i < 2 && *tokens[i]; ++i) {
        if (known && !strcmp(known, tokens[i])) { ++live; continue; }
        char actual[17];
        if (!ng_resolve(names, tokens[i], actual)) live += !strcmp(actual, id);
        else if (errno != ENOENT) return 0;
    }
    return live;
}

static int ng_recent_count(int names, const char *id, const char *known) {
    int saved = errno, live = 0;
    if (ng_link_index_acquire(names, 0, id)) {
        live = ng_recent_live(names, id, known);
        __atomic_clear(&ng_links_busy, __ATOMIC_RELEASE);
    }
    errno = saved;
    return live;
}

static struct ng_link_entry *ng_link_slot(struct ng_link_index *index,
        const char *key, uint64_t *token) {
    if (!index || strlen(key) != 16 || strspn(key, "0123456789abcdef") != 16)
        return NULL;
    *token = strtoull(key, NULL, 16);
    size_t base = (*token ^ (*token >> 32)) & (NG_LINK_SLOTS - 1);
    for (size_t i = 0; i < 32; i++) {
        struct ng_link_entry *p = &index->slots[(base + i) & (NG_LINK_SLOTS - 1)];
        if (!p->ino || p->token == *token) return p;
    }
    return NULL;
}

static int ng_index_matches(struct ng_link_index *index, int names,
        const struct dirent *entry, const char *id, struct ng_removals *populate) {
    const char *key = entry->d_name;
    uint64_t token = 0;
    struct ng_link_entry *slot = entry->d_type == DT_LNK && entry->d_ino
            ? ng_link_slot(index, key, &token) : NULL;
    // 新对象可能复用已删除名字的 token 和目录项 inode。旧槽仅可用于
    // 排除一次精确计数中的不相干项，不能据此构建整个目录的多名集合。
    if (!populate && slot && slot->ino == entry->d_ino && memcmp(slot->id, id, 16)) return 0;
    char actual[17];
    if (ng_resolve(names, key, actual)) return -1;
    if (populate) ng_record_name(populate, actual);
    if (slot) {
        index->slots_used = 1;
        slot->ino = entry->d_ino;
        slot->token = token;
        memcpy(slot->id, actual, 16);
    }
    return !strcmp(actual, id);
}
#endif

static int ng_link(struct ng_store *store, const char *from, const char *to) {
    if (!valid_name(to)) return -1;
    int lock = ng_lock(store, LOCK_EX);
    if (lock < 0) return -1;
    char id[17];
    if (ng_resolve(store->names, from, id) || ng_invalidate_count(store, id))
        return ng_finish_lock(lock, -1);
    struct ng_peers peers;
    int loaded = ng_peers_load(store->names, &peers);
    int renew = loaded;
#ifdef NG_SCOPED_ABI
    struct ng_link_index *index = ng_link_index_acquire(store->names, 1, NULL);
    renew |= index != NULL;
    int pair = index && ng_private_token(from) && ng_private_token(to) &&
        (ng_recent_live(store->names, id, from) == 1 || ng_only_name(&index->removals, id));
#endif
    // Other processes must discard their index, including after a crash
    // between publishing the alias and committing the next generation.
    int result = fremovexattr(store->names, alias_key);
    int revoked = !result;
    if (revoked || errno == ENODATA || errno == ENOTSUP)
        result = symlinkat(id, store->names, to);
    int saved = errno;
    uint64_t next[2];
    int published = 0;
    if (!result && renew) {
        ng_random_bytes(next, sizeof(next));
        if (next[0] || next[1]) {
            // link 是唯一给既有 ID 增加名字的路径。先更新候选、最后
            // 发布代际。中途退出或属性写失败只会造成代际不匹配。
            if (loaded) {
                uint64_t key = strtoull(id, NULL, 16);
                if (ng_private_token(from) && ng_private_token(to)) {
                    ng_peer_add(&peers, key, strtoull(from, NULL, 16));
                    ng_peer_add(&peers, key, strtoull(to, NULL, 16));
                } else ng_peer_defer(&peers, key);
                ng_peers_write(store->names, &peers, next);
            }
            published = !fsetxattr(store->names, alias_key, next, sizeof(next), XATTR_CREATE);
        }
    } else if (result && revoked && loaded) {
        // EEXIST 等失败没有发布新名字，原表及代际仍然完整。
        fsetxattr(store->names, alias_key, peers.generation, sizeof(peers.generation), XATTR_CREATE);
    }
#ifdef NG_SCOPED_ABI
    if (index) {
        if (!result) {
            // A recycled directory entry can also be the source of link().
            // Repair both cached tokens without breaking a collision chain.
            const char *keys[] = {from, to};
            for (unsigned i = 0; i < 2; i++) {
                uint64_t token;
                struct ng_link_entry *slot = ng_link_slot(index, keys[i], &token);
                if (slot && slot->ino) memcpy(slot->id, id, 16);
            }
            // 同进程继续使用本代索引前，保守地把新增别名的对象记作多名。
            // 其他进程按代际丢弃整份索引。新代发布失败时旧代已经撤销。
            if (index->removals.ready)
                ng_id_present(index->removals.aliases, strtoull(id, NULL, 16), 1);
            if (published) {
                memcpy(index->removals.generation, next, sizeof(next));
                // 本进程保留大表并原地换代，第三名必须在这里淘汰旧的双名记录。
                memset(index->recent, 0, sizeof(index->recent));
                if (pair) {
                    struct ng_short_names *slot = ng_recent_slot(id);
                    memcpy(slot->id, id, 17);
                    memcpy(slot->first, from, 17);
                    memcpy(slot->second, to, 17);
                }
            }
        }
        __atomic_clear(&ng_links_busy, __ATOMIC_RELEASE);
    }
#else
    (void)published;
#endif
    errno = saved;
    return ng_finish_lock(lock, result);
}

// INODE-PEER: 多进程交错创建、删除临时文件时 names 的 ctime 每轮都变。
// 真正需要失效的是给「已有对象」增加名字，不能在每次 ctime 变化时
// 持排他锁重读整棵索引。只记录上次扫描中可能有多个名字的对象。
//
// 不变量（所有在线写入都持 names 的 LOCK_EX）：
//   ng_create 用 O_EXCL 创建新对象，ng_promote_checked 也独占创建对象占位。
//   删除和 ng_reconcile 只会减少名字，删除失败回滚至多恢复原有名字。
//   ng_link 是唯一新增已有 ID 别名的入口，发布前必须先移除 alias_key。
// 因此同一代内，即使对象由其他进程新建，没有命中多名集合也可安全删除。
// 命中、缓存不可用或代际变化仍完整计数，绝不依据客体可写的 count_key。
// 受监督图形会话优先查询本会话只读索引，未命中时使用同样的多名判定。
#ifndef NG_SCOPED_ABI
static struct ng_removals ng_batch;
static unsigned char ng_batch_busy;

static int ng_names_stat(int names, struct stat *st) {
#ifdef NG_STORE_FSTAT
    return NG_STORE_FSTAT(names, st);
#else
    return fstat(names, st);
#endif
}

// Called only under the names directory's exclusive lock. ng_link
// invalidates alias_key *before* any new reference to an existing ID.
static struct ng_removals *ng_removals_acquire(int names) {
    if (__atomic_test_and_set(&ng_batch_busy, __ATOMIC_ACQUIRE)) return NULL;
    uint64_t generation[2];
    struct stat st;
    ssize_t n = fgetxattr(names, alias_key, generation, sizeof(generation));
    if (n < 0 && errno == ENODATA) {
        ng_random_bytes(generation, sizeof(generation));
        if (fsetxattr(names, alias_key, generation, sizeof(generation), XATTR_CREATE)) goto fail;
    } else if (n != sizeof(generation)) goto fail;
    if (!(generation[0] || generation[1]) || ng_names_stat(names, &st)) goto fail;
    if (ng_batch.device != st.st_dev || ng_batch.directory != st.st_ino ||
            memcmp(ng_batch.generation, generation, sizeof(generation))) {
        ng_batch.ready = 0;
        ng_batch.device = st.st_dev;
        ng_batch.directory = st.st_ino;
        memcpy(ng_batch.generation, generation, sizeof(generation));
    }
    return &ng_batch;
fail:
    ng_batch.ready = 0;
    __atomic_clear(&ng_batch_busy, __ATOMIC_RELEASE);
    return NULL;
}

static void ng_removals_release(struct ng_removals *batch, int success) {
    if (!batch) return;
    batch->ready = success;
    __atomic_clear(&ng_batch_busy, __ATOMIC_RELEASE);
}
#endif

// INODE-SCAN: 持有 names 的 flock 时，不能进入动态加载器或客体目录钩子。
// fdopendir/readdir 甚至一次 dlsym 都可能与另一个线程的 dlopen + stat
// 形成锁反转。内部索引只需要内核原始条目。独立打开的 FD 保留自身游标，
// 不影响外部的目录枚举。ARM64 glibc 和 musl 的 dirent 前缀都与内核一致。
struct ng_raw_cursor {
    size_t pos, end;
    unsigned char bytes[4096];
};

static int ng_raw_entry(int fd, struct ng_raw_cursor *cursor, struct dirent *out) {
    _Static_assert(offsetof(struct dirent, d_reclen) == 16 &&
                   offsetof(struct dirent, d_type) == 18 &&
                   offsetof(struct dirent, d_name) == 19, "Linux dirent64 layout required");
    if (cursor->pos == cursor->end) {
        long n;
        do {
#ifdef NG_STORE_READLINK
            n = call_orig_syscall(SYS_getdents64, fd, (unsigned long)cursor->bytes,
                                  sizeof(cursor->bytes), 0, 0, 0);
#else
            n = syscall(SYS_getdents64, fd, cursor->bytes, sizeof(cursor->bytes));
#endif
        } while (n < 0 && errno == EINTR);
        if (n <= 0) return n < 0 ? -1 : 0;
        cursor->pos = 0;
        cursor->end = (size_t)n;
    }
    size_t left = cursor->end - cursor->pos;
    const unsigned char *p = cursor->bytes + cursor->pos;
    const size_t head = offsetof(struct dirent, d_name);
    if (left <= head) { errno = EIO; return -1; }
    memcpy(out, p, head);
    size_t len = out->d_reclen;
    if (len <= head || len > left || len > sizeof(*out)) {
        errno = EIO;
        return -1;
    }
    // d_reclen 包含尾部对齐填充，不能将其全部写入 d_name。
    const unsigned char *end = memchr(p + head, 0, len - head);
    if (!end || (size_t)(end - (p + head)) >= sizeof(out->d_name)) { errno = EIO; return -1; }
    memcpy(out->d_name, p + head, (size_t)(end - (p + head)) + 1);
    cursor->pos += len;
    return 1;
}

static int ng_count_locked(int names, const char *id, const char *removing,
                           struct ng_removals *populate, const char *resolved) {
    // unlink 已经读取过同一份表，失败回退时不重复读取。
    if (!removing) {
        struct ng_peers peers;
        int live = ng_peers_count(names, id, resolved, &peers);
        if (live) return live;
    }
#ifdef NG_SCOPED_ABI
    // 在询问监督器前检查短命对象，避免每次 link 换代又启动全量后台预读。
    int live = ng_recent_count(names, id, resolved);
    if (live) return live;
#ifdef NG_STORE_SINGLE
    // 只允许已经在当前锁内解析出活名字的路径查询和删除，不能用于旧 FD。
    if (resolved && NG_STORE_SINGLE(names, id)) return 1;
#endif
#ifdef NG_STORE_EXACT
    int exact = NG_STORE_EXACT(names, id);
    if (exact) return exact;
#endif
    // 大型 KDE 空间已有约 8 万个名字。监督器快照遇到锁竞争时，逐 token
    // 表装不下的部分原来每次删除都要重新 readlinkat。只在持 LOCK_EX
    // 的第一次完整扫描建立 256 KiB 多名过滤器；普通计数仍逐个枚举。
    struct ng_link_index *index = ng_link_index_acquire(names, removing != NULL, NULL);
    if (removing && index) {
        struct ng_removals *batch = &index->removals;
        if (ng_only_name(batch, id)) {
            __atomic_clear(&ng_links_busy, __ATOMIC_RELEASE);
            return 1;
        }
        if (!batch->ready) {
            memset(batch->seen, 0, sizeof(batch->seen));
            memset(batch->aliases, 0, sizeof(batch->aliases));
            // 记录删除前的全貌，包括随后枚举时跳过的当前名字。删除失败、
            // 回滚恢复该名字或其他人删掉别名均不会产生假阴性。
            ng_record_name(batch, id);
            populate = batch;
        }
    }
#endif
    int fd = openat(names, ".", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (fd < 0) {
#ifdef NG_SCOPED_ABI
        if (index) __atomic_clear(&ng_links_busy, __ATOMIC_RELEASE);
#endif
        return -1;
    }
    struct ng_raw_cursor cursor = {0};
    int count = 0;
    for (;;) {
        struct dirent item, *entry = &item;
        int next = ng_raw_entry(fd, &cursor, entry);
        if (next <= 0) {
            if (next < 0) count = -1;
            break;
        }
        if (!strcmp(entry->d_name, ".") || !strcmp(entry->d_name, "..")) continue;
        // ng_unlink resolved this exact name while holding LOCK_EX.
        if (removing && !strcmp(entry->d_name, removing)) { count++; continue; }
#ifdef NG_SCOPED_ABI
        int matches = ng_index_matches(index, names, entry, id, populate);
        if (matches < 0) { count = -1; break; }
        count += matches;
#else
        char current[17];
        if (ng_resolve(names, entry->d_name, current)) { count = -1; break; }
        if (populate) ng_record_name(populate, current);
        if (!strcmp(id, current)) count++;
#endif
    }
#ifdef NG_SCOPED_ABI
    if (populate && count > 0) populate->ready = 1;
    if (index) __atomic_clear(&ng_links_busy, __ATOMIC_RELEASE);
#endif
    return ng_finish(fd, count);
}

static inline int ng_count(int names, const char *id) {
    return ng_count_locked(names, id, NULL, NULL, NULL);
}

static int ng_unlink(struct ng_store *store, const char *name) {
    int lock = ng_lock(store, LOCK_EX);
    if (lock < 0) return -1;
    char id[17];
    if (ng_resolve(store->names, name, id)) return ng_finish_lock(lock, -1);
    struct ng_peers peers;
    int count = ng_peers_count(store->names, id, name, &peers);
    int incremental = count > 0;
#ifdef NG_SCOPED_ABI
    if (!count) count = ng_count_locked(store->names, id, name, NULL, name);
#else
    struct ng_removals *batch = incremental ? NULL : ng_removals_acquire(store->names);
    if (!incremental && ng_only_name(batch, id)) count = 1;
    if (!count) {
        // 扫描跳过待删名字。仅在该名字成功移除后发布，失败一律作废。
        if (batch) {
            batch->ready = 0;
            memset(batch->seen, 0, sizeof(batch->seen));
            memset(batch->aliases, 0, sizeof(batch->aliases));
        }
        count = ng_count_locked(store->names, id, name, batch, name);
    }
#endif
    int result = -1;
    if (count > 0 && !ng_invalidate_count(store, id) && !unlinkat(store->names, name, 0))
        result = 0;
    if (!result && count == 1 && unlinkat(store->objects, id, 0)) {
        int error = errno;
        if (symlinkat(id, store->names, name)) error = EIO;
        errno = error;
        result = -1;
    }
    if (incremental && !result) ng_peers_retire(store->names, &peers, id, name, count == 1);
#ifndef NG_SCOPED_ABI
    ng_removals_release(batch, !result);
#endif
    return ng_finish_lock(lock, result);
}
