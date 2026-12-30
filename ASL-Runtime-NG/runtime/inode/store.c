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
static const char alias_key[] = "user.ng.alias.v1";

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

static int ng_finish(int lock, int result) {
    int error = errno;
    close(lock);
    errno = error;
    return result;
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

static int ng_create(struct ng_store *store, const char *name, struct ng_owner owner, mode_t mode, int flags) {
    if (!valid_name(name)) return -1;
    int lock = ng_lock(store, LOCK_EX);
    if (lock < 0) return -1;
    char id[17];
    uint64_t random_id;
    ng_random_bytes(&random_id, sizeof(random_id));
    snprintf(id, sizeof(id), "%016" PRIx64, random_id);
    int fd = openat(store->objects, id, O_RDWR | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
    if (fd < 0) return ng_finish(lock, -1);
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
        return ng_finish(lock, -1);
    }
    // Only one name can exist while the initial publication holds LOCK_EX.
    // Only stat may use this cache. Unlink counts the actual index entries.
    int count = 1;
    int saved = errno;
    fsetxattr(fd, count_key, &count, sizeof(count), XATTR_CREATE);
    errno = saved;
    close(fd);
    return ng_finish(lock, data);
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
    return ng_finish(lock, fd);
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

// Only the supervised launcher traps every readlinkat. Keep a bounded
// process-local memo of immutable private symlink targets. Enumerate the
// live directory on every unlink: the memo is not a list of live names.
// The directory generation also covers a deleted and recreated alias
// getting the same token and the same recycled symlink inode number.
#ifdef NG_SCOPED_ABI
struct ng_link_entry { uint64_t ino, token; char id[16]; };
// A populated Plasma space can have over 22,000 names. Overflowing the
// 8K table caused thousands of supervised readlinkat calls per unlink.
// Keep the live enumeration and generation checks even for hot entries.
#define NG_LINK_SLOTS 65536u
struct ng_link_index {
    dev_t device;
    ino_t directory;
    uint64_t generation[2];
    struct ng_link_entry slots[NG_LINK_SLOTS];
};
static struct ng_link_index ng_links;
static unsigned char ng_links_busy;

static struct ng_link_index *ng_link_index_acquire(int names, int exclusive) {
    // A contending caller, or a fork while another thread owns this
    // scratch space, falls back to the ordinary scan. Never wait here.
    if (__atomic_test_and_set(&ng_links_busy, __ATOMIC_ACQUIRE)) return NULL;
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
    if (ng_links.device != st.st_dev || ng_links.directory != st.st_ino ||
            memcmp(current, ng_links.generation, sizeof(current))) {
        memset(ng_links.slots, 0, sizeof(ng_links.slots));
        ng_links.device = st.st_dev;
        ng_links.directory = st.st_ino;
        memcpy(ng_links.generation, current, sizeof(current));
    }
    return &ng_links;
unavailable:
    __atomic_clear(&ng_links_busy, __ATOMIC_RELEASE);
    return NULL;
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
        const struct dirent *entry, const char *id) {
    const char *key = entry->d_name;
    uint64_t token = 0;
    struct ng_link_entry *slot = entry->d_type == DT_LNK && entry->d_ino
            ? ng_link_slot(index, key, &token) : NULL;
    if (slot && slot->ino == entry->d_ino && memcmp(slot->id, id, 16)) return 0;
    char actual[17];
    if (ng_resolve(names, key, actual)) return -1;
    if (slot) {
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
        return ng_finish(lock, -1);
#ifdef NG_SCOPED_ABI
    struct ng_link_index *index = ng_link_index_acquire(store->names, 1);
#endif
    // Other processes must discard their index, including after a crash
    // between publishing the alias and committing the next generation.
    int result = fremovexattr(store->names, alias_key);
    if (!result || errno == ENODATA || errno == ENOTSUP)
        result = symlinkat(id, store->names, to);
#ifdef NG_SCOPED_ABI
    if (index) {
        int saved = errno;
        if (!result) {
            // A recycled directory entry can also be the source of link().
            // Repair both cached tokens without breaking a collision chain.
            const char *keys[] = {from, to};
            for (unsigned i = 0; i < 2; i++) {
                uint64_t token;
                struct ng_link_entry *slot = ng_link_slot(index, keys[i], &token);
                if (slot && slot->ino) memcpy(slot->id, id, 16);
            }
            uint64_t next[2];
            ng_random_bytes(next, sizeof(next));
            if ((next[0] || next[1]) &&
                    !fsetxattr(store->names, alias_key, next, sizeof(next), XATTR_CREATE))
                memcpy(index->generation, next, sizeof(next));
        }
        __atomic_clear(&ng_links_busy, __ATOMIC_RELEASE);
        errno = saved;
    }
#endif
    return ng_finish(lock, result);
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
// 受监督路径继续使用独立的逐 token 缓存。
enum { NG_ID_COLUMNS = 4, NG_ID_BYTES = 32768 };
typedef unsigned char ng_id_bits[NG_ID_COLUMNS][NG_ID_BYTES];
struct ng_removals {
    dev_t device;
    ino_t directory;
    int ready;
    uint64_t generation[2];
    ng_id_bits seen, aliases;
};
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

// 保持原来的 256 KiB 总预算。随机 ID 每隔 16 位取 18 位索引到一列。
// seen 全部命中才加入 aliases，第二次遇到同一 ID 时一定命中。
// 两级位图都只置位，碰撞至多使本可直接删除的对象回退到完整扫描。
static int ng_id_present(ng_id_bits bits, uint64_t key, int insert) {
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

static void ng_record_name(struct ng_removals *batch, const char *id) {
    uint64_t key = strtoull(id, NULL, 16);
    if (ng_id_present(batch->seen, key, 1))
        ng_id_present(batch->aliases, key, 1);
}

static int ng_only_name(struct ng_removals *batch, const char *id) {
    return batch && batch->ready && !ng_id_present(batch->aliases, strtoull(id, NULL, 16), 0);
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
                           struct ng_removals *populate) {
#ifdef NG_SCOPED_ABI
    (void)populate;
#endif
    int fd = openat(names, ".", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (fd < 0) return -1;
    struct ng_raw_cursor cursor = {0};
#ifdef NG_SCOPED_ABI
    struct ng_link_index *index = ng_link_index_acquire(names, removing != NULL);
#endif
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
        int matches = ng_index_matches(index, names, entry, id);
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
    if (index) __atomic_clear(&ng_links_busy, __ATOMIC_RELEASE);
#endif
    return ng_finish(fd, count);
}

static inline int ng_count(int names, const char *id) {
    return ng_count_locked(names, id, NULL, NULL);
}

static int ng_unlink(struct ng_store *store, const char *name) {
    int lock = ng_lock(store, LOCK_EX);
    if (lock < 0) return -1;
    char id[17];
    if (ng_resolve(store->names, name, id)) return ng_finish(lock, -1);
#ifdef NG_SCOPED_ABI
    int count = ng_count_locked(store->names, id, name, NULL);
#else
    struct ng_removals *batch = ng_removals_acquire(store->names);
    int count = 1;
    if (!ng_only_name(batch, id)) {
        // 扫描跳过待删名字。仅在该名字成功移除后发布，失败一律作废。
        if (batch) {
            batch->ready = 0;
            memset(batch->seen, 0, sizeof(batch->seen));
            memset(batch->aliases, 0, sizeof(batch->aliases));
        }
        count = ng_count_locked(store->names, id, name, batch);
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
#ifndef NG_SCOPED_ABI
    ng_removals_release(batch, !result);
#endif
    return ng_finish(lock, result);
}
