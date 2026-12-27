// Serialize changes to visible directory entries across processes. A dirty
// marker survives SIGKILL. Recovery runs under the same lock before reuse.
static int ng_reconcile(int root);
static _Thread_local unsigned ng_depth;
struct ng_transaction { int root; int nested; };

static int ng_finish_transaction(struct ng_transaction *tx) {
    if (tx->nested) { --ng_depth; return 0; }
    if (tx->root < 0) return 0;
    int rc = ng_host_call(SYS_unlinkat, tx->root, ".pending", 0, 0, 0);
    close(tx->root);
    --ng_depth;
    return rc;
}

static void ng_end(struct ng_transaction *tx) {
    int saved = errno;
    ng_finish_transaction(tx);
    errno = saved;
}

static int ng_begin(struct ng_transaction *tx) {
    if (ng_depth) { tx->nested = 1; ++ng_depth; return 0; }
    char buf[PATH_MAX];
    const char *path = rewrite_path("/var/lib/ng-inode", buf, sizeof(buf));
    int root = ng_store_open(AT_FDCWD, path, O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (root < 0) return -1;
    if (flock(root, LOCK_EX)) return ng_finish(root, -1);
    ++ng_depth;
    int fd = ng_store_open(root, ".pending", O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
    if (fd < 0) {
        if (errno != EEXIST || ng_reconcile(root)) {
            --ng_depth;
            return ng_finish(root, -1);
        }
    } else close(fd);
    tx->root = root;
    return 0;
}

#define NG_WRITE() \
    struct ng_transaction tx __attribute__((cleanup(ng_end))) = {.root = -1}; \
    if (ng_begin(&tx)) return -1

// Collect references before changing the index. Never follow guest symlinks.
struct ng_tokens { uint64_t *items; size_t size, capacity; };
typedef struct dirent *(*ng_raw_readdir)(DIR *);
static int ng_collect(int fd, struct ng_tokens *tokens, int depth, const struct stat *storage,
                      ng_raw_readdir next) {
    if (depth > 160) { errno = ELOOP; return -1; }
    int copy = ng_store_open(fd, ".", O_DIRECTORY | O_CLOEXEC);
    if (copy < 0) return -1;
    DIR *dir = fdopendir(copy);
    if (!dir) return ng_finish(copy, -1);
    int result = -1;
    for (;;) {
        errno = 0;
        struct dirent *entry = next(dir);
        if (!entry) { result = errno ? -1 : 0; break; }
        const char *name = entry->d_name;
        if (!strcmp(name, ".") || !strcmp(name, "..")) continue;
        // Only directories and symlinks can contain managed references.
        // Keep stat as the authority on filesystems without d_type.
        if (entry->d_type != DT_DIR && entry->d_type != DT_LNK && entry->d_type != DT_UNKNOWN) continue;
        struct stat st;
        if (ng_host_call(SYS_newfstatat, fd, name, &st, AT_SYMLINK_NOFOLLOW, 0)) break;
        if (S_ISDIR(st.st_mode)) {
            if (st.st_dev == storage->st_dev && st.st_ino == storage->st_ino) continue;
            int child = ng_store_open(fd, name, O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
            if (child < 0) break;
            int rc = ng_collect(child, tokens, depth + 1, storage, next);
            ng_finish(child, rc);
            if (rc) break;
        } else if (S_ISLNK(st.st_mode)) {
            char ref[25];
            long n = ng_host_call(SYS_readlinkat, fd, name, ref, sizeof(ref), 0);
            if (n < 0) break;
            if (n != 24 || memcmp(ref, NG_TOKEN, 8)) continue;
            ref[24] = 0;
            if (strspn(ref + 8, "0123456789abcdef") != 16) continue;
            if (tokens->size == tokens->capacity) {
                size_t capacity = tokens->capacity ? tokens->capacity * 2 : 128;
                void *data = reallocarray(tokens->items, capacity, sizeof(uint64_t));
                if (!data) break;
                tokens->items = data;
                tokens->capacity = capacity;
            }
            tokens->items[tokens->size++] = strtoull(ref + 8, NULL, 16);
        }
    }
    int saved = errno;
    closedir(dir);
    errno = saved;
    return result;
}

static int ng_compare(const void *a, const void *b) {
    uint64_t x = *(const uint64_t *)a, y = *(const uint64_t *)b;
    return (x > y) - (x < y);
}

static int ng_reconcile(int root) {
    // Both scans need the raw entries. The guest readdir translates links
    // via ng_guest_stat, which would try to lock names again.
    ng_raw_readdir next = dlsym(RTLD_NEXT, "readdir");
    if (!next) { errno = ENOSYS; return -1; }
    struct ng_tokens tokens = {0};
    int guest = ng_store_open(AT_FDCWD, g_ddnatv_root, O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (guest < 0) return -1;
    struct stat storage;
    int rc = ng_host_call(SYS_fstat, root, &storage, 0, 0, 0);
    if (!rc) rc = ng_collect(guest, &tokens, 0, &storage, next);
    ng_finish(guest, rc);
    struct ng_store store;
    if (rc || ng_init(&store, root)) { free(tokens.items); return -1; }
    if (tokens.size) qsort(tokens.items, tokens.size, sizeof(uint64_t), ng_compare);
    // Match the normal write order (root, then names). Stat readers only
    // hold names, so exclude them while invalidating and retiring aliases.
    int lock = ng_lock(&store, LOCK_EX);
    if (lock < 0) { ng_release(&store); free(tokens.items); return -1; }
    int scan = ng_store_open(store.names, ".", O_DIRECTORY | O_CLOEXEC);
    DIR *dir = scan < 0 ? NULL : fdopendir(scan);
    if (!dir && scan >= 0) close(scan);
    rc = -1;
    while (dir) {
        errno = 0;
        struct dirent *entry = next(dir);
        if (!entry) { rc = errno ? -1 : 0; break; }
        const char *name = entry->d_name;
        if (strlen(name) != 16 || strspn(name, "0123456789abcdef") != 16) continue;
        uint64_t value = strtoull(name, NULL, 16);
        if (tokens.size && bsearch(&value, tokens.items, tokens.size, sizeof(value), ng_compare)) continue;
        char id[17];
        if (ng_resolve(store.names, name, id)) break;
        char placeholder[32];
        if (ng_reference(store.objects, id, placeholder)) {
            if (strcmp(placeholder + 4, name)) { errno = EIO; break; }
            if (ng_host_call(SYS_unlinkat, store.objects, id, 0, 0, 0)) break;
        } else if (ng_invalidate_count(&store, id) && errno != ENOENT) break;
        // Keep the mapping for inspection. Old QA mounts could also contain
        // user-chosen 16-digit hexadecimal names.
        char retired[64];
        snprintf(retired, sizeof(retired), ".recovered-%s-%s", name, id);
        if (ng_host_call(SYS_renameat2, store.names, name, root, retired, RENAME_NOREPLACE)) break;
    }
    int saved = errno;
    if (dir) closedir(dir);
    close(lock);
    ng_release(&store);
    free(tokens.items);
    errno = saved;
    return rc;
}

static int ng_check_pending(void) {
    const char *base = g_ddnatv_root;
    if (!base || !*base) return -1;
    char path[PATH_MAX];
    int len = snprintf(path, sizeof(path), "%s/var/lib/ng-inode/.pending", base);
    if (len < 0 || (size_t)len >= sizeof(path)) return -1;
    struct stat st;
    if (ng_host_call(SYS_newfstatat, AT_FDCWD, path, &st, AT_SYMLINK_NOFOLLOW, 0))
        return errno == ENOENT ? 0 : -1;
    if (!S_ISREG(st.st_mode)) return -1;
    struct ng_transaction tx = {.root = -1};
    if (ng_begin(&tx)) return -1;
    return ng_finish_transaction(&tx);
}

__attribute__((constructor)) static void ng_recover_pending(void) {
    int saved = errno;
    const char *flag = getenv("NG_INODE_PREFLIGHT");
    int preflight = flag && !strcmp(flag, "1");
    if (preflight) unsetenv("NG_INODE_PREFLIGHT");
    int rc = ng_check_pending();
    if (preflight) {
        // Only the explicit launcher check must fail before main. A missing
        // or incompatible hook must not be mistaken for a successful check.
        static const char ready[] = "NG_INODE_READY\n";
        if (rc || ng_host_call(SYS_write, STDOUT_FILENO, ready, sizeof(ready)-1, 0, 0)
                != (long)sizeof(ready)-1) _exit(74);
    }
    errno = saved;
}
