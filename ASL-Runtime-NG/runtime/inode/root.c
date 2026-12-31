static long call_orig_syscall(long, unsigned long, unsigned long, unsigned long,
                              unsigned long, unsigned long, unsigned long);
#define ng_host_call(n, a, b, c, d, e) call_orig_syscall(n, (unsigned long)(a), \
    (unsigned long)(b), (unsigned long)(c), (unsigned long)(d), (unsigned long)(e), 0)
// A movable guest name points at a stable token. The existing names index
// records one token per directory entry, independent of parent renames.
#define NG_TOKEN ".ng-ref-"
static const char ng_name_hint[] = "user.ng.path.v1";

static int ng_apply_umask(mode_t *mode) {
    struct ng_tree_status status;
    if (getenv("NG_TREE_FD")) {
        if (ng_status_read(ng_status_origin, &status)) {
#ifdef NG_SCOPED_ABI
            // 仅静态代理的控制通道已关闭时使用内核通知中的调用线程号。
            // 不能使用代理自身的 umask，子程序可能已主动更改掩码。
            if (errno == ENOTCONN && ng_status_origin > 0) {
                long mask = ng_host_call(SYS_prctl, NG_SELF_CONTROL, NG_TREE_CHILD_UMASK,
                                         ng_status_origin, 0, 0);
                if (mask < 0) return -1;
                if (mask > 0777) { errno = EPROTO; return -1; }
                *mode &= ~(mode_t)mask;
                return 0;
            }
#endif
            return -1;
        }
    } else {
        int fd = ng_store_open(AT_FDCWD, "/proc/self/status", O_RDONLY | O_CLOEXEC);
        if (fd < 0) return -1;
        ssize_t size = ng_host_call(SYS_read, fd, status.text, 511, 0, 0);
        ng_finish(fd, size);
        if (size < 0) return -1;
        status.text[size] = 0;
    }
    const char *line = strstr(status.text, "\nUmask:");
    if (!line) { errno = EIO; return -1; }
    char *end;
    unsigned long mask = strtoul(line + sizeof("\nUmask:") - 1, &end, 8);
    if (*end != '\n' || mask > 0777) { errno = EIO; return -1; }
    *mode &= ~(mode_t)mask;
    return 0;
}
static const char *ng_host(int dir, const char *path, char buf[PATH_MAX]) {
    if (!path || !*path) return NULL;
    if (*path != '/') return path;
    const char *host = rewrite_path(path, buf, PATH_MAX);
    if (!host || !g_ddnatv_root_len || strncmp(host, g_ddnatv_root, g_ddnatv_root_len)
            || host[g_ddnatv_root_len] != '/') return NULL;
    return host;
}

static int ng_reference(int dir, const char *path, char guest[32]) {
    char buf[PATH_MAX], ref[25];
    const char *host = ng_host(dir, path, buf);
    if (!host) return 0;
    int saved = errno;
    long n = ng_host_call(SYS_readlinkat, dir, host, ref, sizeof(ref), 0);
    errno = saved;
    if (n != 24 || memcmp(ref, NG_TOKEN, 8)) return 0;
    ref[24] = 0;
    if (strspn(ref + 8, "0123456789abcdef") != 16) return 0;
    snprintf(guest, 32, "/ng/%s", ref + 8);
    return 1;
}

static void ng_remember_name(int fd, const char *pin, int dir, const char *host) {
    int saved = errno;
    char full[PATH_MAX];
    if (*host != '/') {
        char link[64], base[PATH_MAX];
        if (dir == AT_FDCWD) strcpy(link, "/proc/self/cwd");
        else snprintf(link, sizeof(link), "/proc/self/fd/%d", dir);
        long len = ng_host_call(SYS_readlinkat, AT_FDCWD, link, base, sizeof(base) - 1, 0);
        if (len <= 0) goto done;
        base[len] = 0;
        int size = snprintf(full, sizeof(full), "%s/%s", base, host);
        if (size < 0 || size >= (int)sizeof(full)) goto done;
        host = full;
    }
    if (is_path_prefix(host, g_ddnatv_root, g_ddnatv_root_len) && host[g_ddnatv_root_len] == '/') {
        const char *name = host + g_ddnatv_root_len;
        ng_attr_write(fd, pin, ng_name_hint, name, strlen(name), 0);
    }
done:
    errno = saved;
}

