/* Scoped, dynamic guest ABI. The supervisor holds the writer of each
 * reference pipe. References can survive exec, dup and queued SCM_RIGHTS.
 * No process-local fd number or path string proves object membership. */
#include <sys/ioctl.h>
#include <linux/nsfs.h>

static int ng_finish(int, int);
static ssize_t ng_guest_copy(pid_t, void *, uintptr_t, size_t, int);

static const char *ng_ns_component(const char *p) {
    while (*p == '/' || (*p == '.' && p[1] == '/')) ++p;
    return p;
}

/* Relative lookups may use a duplicated /proc fd from another thread, a
 * guest root fd or the current directory. Compare the backing directories
 * without opening a host procfs directory on the guest's behalf. */
static int ng_ns_base(int dir, int root) {
    if (!root && ng_is_proc_root(dir)) return 1;
    if (!g_ddnatv_root_len) return 0;
    char base[PATH_MAX];
    if (snprintf(base, sizeof(base), "%s%s", g_ddnatv_root, root ? "" : "/proc") >= (int)sizeof(base))
        return 0;
    struct stat expected, actual;
    return !call_orig_syscall(SYS_newfstatat, AT_FDCWD, (unsigned long)base,
                              (unsigned long)&expected, AT_SYMLINK_NOFOLLOW, 0, 0) &&
           S_ISDIR(expected.st_mode) &&
           !call_orig_syscall(SYS_newfstatat, dir, (unsigned long)".",
                              (unsigned long)&actual, 0, 0, 0) &&
           actual.st_dev == expected.st_dev && actual.st_ino == expected.st_ino;
}

/* -2 preserves the original file API. A recognized but unauthorized
 * namespace must never be resolved again in the host's /proc. */
static int ng_ns_type_at(int dir, const char *path) {
    if (!path || !*path || ng_status_origin) return -2;
    const char *p = ng_ns_component(path);
    int root = !strncmp(p, "proc/", 5);
    if (root) p = ng_ns_component(p + 5);
    else if (*path == '/') return -2;
    const char *number = NULL;
    if (!strncmp(p, "self/", 5)) p += 5;
    else if (!strncmp(p, "thread-self/", 12)) p += 12;
    else if (*p >= '1' && *p <= '9') {
        number = p;
        p += strspn(p, "0123456789");
        if (*p++ != '/') return -2;
    } else return -2;
    p = ng_ns_component(p);
    if (strncmp(p, "ns/", 3)) return -2;
    p = ng_ns_component(p + 3);
    int type = !strcmp(p, "user") ? CLONE_NEWUSER :
               !strcmp(p, "pid") ? CLONE_NEWPID :
               !strcmp(p, "net") ? CLONE_NEWNET : 0;
    if (!type || (*path != '/' && !ng_ns_base(dir, root))) return -2;
    if (number && strtol(number, NULL, 10) != getpid()) {
        errno = ENOENT;
        return -1;
    }
    return type;
}

static int ng_ns_pipe(int fd, struct stat *st) {
    if (call_orig_syscall(SYS_fstat, fd, (unsigned long)st, 0, 0, 0, 0) ||
        !S_ISFIFO(st->st_mode)) return 0;
    int flags = fcntl(fd, F_GETFL);
    return flags >= 0 && (flags & (O_ACCMODE | O_PATH)) == O_RDONLY;
}

static int ng_ns_open(int type, int flags) {
    if (type < 0) return type;
    if (ng_fs_hidden()) return -1;
    if (flags & O_PATH) { errno = EOPNOTSUPP; return -1; }
    if (flags & O_NOFOLLOW) { errno = ELOOP; return -1; }
    if (flags & O_DIRECTORY) { errno = ENOTDIR; return -1; }
    if (flags & (O_ACCMODE | O_CREAT | O_TRUNC | O_APPEND)) { errno = EACCES; return -1; }
    if (flags & ~(O_CLOEXEC | O_NONBLOCK | O_NOCTTY | O_LARGEFILE)) {
        errno = EINVAL;
        return -1;
    }
    int fd = -1;
    struct ng_ns_reply reply;
    if (ng_tree_exchange_fd(NG_TREE_NS_OPEN, type, &reply, sizeof(reply), -1, &fd)) return -1;
    struct stat st;
    if (!ng_ns_pipe(fd, &st)) { errno = EPROTO; return ng_finish(fd, -1); }
    /* The transport installs all rights with MSG_CMSG_CLOEXEC. Only this
     * descriptor's exec flag is mutable here, never the shared pipe flags. */
    if (!(flags & O_CLOEXEC) && fcntl(fd, F_SETFD, 0)) return ng_finish(fd, -1);
    return fd;
}

