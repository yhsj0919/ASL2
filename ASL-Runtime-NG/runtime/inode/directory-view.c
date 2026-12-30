/* Read-only guest directory metadata for resource consumers. Some Linux
 * file brokers mediate stat and open on absolute names but have no API
 * for xattrs or openat(fd, ".."). Do not request any extra broker rights.
 * Retain only metadata, without path names, file contents or open handles.
 * The table is built while single-threaded, then only read, including in
 * children of a fork server. No decisions or credentials are cached. */
struct ng_dir_info {
    dev_t dev;
    ino_t ino;
    struct timespec changed;
    uid_t uid;
    gid_t gid;
    mode_t mode;
    int acl_size;
    const struct ng_acl *acl;
};

enum { NG_VIEW_DIRS = 256, NG_VIEW_ACLS = 16 };
static struct ng_dir_info ng_view_dirs[NG_VIEW_DIRS];
static struct ng_acl ng_view_acls[NG_VIEW_ACLS];
static unsigned ng_view_count, ng_view_acl_count;

static int ng_same_dir(const struct ng_dir_info *info, const struct stat *st) {
    return S_ISDIR(st->st_mode) && info->dev == st->st_dev && info->ino == st->st_ino &&
        info->changed.tv_sec == st->st_ctim.tv_sec &&
        info->changed.tv_nsec == st->st_ctim.tv_nsec;
}

static const struct ng_dir_info *ng_view_match(struct stat *st) {
    for (unsigned i = 0; i < ng_view_count; ++i) {
        const struct ng_dir_info *info = &ng_view_dirs[i];
        if (!ng_same_dir(info, st)) continue;
        st->st_uid = info->uid;
        st->st_gid = info->gid;
        st->st_mode = info->mode;
        return info;
    }
    return NULL;
}

/* Reject inconsistent reads or an unreadable ACL. A negative xattr result
 * only means "absent" for ENODATA or a filesystem without xattr support. */
static int ng_view_remember(int fd, int mode) {
    struct stat st, end;
    if (call_orig_syscall(SYS_fstat, fd, (unsigned long)&st, 0, 0, 0, 0) ||
        !S_ISDIR(st.st_mode)) return -1;
    const struct ng_dir_info *known = ng_view_match(&st);
    if (known) return ng_acl_permit(&st, mode, known->acl, known->acl_size);
    if (ng_view_count >= NG_VIEW_DIRS || ng_read_dir_meta(fd, &st)) return -1;
    struct ng_dir_info record = {
        .dev = st.st_dev, .ino = st.st_ino, .changed = st.st_ctim,
        .uid = st.st_uid, .gid = st.st_gid, .mode = st.st_mode
    };
    struct ng_acl acl;
    ssize_t n = fgetxattr(fd, acl_key, &acl, sizeof(acl));
    if (n < 0) {
        if (errno != ENODATA && errno != ENOTSUP) return -1;
    } else {
        mode_t m = 0;
        if (ng_view_acl_count >= NG_VIEW_ACLS || ng_validate_acl(&acl, n, &m)) return -1;
        record.acl_size = (int)n;
        record.acl = &ng_view_acls[ng_view_acl_count];
        memcpy(&ng_view_acls[ng_view_acl_count], &acl, n);
    }
    if (call_orig_syscall(SYS_fstat, fd, (unsigned long)&end, 0, 0, 0, 0) ||
        !ng_same_dir(&record, &end)) return -1;
    if (record.acl) ++ng_view_acl_count;
    ng_view_dirs[ng_view_count++] = record;
    return ng_acl_permit(&st, mode, record.acl, record.acl_size);
}

static int ng_view_component(const char *s, size_t n) {
    return n && n <= NAME_MAX && !(s[0] == '.' && (n == 1 || (n == 2 && s[1] == '.')));
}

/* Only walk searchable directories, never traverse a symlink or a bind
 * outside the space. Depth, entries and metadata have independent limits. */
static void ng_view_descend(int fd, unsigned depth, unsigned *budget) {
    if (!depth || !*budget || ng_view_count >= NG_VIEW_DIRS) { close(fd); return; }
    DIR *d = fdopendir(fd);
    if (!d) { close(fd); return; }
    struct dirent *(*next)(DIR *) = dlsym(RTLD_NEXT, "readdir");
    struct dirent *item;
    while (next && *budget && ng_view_count < NG_VIEW_DIRS && (item = next(d))) {
        --*budget;
        if ((item->d_type != DT_DIR && item->d_type != DT_UNKNOWN) ||
            !ng_view_component(item->d_name, strlen(item->d_name))) continue;
        int child = ng_store_open(fd, item->d_name, O_RDONLY|O_DIRECTORY|O_CLOEXEC|O_NOFOLLOW);
        if (child < 0) continue;
        if (ng_view_remember(child, R_OK|X_OK)) close(child);
        else ng_view_descend(child, depth - 1, budget);
    }
    closedir(d);
}