static void ng_random_id(char id[17]) {
    uint64_t value;
    ng_random_bytes(&value, sizeof(value));
    snprintf(id, 17, "%016" PRIx64, value);
}

static int ng_publish_ref(int dir, const char *host, const char *token) {
    char ref[25];
    snprintf(ref, sizeof(ref), NG_TOKEN "%s", token);
    return ng_host_call(SYS_symlinkat, ref, dir, host, 0, 0);
}

// 按 FD 托管时，路径只用于定位。并发替换后不能把原 FD 的属主写到新文件。
static int ng_promote_checked(int dir, const char *path, char guest[32], const struct stat *expected) {
    if (!expected && ng_reference(dir, path, guest)) return 1;
    char buf[PATH_MAX], id[17], token[17];
    const char *host = ng_host(dir, path, buf);
    if (!host) return 0;
    struct stat st;
    if (ng_host_call(SYS_newfstatat, dir, host, &st, AT_SYMLINK_NOFOLLOW, 0)) return -1;
    if (expected && (expected->st_ino != st.st_ino || expected->st_dev != st.st_dev)) {
        errno = ESTALE;
        return -1;
    }
    if (!S_ISREG(st.st_mode) || st.st_nlink != 1) return 0;
    struct ng_store store;
    if (ng_mount(&store)) return -1;
    int lock = ng_lock(&store, LOCK_EX);
    int result = -1, fd = -1;
    mode_t mode = 0;
    int made_owner_writable = 0;
    char pinned[64];
    const char *pin = NULL;
    if (lock < 0) goto out;
    if (!expected && ng_reference(dir, path, guest)) { result = 1; goto out; }
    // INODE-LINK: link/chown 只操作元数据，客体 root 不应因源文件为
    // 0200/0000 而被要求打开数据流。O_PATH 固定对象，不跟随末端符号链接。
    // fchown 的调用方可能持有 POSIX 记录锁。额外打开再关闭数据 FD 会解除锁。
    int metadata_only = expected || (!(st.st_mode & S_IRUSR) && !geteuid());
    fd = ng_host_call(SYS_openat, dir, host,
            (metadata_only ? O_PATH : O_RDONLY) | O_NOFOLLOW | O_CLOEXEC, 0, 0);
    if (fd < 0) goto out;
    struct stat current;
    if (ng_host_call(SYS_fstat, fd, &current, 0, 0, 0)) goto out;
    if (current.st_ino != st.st_ino || current.st_dev != st.st_dev) { errno = EAGAIN; goto out; }
    if (current.st_nlink != 1) { errno = EAGAIN; goto out; }
    // 对齐普通 stat 的身份映射。带 setgid 的父目录可能分配不同的组，
    // 托管前后必须看见同一对 UID/GID。
    present_owner_as_root(&current.st_uid, &current.st_gid);
    struct ng_owner owner = {current.st_uid, current.st_gid};
    mode = current.st_mode & 07777;
    if (metadata_only) {
        char actual[PATH_MAX];
        if (ng_attr_path(fd, pinned)) goto out;
        pin = pinned;
        long n = ng_host_call(SYS_readlinkat, AT_FDCWD, pin, actual, sizeof(actual), 0);
        if (n < 0) goto out;
        // 相对路径也要核对实际归属，不能给空间外的文件改权限。
        if (!g_ddnatv_root_len || (size_t)n <= g_ddnatv_root_len || n == sizeof(actual) ||
            memcmp(actual, g_ddnatv_root, g_ddnatv_root_len) || actual[g_ddnatv_root_len] != '/') {
            errno = EXDEV;
            goto out;
        }
    }
    // The host requires owner write permission to set user xattrs. The
    // published object retains the original guest mode, including 0444.
    if (!(mode & S_IWUSR)) {
        if (pin ? ng_host_call(SYS_fchmodat, AT_FDCWD, pin, mode | S_IWUSR, 0, 0)
                : ng_host_call(SYS_fchmod, fd, mode | S_IWUSR, 0, 0, 0)) goto out;
        made_owner_writable = 1;
    }
    if (ng_attr_write(fd, pin, owner_key, &owner, sizeof(owner), 0)
            || ng_attr_write(fd, pin, mode_key, &mode, sizeof(mode), 0)) goto out;
    ng_random_id(id);
    ng_random_id(token);
    if (ng_host_call(SYS_symlinkat, id, store.names, token, 0, 0)) goto out;
    if (ng_publish_ref(store.objects, id, token)) {
        ng_host_call(SYS_unlinkat, store.names, token, 0, 0, 0);
        goto out;
    }
    // Exchange the original inode with its reference without an ENOENT gap.
    if (ng_host_call(SYS_renameat2, dir, host, store.objects, id, RENAME_EXCHANGE)) {
        int error = errno;
        ng_host_call(SYS_unlinkat, store.objects, id, 0, 0, 0);
        ng_host_call(SYS_unlinkat, store.names, token, 0, 0, 0);
        errno = error;
        goto out;
    }
    // 仅在文件已进入私有对象库、客体权限已记录后，允许后端读取元数据。
    // 失败时先交换回去，不能让外部路径留下一个无效引用。
    if (pin && ng_host_call(SYS_fchmodat, AT_FDCWD, pin, mode | S_IRUSR | S_IWUSR, 0, 0)) {
        int error = errno;
        if (!ng_host_call(SYS_renameat2, dir, host, store.objects, id, RENAME_EXCHANGE)) {
            ng_host_call(SYS_unlinkat, store.objects, id, 0, 0, 0);
            ng_host_call(SYS_unlinkat, store.names, token, 0, 0, 0);
        }
        errno = error;
        goto out;
    }
    // Publish the same stat hint as ng_create under LOCK_EX. Removal
    // still verifies references against the live names directory.
    int one = 1;
    ng_attr_write(fd, pin, count_key, &one, sizeof(one), 0);
#ifdef NG_SCOPED_ABI
    // 普通文件首次 link 会先托管。等排他发布成功再记录唯一名字，
    // 后续创建临时硬链接即可在锁内证明候选完整，无需扫描整个空间。
    ng_note_new_name(store.names, id, token);
#endif
    ng_remember_name(fd, pin, dir, host);
    snprintf(guest, 32, "/ng/%s", token);
    result = 1;
out:
    if (fd >= 0) {
        int saved = errno;
        if (made_owner_writable && result != 1) {
            if (pin) ng_host_call(SYS_fchmodat, AT_FDCWD, pin, mode, 0, 0);
            else ng_host_call(SYS_fchmod, fd, mode, 0, 0, 0);
        }
        close(fd);
        errno = saved;
    }
    if (lock >= 0) ng_finish_lock(lock, result);
    ng_release(&store);
    return result;
}

