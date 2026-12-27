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
    arc4random_buf(&random_id, sizeof(random_id));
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
    if (flags & (O_CREAT | O_DIRECTORY)) { errno = EINVAL; return -1; }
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
        arc4random_buf(current, sizeof(current));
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
            arc4random_buf(next, sizeof(next));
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

// Ordinary processes need not read every symlink again during a run of
// deletions. Each column counts one 16-bit part of every live object ID.
// A bucket hit by just one name proves uniqueness for a freshly resolved
// name; collisions can only force a full scan. Never decrement buckets.
// The supervised path keeps its separate, per-token memo above.
struct ng_removals {
    dev_t device;
    ino_t directory;
    struct timespec changed;
    uint64_t generation[2];
    unsigned char hits[4][65536];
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
        arc4random_buf(generation, sizeof(generation));
        if (fsetxattr(names, alias_key, generation, sizeof(generation), XATTR_CREATE)) goto fail;
    } else if (n != sizeof(generation)) goto fail;
    if (!(generation[0] || generation[1]) || ng_names_stat(names, &st)) goto fail;
    if (ng_batch.device != st.st_dev || ng_batch.directory != st.st_ino ||
            ng_batch.changed.tv_sec != st.st_ctim.tv_sec ||
            ng_batch.changed.tv_nsec != st.st_ctim.tv_nsec ||
            memcmp(ng_batch.generation, generation, sizeof(generation))) {
        ng_batch.directory = 0;
        ng_batch.device = st.st_dev;
        memcpy(ng_batch.generation, generation, sizeof(generation));
        memset(ng_batch.hits, 0, sizeof(ng_batch.hits));
    }
    return &ng_batch;
fail:
    __atomic_clear(&ng_batch_busy, __ATOMIC_RELEASE);
    return NULL;
}

static void ng_removals_release(struct ng_removals *batch, int names, int success) {
    if (!batch) return;
    int saved = errno;
    struct stat st;
    if (success && !ng_names_stat(names, &st)) {
        batch->directory = st.st_ino;
        batch->changed = st.st_ctim;
    } else batch->directory = 0;
    __atomic_clear(&ng_batch_busy, __ATOMIC_RELEASE);
    errno = saved;
}

static int ng_only_name(struct ng_removals *batch, const char *id) {
    if (!batch || !batch->directory) return 0;
    uint64_t key = strtoull(id, NULL, 16);
    for (unsigned i = 0; i < 4; ++i, key >>= 16)
        if (batch->hits[i][key & 0xffff] == 1) return 1;
    return 0;
}
#endif

static int ng_count_locked(int names, const char *id, const char *removing,
                           struct ng_removals *populate) {
#ifdef NG_SCOPED_ABI
    (void)populate;
#endif
    int fd = openat(names, ".", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (fd < 0) return -1;
    DIR *dir = fdopendir(fd);
    if (!dir) return ng_finish(fd, -1);
#ifdef NG_STORE_READLINK
    // The guest's readdir resolves visible links back to data inodes.
    // Doing that for each index entry recurses through path translation.
    struct dirent *(*next)(DIR *) = dlsym(RTLD_NEXT, "readdir");
    if (!next) { closedir(dir); errno = ENOSYS; return -1; }
#else
    struct dirent *(*next)(DIR *) = readdir;
#endif
#ifdef NG_SCOPED_ABI
    struct ng_link_index *index = ng_link_index_acquire(names, removing != NULL);
#endif
    int count = 0;
    for (;;) {
        errno = 0;
        struct dirent *entry = next(dir);
        if (!entry) {
            if (errno) count = -1;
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
        if (populate) {
            uint64_t key = strtoull(current, NULL, 16);
            for (unsigned i = 0; i < 4; ++i, key >>= 16) {
                unsigned char *hit = &populate->hits[i][key & 0xffff];
                if (*hit < 2) ++*hit;
            }
        }
        if (!strcmp(id, current)) count++;
#endif
    }
    int error = errno;
#ifdef NG_SCOPED_ABI
    if (index) __atomic_clear(&ng_links_busy, __ATOMIC_RELEASE);
#endif
    closedir(dir);
    errno = error;
    return count;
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
    // The first scan excludes the name about to be removed. Publish the
    // result only after that exact removal succeeds, never on rollback.
    int count = ng_only_name(batch, id) ? 1 : ng_count_locked(store->names, id, name,
            batch && !batch->directory ? batch : NULL);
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
    ng_removals_release(batch, store->names, !result);
#endif
    return ng_finish(lock, result);
}