static void ng_view_seed(int root, const char *path, unsigned *budget) {
    if (!path || path[0] != '/' || !path[1] || strlen(path) >= PATH_MAX) return;
    int fd = root;
    for (const char *s = path + 1; *s;) {
        size_t len = strcspn(s, "/");
        if (!ng_view_component(s, len)) break;
        char name[NAME_MAX + 1];
        memcpy(name, s, len);
        name[len] = 0;
        int child = ng_store_open(fd, name, O_RDONLY|O_DIRECTORY|O_CLOEXEC|O_NOFOLLOW);
        if (fd != root) close(fd);
        if (child < 0) return;
        fd = child;
        s += len;
        if (ng_view_remember(fd, *s || !budget ? X_OK : R_OK|X_OK)) break;
        if (!*s && !budget) break;
        if (!*s) { ng_view_descend(fd, 6, budget); return; }
        ++s;
    }
    if (fd != root) close(fd);
}

static void ng_view_user_fonts(int fd, const char *base, const char *suffix, unsigned *budget) {
    if (!base || *base != '/') return;
    char path[PATH_MAX];
    int n = snprintf(path, sizeof(path), "%s/%s", base, suffix);
    if (n > 0 && (size_t)n < sizeof(path)) ng_view_seed(fd, path, budget);
}

__attribute__((constructor(105))) static void ng_prepare_dir_view(void) {
    if (!ng_space_boundary.valid || !geteuid()) return;
    const char *data = getenv("XDG_DATA_HOME"), *home = getenv("HOME");
    if (!ng_display_session && (!data || *data != '/')) return;
    int saved = errno;
    int fd = ng_store_open(AT_FDCWD, g_ddnatv_root, O_RDONLY|O_DIRECTORY|O_NOFOLLOW|O_CLOEXEC);
    if (fd >= 0) {
        unsigned budget = 2048;
        if (ng_display_session) {
            ng_view_seed(fd, ng_input_directory, NULL);
            ng_view_seed(fd, "/usr/share/fonts", &budget);
            ng_view_seed(fd, "/usr/local/share/fonts", &budget);
            ng_view_seed(fd, "/etc/fonts", &budget);
            ng_view_seed(fd, "/var/cache/fontconfig", &budget);
            // GTK 会反复查找图标。只收录共享入口，不枚举各主题、尺寸和图标文件。
            ng_view_seed(fd, "/usr/share/icons", NULL);
        }
        if (data && *data == '/') ng_view_user_fonts(fd, data, "fonts", &budget);
        else ng_view_user_fonts(fd, home, ".local/share/fonts", &budget);
        if (ng_display_session) ng_view_user_fonts(fd, home, ".fonts", &budget);
        close(fd);
    }
    errno = saved;
}

/* A hit still needs fresh, broker-approved, no-follow stats of every
 * component. The actual open/stat/access follows the normal Linux path.
 * Any unrecognized identity falls back to the full live permission walk.
 * Never substitute a cached success for a broker refusal. */
static int ng_view_search(char *parent, const struct ng_dir_info **verified) {
    if (!ng_view_count || !is_path_prefix(parent, g_ddnatv_root, g_ddnatv_root_len) ||
        parent[g_ddnatv_root_len] != '/') return -2;
    int saved = errno;
    char *s = parent + g_ddnatv_root_len + 1;
    while (*s) {
        size_t len = strcspn(s, "/");
        if (!ng_view_component(s, len)) return -2;
        char sep = s[len];
        s[len] = 0;
        struct stat st;
        long rc = call_orig_syscall(SYS_newfstatat, AT_FDCWD, (unsigned long)parent,
                                    (unsigned long)&st, AT_SYMLINK_NOFOLLOW, 0, 0);
        s[len] = sep;
        if (rc) return -2;
        const struct ng_dir_info *info = ng_view_match(&st);
        if (!info) return -2;
        if (ng_acl_permit(&st, X_OK, info->acl, info->acl_size)) return -1;
        // 每个前缀均已用当前身份检过搜索权限。只交给这一次调用，不能跨路径
        // 或跨凭据缓存许可。下一段未命中时由实际父目录 FD 核对是否走回此处。
        *verified = info;
        if (!sep) break;
        s += len + 1;
    }
    errno = saved;
    return 0;
}