static int ng_promote(int dir, const char *path, char guest[32]) {
    return ng_promote_checked(dir, path, guest, NULL);
}

static int ng_root_link(int source, const char *from, int dest, const char *to) {
    char guest[32], buf[PATH_MAX], token[17];
    const char *host = ng_host(dest, to, buf);
    if (!host) { errno = EXDEV; return -1; }
    int result = ng_promote(source, from, guest);
    if (result <= 0) { if (!result) errno = EOPNOTSUPP; return -1; }
    struct ng_store store;
    if (ng_mount(&store)) return -1;
    ng_random_id(token);
    result = ng_link(&store, guest + 4, token);
    if (!result && ng_publish_ref(dest, host, token)) {
        int saved = errno;
        ng_unlink(&store, token);
        errno = saved;
        result = -1;
    }
    ng_release(&store);
    return result;
}

static int ng_root_unlink(int dir, const char *path, const char *guest) {
    char buf[PATH_MAX];
    const char *host = ng_host(dir, path, buf);
    if (!host || ng_host_call(SYS_unlinkat, dir, host, 0, 0, 0)) return -1;
    if (!ng_guest_remove(guest)) return 0;
    int error = errno;
    ng_publish_ref(dir, host, guest + 4);
    errno = error;
    return -1;
}

