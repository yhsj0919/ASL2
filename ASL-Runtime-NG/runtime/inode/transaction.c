// Serialize changes to visible directory entries across processes. A dirty
// marker survives SIGKILL. Recovery runs under the same lock before reuse.
static int ng_reconcile(int root);
static _Thread_local unsigned ng_depth;
struct ng_transaction { int root; int nested; };

static void ng_end(struct ng_transaction *tx) {
    if (tx->nested) { --ng_depth; return; }
    if (tx->root < 0) return;
    int saved = errno;
    ng_host_call(SYS_unlinkat, tx->root, ".pending", 0, 0, 0);
    close(tx->root);
    --ng_depth;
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
static int ng_collect(int fd, struct ng_tokens *tokens, int depth, const struct stat *storage) {
    if (depth > 160) { errno = ELOOP; return -1; }
    int copy = ng_store_open(fd, ".", O_DIRECTORY | O_CLOEXEC);
    if (copy < 0) return -1;
    DIR *dir = fdopendir(copy);
    if (!dir) return ng_finish(copy, -1);
    struct dirent *(*next)(DIR *) = dlsym(RTLD_NEXT, "readdir");
    int result = -1;
    for (;;) {
        errno = 0;
        struct dirent *entry = next(dir);
        if (!entry) { result = errno ? -1 : 0; break; }
        const char *name = entry->d_name;
        if (!strcmp(name, ".") || !strcmp(name, "..")) continue;
        struct stat st;
        if (ng_host_call(SYS_newfstatat, fd, name, &st, AT_SYMLINK_NOFOLLOW, 0)) break;
        if (S_ISDIR(st.st_mode)) {
            if (st.st_dev == storage->st_dev && st.st_ino == storage->st_ino) continue;
            int child = ng_store_open(fd, name, O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
            if (child < 0) break;
            int rc = ng_collect(child, tokens, depth + 1, storage);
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
    struct ng_tokens tokens = {0};
    int guest = ng_store_open(AT_FDCWD, g_ddnatv_root, O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (guest < 0) return -1;
    struct stat storage;
    int rc = ng_host_call(SYS_fstat, root, &storage, 0, 0, 0);
    if (!rc) rc = ng_collect(guest, &tokens, 0, &storage);
    ng_finish(guest, rc);
    struct ng_store store;
    if (rc || ng_init(&store, root)) { free(tokens.items); return -1; }
    if (tokens.size) qsort(tokens.items, tokens.size, sizeof(uint64_t), ng_compare);
    int scan = ng_store_open(store.names, ".", O_DIRECTORY | O_CLOEXEC);
    DIR *dir = scan < 0 ? NULL : fdopendir(scan);
    if (!dir && scan >= 0) close(scan);
    rc = -1;
    while (dir) {
        errno = 0;
        struct dirent *entry = readdir(dir);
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
    if (dir) closedir(dir);
    ng_release(&store);
    free(tokens.items);
    return rc;
}

__attribute__((constructor)) static void ng_recover_pending(void) {
    const char *base = g_ddnatv_root;
    if (!base || !*base) return;
    char path[PATH_MAX];
    int len = snprintf(path, sizeof(path), "%s/var/lib/ng-inode/.pending", base);
    if (len < 0 || (size_t)len >= sizeof(path)) return;
    struct stat st;
    if (ng_host_call(SYS_newfstatat, AT_FDCWD, path, &st, AT_SYMLINK_NOFOLLOW, 0)) return;
    struct ng_transaction tx = {.root = -1};
    if (!ng_begin(&tx)) ng_end(&tx);
}