static int ng_ns_open_at(int dir, const char *path, int flags) {
    return ng_ns_open(ng_ns_type_at(dir, path), flags);
}

static int ng_ns_access(int dir, const char *path, int mode, int flags) {
    int type = ng_ns_type_at(dir, path);
    if (type < 0) return type;
    if ((flags & ~(AT_EACCESS | AT_SYMLINK_NOFOLLOW | AT_EMPTY_PATH)) ||
        (mode & ~(R_OK | W_OK | X_OK))) { errno = EINVAL; return -1; }
    if (mode & (W_OK | X_OK)) { errno = EACCES; return -1; }
    int fd = ng_ns_open(type, O_RDONLY | O_CLOEXEC);
    // 仅在控制 FD 已关闭时退回只读成员查询。open、ioctl 和跨进程路径
    // 仍要求原描述符能力，不能把复用的 FD 当作监督器通道。
    if (fd < 0 && errno == ENOTCONN)
        return (int)syscall(SYS_prctl, NG_SELF_CONTROL, NG_TREE_SELF_NS_ACCESS,
                            (unsigned)type, 0UL, 0UL);
    return fd < 0 ? -1 : ng_finish(fd, 0);
}

static int ng_ns_stat(int dir, const char *path, int flags, struct stat *out) {
    int type = ng_ns_type_at(dir, path);
    if (type < 0) return type;
    if (flags & ~(AT_SYMLINK_NOFOLLOW | AT_NO_AUTOMOUNT | AT_EMPTY_PATH)) {
        errno = EINVAL;
        return -1;
    }
    int fd = ng_ns_open(type, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    /* Report the real pipe's metadata even for lstat. There is no
     * synthetic symlink inode or kernel nsfs superblock to report. */
    return ng_finish(fd, fstat(fd, out));
}

static int ng_ns_statx(int dir, const char *path, int flags, unsigned mask, struct statx *out) {
    int fd = ng_ns_open_at(dir, path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return fd;
    int rc = call_orig_syscall(SYS_statx, fd, (unsigned long)"", flags | AT_EMPTY_PATH,
                               mask, (unsigned long)out, 0);
    if (!rc) present_owner_as_root(&out->stx_uid, &out->stx_gid);
    return ng_finish(fd, rc);
}

static ssize_t ng_ns_readlink(int dir, const char *path, char *buf, size_t cap) {
    int type = ng_ns_type_at(dir, path);
    if (type < 0) return type;
    if (!cap) { errno = EINVAL; return -1; }
    int fd = ng_ns_open(type, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    struct stat st;
    if (call_orig_syscall(SYS_fstat, fd, (unsigned long)&st, 0, 0, 0, 0)) return ng_finish(fd, -1);
    close(fd);
    char text[64];
    const char *name = type == CLONE_NEWUSER ? "user" : type == CLONE_NEWPID ? "pid" : "net";
    size_t n = snprintf(text, sizeof(text), "ng-%s:[%llu]", name, (unsigned long long)st.st_ino);
    if (n > cap) n = cap;
    if (!buf) { errno = EFAULT; return -1; }
    memcpy(buf, text, n);
    return n;
}

/* Only these four requests use the supervisor. Even an ordinary pipe
 * with matching flags is not a namespace until its transferred reference
 * has been authenticated. Other requests keep their original ioctl ABI. */
static int ng_ns_query(int fd, unsigned long request, unsigned long arg) {
    if ((request != NS_GET_NSTYPE && request != NS_GET_USERNS &&
         request != NS_GET_PARENT && request != NS_GET_OWNER_UID) || ng_status_origin) return -2;
    struct stat st;
    if (!ng_ns_pipe(fd, &st)) return -2;
    int related = -1;
    int want_fd = request == NS_GET_PARENT || request == NS_GET_USERNS;
    struct ng_ns_reply reply;
    if (ng_tree_exchange_fd(NG_TREE_NS_QUERY, request, &reply, sizeof(reply),
                            fd, want_fd ? &related : NULL)) return -1;
    if (want_fd) {
        if (!ng_ns_pipe(related, &st)) { errno = EPROTO; return ng_finish(related, -1); }
        return related;
    }
    if (request == NS_GET_NSTYPE) return reply.type;
    uid_t owner = reply.owner;
    if (!arg || ng_guest_copy(ng_native_pid(), &owner, arg, sizeof(owner), 1) != sizeof(owner)) {
        errno = EFAULT;
        return -1;
    }
    return 0;
}

/* Guest DRM_VERSION. A guest driver may opt in to translate its own native
 * ABI. No provider runs in the supervisor or receives extra host rights. */
struct ng_drm_version {
    int version[3];
    struct { size_t len; uintptr_t data; } fields[3];
};
static int ng_guest_ioctl(int fd, unsigned long request, unsigned long arg) {
    if (ng_session_device.ioctl && _IOC_TYPE(request) == 'V' && !ng_status_origin) {
        int handled = ng_session_device.ioctl(fd, request, arg);
        if (handled != -2) return handled;
    }
    if (request != _IOWR('d', 0, struct ng_drm_version))
        return ng_ns_query(fd, request, arg);
    const char *enabled = getenv("NG_RENDER_PROVIDER");
    if (!enabled || strcmp(enabled, "1")) return -2;
    int saved = errno;
    typedef int (*query_fn)(int, int *, const char **);
    static query_fn query;
    query_fn get = __atomic_load_n(&query, __ATOMIC_ACQUIRE);
    if (!get) {
        void *provider = dlopen("libng-render.so.1", RTLD_LOCAL | RTLD_NOW);
        if (!provider) { errno = saved; return -2; }
        get = (query_fn)dlsym(provider, "ng_render_version_v1");
        query_fn empty = NULL;
        if (!get || !__atomic_compare_exchange_n(&query, &empty, get, 0,
                                                    __ATOMIC_RELEASE, __ATOMIC_RELAXED)) {
            dlclose(provider);
            if (!empty) { errno = saved; return -2; }
            get = empty;
        }
    }
    struct ng_drm_version info;
    const char *values[3] = {0};
    int version[3] = {0};
    int status = get(fd, version, values);
    if (status == -2) { errno = saved; return -2; }
    if (status) return -1;
    pid_t self = ng_native_pid();
    if (!arg || ng_guest_copy(self, &info, arg, sizeof(info), 0) != sizeof(info)) goto fault;
    memcpy(info.version, version, sizeof(version));
    for (int i = 0; i < 3; i++) {
        size_t size = values[i] ? strlen(values[i]) : 0;
        size_t n = info.fields[i].len < size ? info.fields[i].len : size;
        if (n && info.fields[i].data &&
            ng_guest_copy(self, (void *)values[i], info.fields[i].data, n, 1) != (ssize_t)n)
            goto fault;
        info.fields[i].len = size;
    }
    if (ng_guest_copy(self, &info, arg, sizeof(info), 1) != sizeof(info)) goto fault;
    errno = saved;
    return 0;
fault:
    errno = EFAULT;
    return -1;
}

/* On Linux/AArch64 the optional third ioctl argument is passed in x2.
 * Use its original word for forwarding. Do not va_arg an omitted argument
 * or infer the presence of a pointer from _IOC_SIZE (OWNER_UID uses _IO). */
int ng_ioctl_entry(int, unsigned long, unsigned long) __asm__("ioctl");
int ng_ioctl_entry(int fd, unsigned long request, unsigned long arg) {
    int result = ng_guest_ioctl(fd, request, arg);
    if (result != -2) return result;
    typedef int (*ioctl_fn)(int, unsigned long, ...);
    static ioctl_fn cached;
    ioctl_fn next = __atomic_load_n(&cached, __ATOMIC_ACQUIRE);
    if (!next) {
        next = dlsym(RTLD_NEXT, "ioctl");
        if (next) __atomic_store_n(&cached, next, __ATOMIC_RELEASE);
    }
    if (next) return next(fd, request, arg);
    return call_orig_syscall(SYS_ioctl, fd, request, arg, 0, 0, 0);
}