static int ng_replace(int src, const char *from, int dest, const char *to, unsigned flags) {
    char source[32], target[32], from_buf[PATH_MAX], to_buf[PATH_MAX];
    if (flags) return 1;
    int source_managed = ng_reference(src, from, source);
    int target_managed = ng_reference(dest, to, target);
    if (!source_managed && !target_managed) return 1;
    if (source_managed && target_managed) {
        struct stat a, b;
        if (ng_guest_lookup(source, &a, NG_LOOKUP_IDENTITY) ||
            ng_guest_lookup(target, &b, NG_LOOKUP_IDENTITY)) return -1;
        if (a.st_ino == b.st_ino && a.st_dev == b.st_dev) return 0;
    }
    const char *a = ng_host(src, from, from_buf);
    const char *b = ng_host(dest, to, to_buf);
    if (!a || !b) { errno = EXDEV; return -1; }
    if (ng_host_call(SYS_renameat2, src, a, dest, b, 0)) return -1;
    if (source_managed) {
        struct stat st;
        char pin[64];
        int fd = ng_pin_object(source, pin, &st);
        if (fd >= 0) { ng_remember_name(fd, pin, dest, b); close(fd); }
    }
    return target_managed ? ng_guest_remove(target) : 0;
}

static void ng_dir_entry(DIR *dir, const char *name, unsigned char *type, uint64_t *ino) {
    if (*type != DT_LNK && *type != DT_UNKNOWN) return;
    int saved = errno;
    char guest[32];
    struct stat st;
    if (ng_reference(dirfd(dir), name, guest) &&
        !ng_guest_lookup(guest, &st, NG_LOOKUP_IDENTITY)) {
        *type = DT_REG;
        *ino = st.st_ino;
    }
    errno = saved;
}

struct dirent *readdir(DIR *dir) {
#ifdef NG_SCOPED_ABI
    struct ng_task_stream *s = ng_find_stream(dir, 0);
    if (s) return ng_next_task(s);
#endif
    struct dirent *(*next)(DIR *) = dlsym(RTLD_NEXT, "readdir");
    struct dirent *entry = next(dir);
    if (entry) ng_dir_entry(dir, entry->d_name, &entry->d_type, &entry->d_ino);
    return entry;
}

struct dirent64 *readdir64(DIR *dir) {
#ifdef NG_SCOPED_ABI
    _Static_assert(sizeof(struct dirent64) == sizeof(struct dirent), "arm64 dirent");
    struct ng_task_stream *s = ng_find_stream(dir, 0);
    if (s) return (struct dirent64 *)ng_next_task(s);
#endif
    struct dirent64 *(*next)(DIR *) = dlsym(RTLD_NEXT, "readdir64");
    struct dirent64 *entry = next(dir);
    if (entry) ng_dir_entry(dir, entry->d_name, &entry->d_type, &entry->d_ino);
    return entry;
}

typedef int (*ng_dir_compare)(const struct dirent **, const struct dirent **);

static int ng_compare_entries(const void *a, const void *b, void *context) {
    const struct dirent *left = *(struct dirent *const *)a;
    const struct dirent *right = *(struct dirent *const *)b;
    return (*(ng_dir_compare *)context)(&left, &right);
}

// glibc 的 scandir 内部不经过可拦截的 readdir。若直接交给 libc，
// 批量枚举会把托管普通文件当成软链，复制目录时甚至会跳过文件。
// 过滤、排序和最终结果必须使用同一个客体视图，真实软链仍为 DT_LNK。
// 上游在 LP64 上让 scandir64 与 scandir 共用入口。
static int ng_scan_dir(const char *path, struct dirent ***list,
                       int (*select_entry)(const struct dirent *), ng_dir_compare compare) {
    int saved = errno;
    DIR *dir = opendir(path);
    if (!dir) return -1;
    struct dirent **items = NULL;
    size_t used = 0, capacity = 0;
    for (;;) {
        errno = 0;
        struct dirent *entry = readdir(dir);
        if (!entry) break;
        if (select_entry && !select_entry(entry)) continue;
        if (used == INT_MAX) { errno = EOVERFLOW; break; }
        if (used == capacity) {
            capacity = capacity ? capacity * 2 : 16;
            struct dirent **more = realloc(items, capacity * sizeof(*items));
            if (!more) break;
            items = more;
        }
        items[used] = malloc(entry->d_reclen);
        if (!items[used]) break;
        memcpy(items[used++], entry, entry->d_reclen);
    }
    int error = errno;
    closedir(dir);
    if (error) {
        while (used) free(items[--used]);
        free(items);
        errno = error;
        return -1;
    }
    if (compare && used > 1)
        qsort_r(items, used, sizeof(*items), ng_compare_entries, &compare);
    *list = items;
    errno = saved;
    return (int)used;
}

// Resolve ordinary symlinks only for operations that follow the final component.
// The kernel resolves each parent relative to the caller's original dirfd.
static int ng_follow(int dir, const char *path, char guest[32]) {
    if (!path || !*path || ng_path(path)) return 0;
    char buf[PATH_MAX], next[PATH_MAX], current[PATH_MAX];
    const char *host = ng_host(dir, path, buf);
    if (!host) return 0;
    int saved = errno;
    for (int depth = 0; depth < 40; ++depth) {
        long n = ng_host_call(SYS_readlinkat, dir, host, next, sizeof(next) - 1, 0);
        errno = saved;
        if (n <= 0) return 0;
        next[n] = 0;
        if (n == 24 && !memcmp(next, NG_TOKEN, 8) &&
                strspn(next + 8, "0123456789abcdef") == 16) {
            memcpy(guest, "/ng/", 4);
            memcpy(guest + 4, next + 8, 17);
            return 1;
        }
        if (next[0] == '/') {
            host = ng_host(dir, next, buf);
            if (!host) return 0;
        } else {
            const char *slash = strrchr(host, '/');
            size_t len = slash ? (size_t)(slash + 1 - host) : 0;
            if (len + n >= sizeof(current)) return 0;
            memmove(current, host, len);
            memcpy(current + len, next, n + 1);
            host = current;
        }
    }
    return 0;
}

/* 2026-12：ng_native_access 已对同一路径做过 newfstatat。复用本次类型判断，
 * 仍以 O_DIRECTORY 打开后 fstat 的对象、属主和 ACL 为准，避免目录被替换后沿用旧权限。 */
static int ng_pin_directory(int dir,const char *host,int flags,struct stat *st) {
    int fd=ng_store_open(dir,host,O_DIRECTORY|O_CLOEXEC|((flags & AT_SYMLINK_NOFOLLOW)?O_NOFOLLOW:0));
    if (fd>=0 && (ng_host_call(SYS_fstat,fd,st,0,0,0) || ng_dir_meta(fd,st))) return ng_finish(fd,-1);
    return fd;
}

#ifdef NG_SCOPED_ABI
// GTK 在主题查找中对同一目录先 readlinkat、再 stat、最后打开核对。
// ng_search 已检查当前路径的父目录。仅对未重定向的只读资源查询，
// 用 O_DIRECTORY|O_NOFOLLOW 在一次打开中确认末级，ACL 仍按实际 FD
// 和本次身份计算。链接、普通文件和不确定的错误继续由原解析器处理。
static int ng_resource_access(int dir, const char *path, int mode, int flags) {
    if (flags || (mode & ~(R_OK|X_OK)) || ng_status_origin || !ng_display_session ||
        !path || (strncmp(path,"/usr/share/",11) && strncmp(path,"/usr/local/share/",17)) ||
        strstr(path,"/..") || !geteuid()) return 0;
    int saved = errno;
    char buf[PATH_MAX];
    const char *host = ng_host(dir, path, buf);
    if (host && !strcmp(host + g_ddnatv_root_len, path)) {
        struct stat st;
        int fd = ng_pin_directory(dir, host, AT_SYMLINK_NOFOLLOW, &st);
        if (fd >= 0) {
            if (ng_finish(fd, ng_dir_permit(fd, &st, mode))) return -1;
            errno = saved;
            return 1;
        }
        if (errno == ENOENT) return -1;
    }
    errno = saved;
    return 0;
}
#endif

/* -2 delegates a non-directory to the next resolver. Once a guest
 * directory was identified, errors must not expose host uid or mode. */
static int ng_directory(int dir,const char *path,int flags,struct stat *st) {
    char buf[PATH_MAX];
    const char *host=ng_host(dir,path,buf);
    if (!host || ng_host_call(SYS_newfstatat,dir,host,st,flags & AT_SYMLINK_NOFOLLOW,0)
            || !S_ISDIR(st->st_mode)) return -2;
    return ng_pin_directory(dir,host,flags,st);
}

/* 返回负值为失败，0 继续后续原生处理，1 表示本次 access 已得到最终结果。 */
static int ng_native_access_result(int dir, const char *path, int mode, int query) {
    if (!geteuid() || !path || !*path) return 0;
    char buf[PATH_MAX];
    const char *host = ng_host(dir, path, buf);
    if (!host) return 0;
    struct stat st;
    if (ng_host_call(SYS_newfstatat, dir, host, &st, 0, 0)) return 0;
    if (!S_ISREG(st.st_mode) && !S_ISDIR(st.st_mode)) return 0;
    if (S_ISDIR(st.st_mode)) {
        int fd=ng_pin_directory(dir,host,0,&st);
        if (fd<0) return -1;
        int rc=ng_finish(fd,ng_dir_permit(fd,&st,mode));
#ifdef NG_SCOPED_ABI
        /* 2026-12：GTK 会探测大批资源目录。access 对同一直接目录的 fstatat
         * 只会再次经 ng_directory 打开它；此处已有本次调用的代理 stat、目录 FD
         * 核实及 ACL 判定。仅结束无标志、绝对且未重映射的查询。非目录、命名空间
         * 视图、重定向及实际 open 仍走完整路径，决不跨请求保留许可或返回缓存 FD。 */
        if (!rc && query && !ng_status_origin && ng_display_session &&
            (!strncmp(path,"/usr/share/",11) || !strncmp(path,"/usr/local/share/",17)) &&
            !strstr(path,"/..") && !strcmp(host+g_ddnatv_root_len,path)) return 1;
#else
        (void)query;
#endif
        return rc;
    }
    st.st_uid = 0;
    st.st_gid = 0;
    return ng_permit(&st, mode);
}

static int ng_native_access(int dir, const char *path, int mode) {
    return ng_native_access_result(dir,path,mode,0);
}

static int ng_parent_write(int dir, const char *path) {
    if (!geteuid()) return 0;
    char parent[PATH_MAX];
    if (!path || strlen(path) >= sizeof(parent)) { errno = ENAMETOOLONG; return -1; }
    strcpy(parent, path);
    char *end = strrchr(parent, '/');
    if (!end) strcpy(parent, ".");
    else if (end == parent) parent[1] = 0;
    else *end = 0;
    return ng_native_access(dir, parent, W_OK | X_OK);
}

static int ng_create_user(int dir, const char *path, int flags, mode_t mode,struct ng_acl *acl,int n) {
    if (ng_parent_write(dir, path)) return -1;
    if (!n && ng_apply_umask(&mode)) return -1;
    char buf[PATH_MAX], token[17];
    const char *host = ng_host(dir, path, buf);
    if (!host) { errno = EACCES; return -1; }
    struct ng_store store;
    if (ng_mount(&store)) return -1;
    ng_random_id(token);
    int fd = ng_create(&store, token, (struct ng_owner){geteuid(), getegid()},
                       mode & 0777, flags & ~(O_CREAT | O_EXCL | O_TRUNC));
    if (fd >= 0 && ((n && ng_inherit(fd,acl,n,mode,0)) || ng_publish_ref(dir, host, token))) {
        int saved = errno;
        close(fd);
        ng_unlink(&store, token);
        errno = saved;
        fd = -1;
    }
    if (fd >= 0) ng_remember_name(fd, NULL, dir, host);
    ng_release(&store);
    return fd;
}
