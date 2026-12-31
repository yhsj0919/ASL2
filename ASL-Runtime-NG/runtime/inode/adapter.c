#include <sys/sysmacros.h>
#include <linux/memfd.h>
#include "tree_client.h"
static long call_orig_syscall(long, unsigned long, unsigned long, unsigned long,
                              unsigned long, unsigned long, unsigned long);
/* The static broker sets this to the syscall origin for the duration of
 * each request. Dynamic callers are identified by SCM_CREDENTIALS. */
static __thread pid_t ng_status_origin;
#ifdef NG_SCOPED_ABI
#include "namespace-ng.c"
#endif
#include "identity-ng.c"
static int ng_store_open(int dir, const char *path, int flags, ...) {
    int mode = 0;
    if (flags & O_CREAT) {
        va_list args;
        va_start(args, flags);
        mode = va_arg(args, int);
        va_end(args);
    }
    return call_orig_syscall(SYS_openat, dir, (unsigned long)path, flags, mode, 0, 0);
}
/* Metadata operations must not open another data descriptor. Closing it
 * would cancel the process's POSIX locks on the very same inode. */
static int ng_remove_count(int fd, const char *key) {
    struct stat st;
    if (call_orig_syscall(SYS_fstat, fd, (unsigned long)&st, 0, 0, 0, 0)) return -1;
    if (!S_ISREG(st.st_mode)) { errno = EIO; return -1; }
    char path[64];
    snprintf(path, sizeof(path), "/proc/self/fd/%d", fd);
    return call_orig_syscall(SYS_removexattr, (unsigned long)path, (unsigned long)key, 0, 0, 0, 0);
}
#define NG_REMOVE_COUNT ng_remove_count
#define NG_STORE_FSTAT(fd,st) call_orig_syscall(SYS_fstat, fd, (unsigned long)(st), 0, 0, 0, 0)
#define NG_STORE_READLINK(dir,name,buf,n) call_orig_syscall(SYS_readlinkat, dir, (unsigned long)(name), (unsigned long)(buf), n, 0, 0)
#ifdef NG_SCOPED_ABI
// 只用于锁内已经解析出一个名字的操作。不能用它判断文件存在、授权，
// 也不能用于已脱离目录的打开 FD。旧监督器或受限子域保留原计数流程。
static int ng_session_single(int names, const char *id) {
    if (!ng_display_session || ng_status_origin) return 0;
    int saved = errno;
    struct stat st;
    int single = !NG_STORE_FSTAT(names, &st) &&
        call_orig_syscall(SYS_prctl, NG_FS_CONTROL, NG_FS_SINGLE_NAME,
                          st.st_dev, st.st_ino, strtoull(id, NULL, 16), 0) == 1;
    errno = saved;
    return single;
}
#define NG_STORE_SINGLE ng_session_single
// 只在快照无法给出答案时调用。每次续读只接受本线程的游标，
// 旧 ABI、受限子域、并发占用或错误一律回到原本锁内的逐条计数。
static int ng_session_count(int names, const char *id) {
    // 静态程序的代理同样在持锁后计算精确名字数。这里不查询客体
    // 路径、不作授权判断，不可把代理的身份用于目标进程的权限检查。
    // 若按 ng_status_origin 排除静态请求，应用助手仍逐个读取整个索引。
    if (!ng_display_session) return 0;
    int saved = errno;
    struct stat st;
    long n = 0;
    if (!NG_STORE_FSTAT(names, &st)) {
        n = call_orig_syscall(SYS_prctl, NG_FS_CONTROL, NG_FS_COUNT_NAMES,
                              st.st_dev, st.st_ino, strtoull(id, NULL, 16), 0);
        while (n >= (1L << 32))
            n = call_orig_syscall(SYS_prctl, NG_FS_CONTROL, NG_FS_COUNT_MORE, n, 0, 0, 0);
    }
    errno = saved;
    return n > 0 && n <= INT32_MAX ? (int)n : 0;
}
#define NG_STORE_EXACT ng_session_count
#endif
#define openat ng_store_open
#define unlinkat(dir, name, flags) call_orig_syscall(SYS_unlinkat, dir, (unsigned long)(name), flags, 0, 0, 0)
#include "store.c"
#undef unlinkat
#undef openat
#undef NG_REMOVE_COUNT
#undef NG_STORE_FSTAT
#undef NG_STORE_READLINK
#undef NG_STORE_SINGLE
#undef NG_STORE_EXACT

// QA mount. Keep internal objects separate from the guest-visible names.
static int ng_path(const char *path) {
    return path && !strncmp(path, "/ng/", 4);
}

static void ng_release(struct ng_store *store) {
    int saved = errno;
    close(store->names);
    close(store->objects);
    errno = saved;
}

static int ng_mount(struct ng_store *store) {
    char buf[PATH_MAX];
    const char *host = rewrite_path("/var/lib/ng-inode", buf, sizeof(buf));
    int root = ng_store_open(AT_FDCWD, host, O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (root < 0) return -1;
    int result = ng_init(store, root);
    return ng_finish(root, result);
}


static int ng_permit(const struct stat *st, int mode) {
    uid_t uid = geteuid();
    int group = getegid() == st->st_gid || ng_groups(0, NULL, st->st_gid, 1) == 1;
    unsigned shift = uid == st->st_uid ? 6 : group ? 3 : 0;
    if (mode & ~7) { errno = EINVAL; return -1; }
    if (uid == 0 ? (!(mode & X_OK) || S_ISDIR(st->st_mode) || (st->st_mode & 0111))
                 : (((st->st_mode >> shift) & mode) == (unsigned)mode)) return 0;
    errno = EACCES;
    return -1;
}

/* POSIX record locks belong to the process. Closing even an unrelated
 * data fd for the same inode drops those locks. Pin lookups with O_PATH
 * (FMODE_PATH) and read their xattrs through the pinned proc link. Never
 * retry a permission error or reopen the object as a data descriptor. */
static int ng_attr_path(int fd, char path[64]) {
    long flags = call_orig_syscall(SYS_fcntl, fd, F_GETFL, 0, 0, 0, 0);
    if (flags < 0 || !(flags & O_PATH)) { errno = EBADF; return -1; }
    snprintf(path, 64, "/proc/self/fd/%d", fd);
    return 0;
}

static ssize_t ng_attr_read(int fd, const char *pin, const char *key, void *buf, size_t size) {
    char path[64];
    if (!pin) {
        int saved = errno;
        ssize_t n = fgetxattr(fd, key, buf, size);
        if (n >= 0 || errno != EBADF || ng_attr_path(fd, path)) return n;
        errno = saved;
        pin = path;
    }
    return call_orig_syscall(SYS_getxattr, (unsigned long)pin, (unsigned long)key,
                             (unsigned long)buf, size, 0, 0);
}

static int ng_attr_write(int fd, const char *pin, const char *key, const void *buf, size_t size, int flags) {
    if (!pin) return fsetxattr(fd, key, buf, size, flags);
    return call_orig_syscall(SYS_setxattr, (unsigned long)pin, (unsigned long)key,
                             (unsigned long)buf, size, flags, 0);
}

static int ng_stat_count(int names, int fd, const char *pin, const char *id, const char *resolved) {
    int count;
    ssize_t n = ng_attr_read(fd, pin, count_key, &count, sizeof(count));
    if (n == sizeof(count) && count > 0) return count;
    if (n < 0 && errno != ENODATA && errno != ENOTSUP) return -1;
    // 路径查询已在同一把锁内验证一个名字。fstat 只有打开的 FD，
    // 不能据此假设名字还在，必须重查全部候选。
    count = resolved ? ng_count_locked(names, id, NULL, NULL, resolved) : ng_count(names, id);
    if (count > 0) {
        int saved = errno;
        ng_attr_write(fd, pin, count_key, &count, sizeof(count), 0);
        errno = saved;
    }
    return count;
}

static int ng_read_dir_meta(int fd,struct stat *st) {
    struct ng_owner o;
    mode_t m;
    st->st_uid=st->st_gid=0;
    ssize_t n=ng_attr_read(fd,NULL,owner_key,&o,sizeof(o));
    if (n==sizeof(o)) { st->st_uid=o.uid; st->st_gid=o.gid; }
    else if (n>=0) { errno=EIO; return -1; }
    else if (errno!=ENODATA && errno!=ENOTSUP) return -1;
    n=ng_attr_read(fd,NULL,mode_key,&m,sizeof(m));
    if (n==sizeof(m)) st->st_mode=S_IFDIR|(m&07777);
    else if (n>=0) { errno=EIO; return -1; }
    else if (errno!=ENODATA && errno!=ENOTSUP) return -1;
    return 0;
}

#include "acl.c"
#ifdef NG_SCOPED_ABI
#include "directory-view.c"
#endif
static int ng_dir_meta(int fd,struct stat *st) {
#ifdef NG_SCOPED_ABI
    if (ng_view_match(st)) return 0;
#endif
    return ng_read_dir_meta(fd,st);
}

static int ng_dir_permit(int fd,struct stat *st,int mode) {
#ifdef NG_SCOPED_ABI
    const struct ng_dir_info *info = ng_view_match(st);
    if (info) return ng_acl_permit(st, mode, info->acl, info->acl_size);
#endif
    return ng_fd_permit(fd,NULL,st,mode);
}

static int ng_metadata(int fd, const char *pin, struct stat *st) {
    struct ng_owner owner;
    mode_t mode;
    if (call_orig_syscall(SYS_fstat,fd,(unsigned long)st,0,0,0,0)) return -1;
    if (!S_ISREG(st->st_mode)) { errno = EIO; return -1; }
    ssize_t n = ng_attr_read(fd, pin, owner_key, &owner, sizeof(owner));
    if (n == sizeof(owner)) n = ng_attr_read(fd, pin, mode_key, &mode, sizeof(mode));
    else { if (n >= 0) errno = EIO; return -1; }
    if (n != sizeof(mode)) { if (n >= 0) errno = EIO; return -1; }
    st->st_uid = owner.uid;
    st->st_gid = owner.gid;
    st->st_mode = S_IFREG | (mode & 07777);
    return 0;
}

// readdir 和 rename 的同对象判断只需要类型及物理 inode。避免仅为目录
// 展示而在链接数缓存缺失时持锁扫描整个 names。身份、类型和元数据检查
// 仍在同一把共享锁下进行，完整 stat 和访问权限检查不走这个分支。
enum { NG_LOOKUP_STAT = -1, NG_LOOKUP_IDENTITY = -2 };
static int ng_guest_lookup(const char *path, struct stat *st, int access_mode) {
    int saved = errno;
    struct ng_store store;
    if (ng_mount(&store)) return -1;
    int lock = ng_lock(&store, LOCK_SH);
    int result = -1;
    char id[17];
    if (lock >= 0 && !ng_resolve(store.names, path + 4, id)) {
        int fd = ng_store_open(store.objects, id, O_PATH | O_CLOEXEC | O_NOFOLLOW);
        if (fd >= 0) {
            char pin[64];
            snprintf(pin, sizeof(pin), "/proc/self/fd/%d", fd);
            if (!ng_metadata(fd, pin, st)) {
                if (access_mode >= 0) result = ng_fd_permit(fd, pin, st, access_mode);
                else if (access_mode == NG_LOOKUP_IDENTITY) result = 0;
                else {
                    int count = ng_stat_count(store.names, fd, pin, id, path + 4);
                    if (count > 0) { st->st_nlink = count; result = 0; }
                    else if (!count) errno = ENOENT;
                }
            }
            ng_finish(fd, result);
        }
    }
    if (lock >= 0) ng_finish_lock(lock, result);
    ng_release(&store);
    if (!result) errno = saved;
    return result;
}

static int ng_guest_stat(const char *path, struct stat *st) {
    return ng_guest_lookup(path, st, NG_LOOKUP_STAT);
}

static int ng_guest_access(const char *path, int mode) {
    struct stat st;
    if (mode & ~7) { errno = EINVAL; return -1; }
    return ng_guest_lookup(path, &st, mode);
}

static int ng_guest_open(const char *path, int flags, mode_t mode) {
    // O_PATH 忽略创建、截断和访问模式，不能让探测触发下方的创建分支。
    // 对普通 open 在剥掉 O_CREAT 之前检查互斥的目录创建组合。
    if (flags & O_PATH) flags &= O_PATH | O_CLOEXEC | O_DIRECTORY | O_NOFOLLOW;
    else if ((flags & (O_DIRECTORY | O_CREAT)) == (O_DIRECTORY | O_CREAT)) {
        errno = EINVAL;
        return -1;
    }
    struct ng_store store;
    if (ng_mount(&store)) return -1;
    int fd;
    if ((flags & (O_CREAT | O_EXCL | O_DIRECTORY)) == (O_CREAT | O_EXCL)) {
        // 排他创建只查名字。临时打开再关闭已存在的数据 inode 会撤销本进程
        // 通过其他 FD 持有的 POSIX 记录锁，即使本次 open 最终返回 EEXIST。
        // 名字不存在时仍由 ng_create 排他发布，竞争者不能覆盖已有条目。
        int lock = ng_lock(&store, LOCK_SH);
        if (lock < 0) { ng_release(&store); return -1; }
        char id[17];
        if (!ng_resolve(store.names, path + 4, id)) errno = EEXIST;
        fd = ng_finish_lock(lock, -1);
    } else {
        fd = ng_open(&store, path + 4, flags & ~(O_CREAT | O_EXCL | O_TRUNC));
    }
    if (fd < 0 && errno == ENOENT && (flags & O_CREAT)) {
        fd = ng_create(&store, path + 4, (struct ng_owner){geteuid(), getegid()},
                       mode & 0777, flags & ~(O_CREAT | O_EXCL | O_TRUNC));
    } else if (fd >= 0) {
        struct stat st;
        int access_mode = (flags & O_ACCMODE) == O_RDONLY ? R_OK :
                (flags & O_ACCMODE) == O_RDWR ? R_OK | W_OK : W_OK;
        if (flags & O_TRUNC) access_mode |= W_OK;
        if (!(flags & O_PATH) && (ng_metadata(fd, NULL, &st) || ng_fd_permit(fd,NULL,&st,access_mode)
                || ((flags & O_TRUNC) && ftruncate(fd, 0)))) fd = ng_finish(fd, -1);
    }
    ng_release(&store);
    return fd;
}

/* Return an internal metadata pin only after confirming the stored object
 * is a regular file with a valid owner and mode. */
static int ng_pin_object(const char *path, char pin[64], struct stat *st) {
    struct ng_store store;
    if (ng_mount(&store)) return -1;
    int fd = ng_open(&store, path + 4, O_PATH | O_CLOEXEC);
    ng_release(&store);
    if (fd < 0) return -1;
    snprintf(pin, 64, "/proc/self/fd/%d", fd);
    if (ng_metadata(fd, pin, st)) return ng_finish(fd, -1);
    return fd;
}

static int ng_guest_owner(const char *path, uid_t uid, gid_t gid) {
    if (geteuid()) { errno = EPERM; return -1; }
    struct stat st;
    char pin[64];
    int fd = ng_pin_object(path, pin, &st);
    if (fd < 0) return -1;
    struct ng_owner owner = {uid == (uid_t)-1 ? st.st_uid : uid, gid == (gid_t)-1 ? st.st_gid : gid};
    return ng_finish(fd, ng_attr_write(fd, pin, owner_key, &owner, sizeof(owner), XATTR_REPLACE));
}

static int ng_guest_mode(const char *path, mode_t mode) {
    struct stat st;
    char pin[64];
    int fd = ng_pin_object(path, pin, &st);
    if (fd < 0) return -1;
    if (geteuid() && geteuid() != st.st_uid) { errno = EPERM; return ng_finish(fd, -1); }
    mode &= 07777;
    return ng_finish(fd, ng_attr_write(fd, pin, mode_key, &mode, sizeof(mode), XATTR_REPLACE));
}

static int ng_guest_link(const char *from, const char *to) {
    if (!ng_path(from) || !ng_path(to)) { errno = EXDEV; return -1; }
    struct ng_store store;
    if (ng_mount(&store)) return -1;
    int result = ng_link(&store, from + 4, to + 4);
    ng_release(&store);
    return result;
}

static int ng_guest_remove(const char *path) {
    struct ng_store store;
    if (ng_mount(&store)) return -1;
    int result = ng_unlink(&store, path + 4);
    ng_release(&store);
    return result;
}

static int ng_fd_stat(int fd, struct stat *st) {
    if (!call_orig_syscall(SYS_fstat,fd,(unsigned long)st,0,0,0,0) && S_ISDIR(st->st_mode)) {
        if (ng_dir_meta(fd,st)) return -1;
        return 1;
    }
    char link[64], path[PATH_MAX];
    snprintf(link, sizeof(link), "/proc/self/fd/%d", fd);
    ssize_t n = call_orig_syscall(SYS_readlinkat, AT_FDCWD, (unsigned long)link,
                                  (unsigned long)path, sizeof(path) - 1, 0, 0);
    if (n <= 0) return 0;
    path[n] = 0;
    const char *prefix = "/var/lib/ng-inode/objects/";
    if (!g_ddnatv_root_len || strncmp(path, g_ddnatv_root, g_ddnatv_root_len)
            || strncmp(path + g_ddnatv_root_len, prefix, strlen(prefix))) return 0;
    char *id = path + g_ddnatv_root_len + strlen(prefix);
    if (strspn(id, "0123456789abcdef") != 16) return 0;
    id[16] = 0;
    if (ng_metadata(fd, NULL, st)) return -1;
    // The last object name is gone. An open fd remains valid, even if
    // the old token or object number is subsequently allocated again.
    if (!st->st_nlink) return 1;
    struct ng_store store;
    if (ng_mount(&store)) return -1;
    int lock = ng_lock(&store, LOCK_SH);
    int count = lock < 0 ? -1 : ng_stat_count(store.names, fd, NULL, id, NULL);
    if (lock >= 0) ng_finish_lock(lock, count);
    ng_release(&store);
    if (count < 0) return -1;
    st->st_nlink = count;
    return 1;
}

static int ng_status_read(pid_t tid, struct ng_tree_status *status) {
    if (ng_tree_exchange(NG_TREE_STATUS, tid, status, sizeof(*status))) return -1;
    if (!status->length || status->length >= sizeof(status->text)) { errno = EPROTO; return -1; }
    status->text[status->length] = 0;
    return 0;
}

#include "root.c"
#include "transaction.c"

static int ng_host_value(const char *value) {
    return strstr(value, "/data/user/") || strstr(value, "/data/user_de/")
            || strstr(value, "/data/data/") || strstr(value, "/data/app/")
            || strstr(value, "/mnt/expand/") || (g_ddnatv_root_len && strstr(value, g_ddnatv_root));
}

static size_t ng_proc_environment(char *data, size_t length) {
    size_t written = 0;
    for (size_t offset = 0; offset < length;) {
        char *entry = data + offset;
        size_t size = strnlen(entry, length - offset);
        if (size == length - offset) break;
        if (strncmp(entry, "DDNATV_", 7) && strncmp(entry, "LD_PRELOAD=", 11)
                && strncmp(entry, "NG_INPUT_DIRECTORY=", 19) && strncmp(entry, "NG_GUEST_LIBRARY_DIRS=", 22)
                && !ng_host_value(entry)) {
            memmove(data + written, entry, size + 1);
            written += size + 1;
        }
        offset += size + 1;
    }
    return written;
}

static size_t ng_proc_maps(char *data, size_t length) {
    size_t written = 0;
    for (size_t offset = 0; offset < length;) {
        char *line = data + offset;
        char *end = memchr(line, '\n', length - offset);
        if (!end) end = data + length;
        char *path = memchr(line, '/', end - line);
        if (path) {
            size_t prefix = path - line;
            memmove(data + written, line, prefix);
            written += prefix;
            size_t size = end - path;
            if (g_ddnatv_root_len < size && path[g_ddnatv_root_len] == '/'
                    && !memcmp(path, g_ddnatv_root, g_ddnatv_root_len)) {
                path += g_ddnatv_root_len;
                size -= g_ddnatv_root_len;
            } else {
                char saved = *end;
                *end = '\0';
                if (ng_host_value(path)) size = 0;
                *end = saved;
            }
            memmove(data + written, path, size);
            written += size;
        } else {
            memmove(data + written, line, end - line);
            written += end - line;
        }
        offset = end - data;
        if (offset < length) { data[written++] = '\n'; ++offset; }
    }
    return written;
}

static int ng_search(int dir, const char *path, int mutate);

/* MOUNT-VIEW: 在没有实体 procfs 的空间，/etc/mtab 通常是指向
 * ../proc/self/mounts 的链接。包管理器用它确认根目录可写。保留镜像里的
 * 链接，按需给读取者生成原有的最小根挂载视图。普通文件、自定义链接、
 * 已挂载的文件系统、受限域及要求不跟随链接的打开都保留原路径行为。 */
#ifndef NG_SCOPED_ABI
static int ng_read_mtab(const char *path, int flags, struct ng_tree_status *status) {
    if (strcmp(path, "/etc/mtab") || (flags & O_NOFOLLOW)) return -2;
    if (ng_search(AT_FDCWD, path, 0)) return -1;
    char buf[PATH_MAX], link[32];
    const char *file = rewrite_path(path, buf, sizeof(buf));
    if (!file || file == path || !strcmp(file, path)) return -2;
    int saved = errno;
    long length = ng_host_call(SYS_readlinkat, AT_FDCWD, file, link, sizeof(link) - 1, 0);
    struct stat st;
    if (length > 0 && length < (long)sizeof(link) - 1) {
        link[length] = 0;
        if ((!strcmp(link, "../proc/self/mounts") || !strcmp(link, "../proc/mounts")) &&
            ng_host_call(SYS_newfstatat, AT_FDCWD, file, &st, 0, 0) < 0 && errno == ENOENT) {
            static const char root[] = "ng-root / auto rw 0 0\n";
            memcpy(status->text, root, sizeof(root));
            status->length = sizeof(root) - 1;
            errno = saved;
            return 0;
        }
    }
    errno = saved;
    return -2;
}
#endif

/* -2 means the original open should handle this path. */
static int ng_open_proc_view_as(int dir, const char *path, int flags, pid_t supervised) {
#ifndef NG_SCOPED_ABI
    /* A proc dirfd followed by openat("self/fd/") or "self/task/" must see
     * the same live directory as the corresponding absolute guest path.
     * Unlike space inodes, procfs objects have no guest owner xattr. Walking
     * their ancestors would assign them to virtual root and reject the
     * caller's own directory. Restrict this to a verified proc mount and
     * exact read-only directory names; let Linux enforce the original openat.
     * A supervisor must never resolve "self" on a child's behalf. */
    if (!supervised && !ng_status_origin && dir >= 0 && path && (flags & O_DIRECTORY)
            && !(flags & ~(O_DIRECTORY | O_CLOEXEC | O_NONBLOCK | O_LARGEFILE | O_NOFOLLOW))
            && (!strcmp(path, "self/fd/") || !strcmp(path, "self/fd")
                || !strcmp(path, "self/task/") || !strcmp(path, "self/task"))) {
        char buffer[PATH_MAX];
        const char *mount = rewrite_path("/proc", buffer, sizeof(buffer));
        struct stat expected, actual;
        if (mount && !strcmp(mount, "/proc")
                && !ng_host_call(SYS_newfstatat, AT_FDCWD, mount, &expected, 0, 0)
                && !ng_host_call(SYS_fstat, dir, &actual, 0, 0, 0)
                && expected.st_dev == actual.st_dev && expected.st_ino == actual.st_ino)
            return ng_store_open(dir, path, flags);
    }
#endif
#ifdef NG_SCOPED_ABI
    char relative_proc[128];
    if (!supervised && !ng_status_origin && path) {
        if (!strncmp(path, "/proc/", 6) && ng_fs_hidden()) return -1;
        if (!strcmp(path, "/proc") || !strcmp(path, "/proc/")) return ng_proc_root(flags);
        int ns = ng_ns_open_at(dir, path, flags);
        if (ns != -2) return ns;
        if (*path != '/' && ng_is_proc_root(dir)) {
            /* A read-only reference to the same guest proc anchor can
             * be duplicated for a thread count. Never follow a name or
             * give the caller an open directory on the host's /proc. */
            if ((!strcmp(path, ".") || !strcmp(path, "./")) &&
                (flags & O_DIRECTORY) && !(flags & ~(O_CLOEXEC | O_DIRECTORY | O_LARGEFILE)) &&
                ng_fs_op(NG_FS_STATE, 0, 0) > 0) {
                int access = fcntl(dir, F_GETFL);
                if (access < 0 || (access & (O_PATH | O_ACCMODE))) { errno = EACCES; return -1; }
                return fcntl(dir, (flags & O_CLOEXEC) ? F_DUPFD_CLOEXEC : F_DUPFD, 0);
            }
            if ((!strcmp(path, "self/fd/") || !strcmp(path, "self/fd")) &&
                (flags & O_DIRECTORY) && !(flags & ~(O_CLOEXEC | O_DIRECTORY | O_NONBLOCK | O_LARGEFILE))) {
                long audit = ng_fs_op(NG_FS_AUDIT, 0, 0);
                if (audit == 1)
                    return call_orig_syscall(SYS_prctl, NG_SELF_DIRECTORY, NG_FD_LIST, dir, 0, 0, 0);
                // 延迟审计时，外层进程可在进入子域前检查自己的 FD。
                // 只接受已核验的 proc 锚点和固定只读目录，不能代查其他 PID。
                if (audit == 0 && ng_fs_op(NG_FS_CHILD_AUDIT, 0, 0) == 1 &&
                    ng_fs_op(NG_FS_STATE, 0, 0) == 0) {
                    int error, fd;
                    if (ng_tree_exchange_fd(NG_TREE_SELF_FDS, dir, &error, sizeof(error), -1, &fd))
                        return -1;
                    if (fd < 0 || ng_fs_op(NG_FS_IS_FD_LIST, fd, fd) != 1) {
                        if (fd >= 0) close(fd);
                        errno = EPROTO;
                        return -1;
                    }
                    return fd;
                }
            }
            if (ng_fs_hidden()) return -1;
            if (snprintf(relative_proc, sizeof(relative_proc), "/proc/%s", path) >= (int)sizeof(relative_proc)) {
                errno = ENAMETOOLONG;
                return -1;
            }
            path = relative_proc;
        }
        int map = ng_open_map(path, flags);
        if (map != -2) return map;
    }
#endif
    if (!path || (flags & (O_ACCMODE | O_PATH | O_DIRECTORY | O_CREAT | O_TRUNC))) return -2;
    struct ng_tree_status status;
    int snapshot = -2;
#ifdef NG_SCOPED_ABI
    /* openat inside a static broker must not re-enter this path with the
     * broker's own authority on behalf of its more restricted child. */
    if (!supervised && !ng_status_origin) snapshot = ng_scoped_proc(path, &status);
#else
    if (!supervised && !ng_status_origin) snapshot = ng_read_mtab(path, flags, &status);
#endif
    if (snapshot == -2 && !strcmp(path, "/proc/self/status") && getenv("NG_TREE_FD"))
        snapshot = ng_status_read(supervised, &status);
    if (snapshot != -2) {
        if (snapshot < 0) return -1;
        int fd = ng_host_call(SYS_memfd_create, "ng-status", MFD_ALLOW_SEALING |
                ((flags & O_CLOEXEC) ? MFD_CLOEXEC : 0), 0, 0, 0);
        if (fd < 0) return -1;
        if (write(fd, status.text, status.length) != (ssize_t)status.length ||
            fcntl(fd, F_ADD_SEALS, F_SEAL_SEAL | F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_WRITE) < 0 ||
            lseek(fd, 0, SEEK_SET) < 0) return ng_finish(fd, -1);
        return fd;
    }
    const char *field = strrchr(path, '/');
    field = field ? field + 1 : path;
    int environment = !strcmp(field, "environ");
    if (!environment && strcmp(field, "maps")) return -2;
    char absolute[PATH_MAX];
    if (*path != '/') {
        if (dir == AT_FDCWD) return -2;
        char link[64], base[PATH_MAX];
        snprintf(link, sizeof(link), "/proc/self/fd/%d", dir);
        long count = ng_host_call(SYS_readlinkat, AT_FDCWD, link, base, sizeof(base) - 1, 0);
        if (count <= 0) return -2;
        base[count] = 0;
        int size = snprintf(absolute, sizeof(absolute), "%s/%s", base, path);
        if (size < 0 || size >= (int)sizeof(absolute)) return -2;
        path = absolute;
    }
    if (strncmp(path, "/proc/", 6)) return -2;
    const char *process = path + 6;
    pid_t pid;
    if (!strncmp(process, "self/", 5) && process + 5 == strrchr(path, '/') + 1) pid = getpid();
    else if (!strncmp(process, "thread-self/", 12) && process + 12 == strrchr(path, '/') + 1) pid = getpid();
    else {
        if (*process < '1' || *process > '9') return -2;
        char *end;
        long number = strtol(process, &end, 10);
        if (number <= 0 || number > INT_MAX || strcmp(end, environment ? "/environ" : "/maps")) return -2;
        pid = number;
    }
    init_ddnatv_hook();
    if (pid != getpid() && pid != supervised) {
        char *root, *binds, resolved[PATH_MAX];
        if (!proc_view_of(pid, &root, &binds)) return -2;
        ddnatv_kernel_path(root, strlen(root), resolved, sizeof(resolved));
        free(root);
        free(binds);
        if (strcmp(resolved, g_ddnatv_root)) return -2;
    }
    size_t length;
    int whole;
    char *data = read_proc_file(path, &length, &whole);
    if (!data) return -1;
    if (!whole) { free(data); errno = EIO; return -1; }
    length = environment ? ng_proc_environment(data, length) : ng_proc_maps(data, length);
    int output = ng_host_call(SYS_memfd_create, field, MFD_CLOEXEC | MFD_ALLOW_SEALING, 0, 0, 0);
    if (output < 0) { free(data); return -1; }
    int ok = write(output, data, length) == (ssize_t)length
        && fcntl(output, F_ADD_SEALS, F_SEAL_WRITE | F_SEAL_GROW | F_SEAL_SHRINK | F_SEAL_SEAL) == 0;
    free(data);
    if (!ok) return ng_finish(output, -1);
    char link[64];
    snprintf(link, sizeof(link), "/proc/self/fd/%d", output);
    int readonly = ng_store_open(AT_FDCWD, link, O_RDONLY | (flags & O_CLOEXEC));
    return ng_finish(output, readonly);
}

static int ng_open_proc_view(int dir, const char *path, int flags) {
    return ng_open_proc_view_as(dir, path, flags, 0);
}

static ssize_t ng_proc_root_link(const char *path, char *buf, size_t cap) {
    const char *rest;
    pid_t pid = proc_root_pid(path, &rest);
    if (!pid || *rest) return -2;
    char *root, *binds;
    if (!proc_view_of(pid, &root, &binds)) return -2;
    char resolved[PATH_MAX];
    ddnatv_kernel_path(root, strlen(root), resolved, sizeof(resolved));
    free(root);
    free(binds);
    if (strcmp(resolved, g_ddnatv_root)) return -2;
    if (!cap) { errno = EINVAL; return -1; }
    buf[0] = '/';
    return 1;
}

/* Legacy objects have no name hint. Search only on explicit FD readlink,
 * and never follow guest symlinks while walking the directory tree. */
static int ng_find_inode_name(int dir, struct ng_store *store, const char *object,
                              char *path, size_t used, unsigned depth, unsigned *remaining) {
    int fd = ng_store_open(dir, ".", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (fd < 0) return 0;
    DIR *entries = fdopendir(fd);
    if (!entries) { close(fd); return 0; }
    struct dirent *(*next)(DIR *) = dlsym(RTLD_NEXT, "readdir");
    struct dirent *entry;
    int found = 0;
    while (*remaining && (entry = next(entries))) {
        --*remaining;
        const char *name = entry->d_name;
        if (!strcmp(name, ".") || !strcmp(name, "..")) continue;
        size_t size = strlen(name);
        if (used + 1 + size >= PATH_MAX) continue;
        path[used] = '/';
        memcpy(path + used + 1, name, size + 1);
        if (!strcmp(path, "/var/lib/ng-inode")) continue;
        unsigned char kind = entry->d_type;
        if (kind == DT_UNKNOWN) {
            struct stat st;
            if (ng_host_call(SYS_newfstatat, fd, name, &st, AT_SYMLINK_NOFOLLOW, 0)) continue;
            kind = S_ISDIR(st.st_mode) ? DT_DIR : S_ISLNK(st.st_mode) ? DT_LNK : DT_REG;
        }
        if (kind == DT_LNK) {
            char token[25], id[17];
            long count = ng_host_call(SYS_readlinkat, fd, name, token, sizeof(token), 0);
            if (count == 24 && !memcmp(token, NG_TOKEN, 8)) {
                token[count] = 0;
                if (!ng_resolve(store->names, token + 8, id) && !strcmp(id, object)) {
                    found = 1;
                    break;
                }
            }
        } else if (kind == DT_DIR && depth < 64) {
            int child = ng_store_open(fd, name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
            if (child >= 0) {
                found = ng_find_inode_name(child, store, object, path, used + size + 1, depth + 1, remaining);
                close(child);
                if (found) break;
            }
        }
    }
    closedir(entries);
    return found;
}

static ssize_t ng_display_inode_name(char *buf, ssize_t length, size_t cap) {
    // LOCPATH 只给程序目录 FD。应用用 readlink 反查这些描述符时，
    // 归档的只读视图也属于客体语言目录，不能泄漏 Android 缓存路径。
    if (ng_archive_dir && length > 0) {
        size_t n = strlen(ng_archive_dir);
        static const char guest[] = "/usr/lib/locale";
        if ((size_t)length >= n && !memcmp(buf, ng_archive_dir, n) &&
            ((size_t)length == n || buf[n] == '/')) {
            size_t suffix = (size_t)length - n;
            if (suffix + sizeof(guest) - 1 > cap) { errno = ERANGE; return -1; }
            memmove(buf + sizeof(guest) - 1, buf + n, suffix);
            memcpy(buf, guest, sizeof(guest) - 1);
            return (ssize_t)(sizeof(guest) - 1 + suffix);
        }
    }
    static const char prefix[] = "/var/lib/ng-inode/objects/";
    if (length != sizeof(prefix) - 1 + 16 || memcmp(buf, prefix, sizeof(prefix) - 1)) return length;
    int saved = errno;
    char object[17], backing[PATH_MAX], name[PATH_MAX], reference[32], resolved[17];
    memcpy(object, buf + sizeof(prefix) - 1, 16);
    object[16] = 0;
    if (strspn(object, "0123456789abcdef") != 16) return length;
    int size = snprintf(backing, sizeof(backing), "%s%s%s", g_ddnatv_root, prefix, object);
    if (size < 0 || size >= (int)sizeof(backing)) return length;
    long count = ng_host_call(SYS_getxattr, backing, ng_name_hint, name, sizeof(name) - 1, 0);
    struct ng_store store;
    if (ng_mount(&store)) { errno = saved; return length; }
    int match = 0;
    if (count > 0 && name[0] == '/') {
        name[count] = 0;
        if (ng_reference(AT_FDCWD, name, reference)) {
            match = !ng_resolve(store.names, reference + 4, resolved) && !strcmp(resolved, object);
        }
    }
    if (!match) {
        int root = ng_store_open(AT_FDCWD, g_ddnatv_root, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
        unsigned remaining = 250000;
        if (root >= 0) {
            match = ng_find_inode_name(root, &store, object, name, 0, 0, &remaining);
            close(root);
        }
        if (match) {
            count = strlen(name);
            ng_host_call(SYS_setxattr, backing, ng_name_hint, name, count, 0);
        }
    }
    ng_release(&store);
    if (match && (size_t)count <= cap) {
        memcpy(buf, name, count);
        length = count;
    }
    errno = saved;
    return length;
}

#include "dynamic-unix.c"

static int ng_stat_target(int dirfd, const char *path, int flags, struct stat *st) {
    if (!path || !*path) return (flags & AT_EMPTY_PATH) ? ng_fd_stat(dirfd, st) : 0;
#ifdef NG_SCOPED_ABI
    int device = ng_device_stat(path, flags, st);
    if (device != -2) return device < 0 ? -1 : 1;
#endif
    if (ng_path(path)) return ng_guest_stat(path, st) ? -1 : 1;
    char guest[32];
    if ((flags & AT_SYMLINK_NOFOLLOW ? ng_reference : ng_follow)(dirfd, path, guest))
        return ng_guest_stat(guest, st) ? -1 : 1;
    if (!(flags & AT_SYMLINK_NOFOLLOW) && !strncmp(path, "/proc/self/fd/", 14)) {
        char *end;
        long fd = strtol(path + 14, &end, 10);
        if (end != path + 14 && !*end && fd >= 0 && fd <= INT_MAX) return ng_fd_stat(fd, st);
    }
    // ng_directory also fills stat for real non-directory entries.
    st->st_mode=0;
    int fd=ng_directory(dirfd,path,flags,st);
    if(fd>=0) return ng_finish(fd,1);
    if(fd==-2 && S_ISSOCK(st->st_mode) && !ng_status_origin &&
       !(flags&~(AT_SYMLINK_NOFOLLOW|AT_NO_AUTOMOUNT|AT_EMPTY_PATH|AT_STATX_SYNC_TYPE))){
        ng_socket_identity(st);
        return 1;
    }
    if(fd==-2 && errno==ENOENT && !(flags&~(AT_SYMLINK_NOFOLLOW|AT_NO_AUTOMOUNT|AT_EMPTY_PATH|AT_STATX_SYNC_TYPE)))
        return ng_dynamic_socket(dirfd,path,NG_SOCK_STAT,st);
    return fd == -2 ? 0 : -1;
}

// Check search permission on physical ancestors up to the space root. Stop
// before Android's private app directories, which do not belong to the guest.
static int ng_search(int dir, const char *path, int mutate) {
    if (!geteuid() || !path || !*path || ng_path(path)) return 0;
    char buf[PATH_MAX], parent[PATH_MAX];
    const char *host = ng_host(dir, path, buf);
    if (!host) return 0;
    if (strlen(host) >= sizeof(parent)) { errno = ENAMETOOLONG; return -1; }
    strcpy(parent, host);
    char *slash = strrchr(parent, '/');
    if (slash == parent) return 0;
    if (slash) *slash = 0;
    else strcpy(parent, ".");
#ifdef NG_SCOPED_ABI
    const struct ng_dir_info *verified = NULL;
    if (!mutate) {
        int decision = ng_view_search(parent, &verified);
        if (decision != -2) return decision;
    }
#endif
    int flags = O_RDONLY | O_DIRECTORY | O_CLOEXEC;
    int fd = ng_store_open(dir, parent, flags);
    if (fd < 0) return -1;
    struct stat root;
#ifdef NG_SCOPED_ABI
    if (ng_space_boundary.valid) {
        root.st_dev = ng_space_boundary.dev;
        root.st_ino = ng_space_boundary.ino;
    } else
#endif
    if (ng_host_call(SYS_newfstatat, AT_FDCWD, g_ddnatv_root, &root, 0, 0))
        return ng_finish(fd, -1);
    for (;;) {
        struct stat st;
        if (ng_host_call(SYS_fstat, fd, &st, 0, 0, 0)) return ng_finish(fd, -1);
        if (st.st_ino == root.st_ino && st.st_dev == root.st_dev) {
            if (mutate) { errno = EACCES; return ng_finish(fd, -1); }
            return ng_finish(fd, 0);
        }
#ifdef NG_SCOPED_ABI
        // 2026-12：GTK 启动时一千多次图标查询反复打开相同祖先目录。
        // 仅在本次只读查询沿物理父链回到同一目录时复用已核对的前缀。
        // 跨树软链接、改名、目录属性变化或写操作继续执行原有逐级检查。
        if (verified && ng_same_dir(verified, &st)) return ng_finish(fd, 0);
#endif
        if (ng_dir_meta(fd,&st)) return ng_finish(fd, -1);
        if (ng_dir_permit(fd,&st, X_OK | (mutate ? W_OK : 0))) return ng_finish(fd, -1);
        if (mutate && st.st_uid!=geteuid() && (st.st_mode & S_ISVTX)) {
            struct stat target;
            int result = ng_stat_target(dir, path, AT_SYMLINK_NOFOLLOW, &target);
            if (!result) {
                result = ng_host_call(SYS_newfstatat, dir, host, &target, AT_SYMLINK_NOFOLLOW, 0);
                target.st_uid = 0;
            }
            if (result < 0 && errno != ENOENT) return ng_finish(fd, -1);
            if (result >= 0 && target.st_uid != geteuid()) {
                errno = EPERM;
                return ng_finish(fd, -1);
            }
        }
        mutate = 0;
        int up = ng_store_open(fd, "..", flags);
        close(fd);
        if (up < 0) return -1;
        struct stat upper;
        if (ng_host_call(SYS_fstat, up, &upper, 0, 0, 0)) return ng_finish(up, -1);
        if (upper.st_ino == st.st_ino && upper.st_dev == st.st_dev) return ng_finish(up, 0);
        fd = up;
    }
}

// Only path-based calls use an internal pin. An FD supplied by the guest
// remains subject to the kernel's descriptor checks.
static int ng_acl_apply(int fd,const char *pin,struct stat st,int def,int op,void *value,size_t size,int flags) {
    const char *key=def?default_key:acl_key;
    if (def && !S_ISDIR(st.st_mode)) { errno=op==1?EACCES:ENODATA; return -1; }
    if (!op) {
        if (def || !size) return ng_attr_read(fd,pin,key,value,size);
        struct ng_acl stored;
        int n=ng_attr_read(fd,pin,key,&stored,sizeof(stored));
        if (n<0) return -1;
        if ((size_t)n>size) { errno=ERANGE; return -1; }
        if (!value) { errno=EFAULT; return -1; }
        mode_t ignored=0;
        if (ng_validate_acl(&stored,n,&ignored)) { errno=EIO; return -1; }
        int mask=0;
        for (int i=0;i<(n-4)/8;i++) mask |= stored.entries[i].tag==16;
        for (int i=0;i<(n-4)/8;i++) {
            struct ng_entry *e=&stored.entries[i];
            if (e->tag==1) e->bits=(st.st_mode>>6)&7;
            if (e->tag==16 || (e->tag==4 && !mask)) e->bits=(st.st_mode>>3)&7;
            if (e->tag==32) e->bits=st.st_mode&7;
        }
        memcpy(value,&stored,n);
        return n;
    }
    if (geteuid() && geteuid()!=st.st_uid) { errno=EPERM; return -1; }
    if (op==2) return pin ? ng_host_call(SYS_removexattr,pin,key,0,0,0) : fremovexattr(fd,key);
    mode_t mode=st.st_mode;
    struct ng_acl acl;
    if (size>sizeof(acl) || !value) { errno=EINVAL; return -1; }
    memcpy(&acl,value,size);
    if (ng_validate_acl(&acl,size,&mode)) { errno=EINVAL; return -1; }
    if (def) return ng_attr_write(fd,pin,key,&acl,size,flags);
    if (!pin && S_ISREG(st.st_mode) && fgetxattr(fd,owner_key,NULL,0)<0) {
        if (geteuid()) { errno=EPERM; return -1; }
        char proc[64],full[PATH_MAX],guest[32];
        snprintf(proc,sizeof(proc),"/proc/self/fd/%d",fd);
        long len=ng_host_call(SYS_readlinkat,AT_FDCWD,proc,full,sizeof(full)-1,0);
        if (len<0 || len<=g_ddnatv_root_len || !g_ddnatv_root_len ||
            strncmp(full,g_ddnatv_root,g_ddnatv_root_len) || full[g_ddnatv_root_len]!='/') {
            errno=ENOTSUP; return -1;
        }
        full[len]=0;
        NG_WRITE();
        if (ng_promote(AT_FDCWD,full+g_ddnatv_root_len,guest)!=1
                || fgetxattr(fd,owner_key,NULL,0)<0) { errno=ESTALE; return -1; }
    }
    if (ng_attr_write(fd,pin,key,&acl,size,flags)) return -1;
    return ng_attr_write(fd,pin,mode_key,&mode,sizeof(mode),0);
}

static int ng_acl_op(int fd,int def,int op,void *value,size_t size,int flags) {
    struct stat st;
    if (fstat(fd,&st)) return -1;
    return ng_acl_apply(fd,NULL,st,def,op,value,size,flags);
}

static int ng_acl_path(const char *path,int def,int op,void *value,size_t size,int flags) {
    if (ng_search(AT_FDCWD,path,0)) return -1;
    char guest[32];
    struct stat st;
    int fd=ng_directory(AT_FDCWD,path,0,&st);
    if (fd==-1) return -1;
    if (fd<0) {
        if (def) { errno=op==1?EACCES:ENODATA; return -1; }
        if (op==1 && !ng_reference(AT_FDCWD,path,guest)) {
            NG_WRITE();
            if (geteuid()) { errno=EPERM; return -1; }
            if (ng_promote(AT_FDCWD,path,guest)<=0) return -1;
        }
        if (!ng_follow(AT_FDCWD,path,guest)) { errno=ENODATA; return -1; }
        char pin[64];
        fd=ng_pin_object(guest,pin,&st);
        if (fd<0) return -1;
        return ng_finish(fd,ng_acl_apply(fd,pin,st,def,op,value,size,flags));
    }
    return ng_finish(fd,ng_acl_op(fd,def,op,value,size,flags));
}

static int ng_mkdir_inherit(int dir,const char *path,mode_t mode) {
    // mkdir[at] 允许目录名以一个或多个斜杠结尾（例如 Go 编译工作目录）。
    // 先去掉末尾分隔符，否则权限和默认 ACL 检查会把尚不存在的目标当作父目录。
    // 只处理创建目录，不改变 open 等操作对尾部斜杠的目录类型要求。
    char trimmed[PATH_MAX];
    if (!path) { errno=EFAULT; return -1; }
    size_t length=strnlen(path,sizeof(trimmed));
    if (length==sizeof(trimmed)) { errno=ENAMETOOLONG; return -1; }
    if (length && path[length-1]=='/') {
        while (length && path[length-1]=='/') --length;
        if (!length) { errno=EEXIST; return -1; } // "/" 和 "///" 都是空间根目录。
        memcpy(trimmed,path,length);
        trimmed[length]=0;
        path=trimmed;
    }
    if (ng_search(dir,path,0) || ng_parent_write(dir,path)) return -1;
    char buf[PATH_MAX];
    const char *host=ng_host(dir,path,buf);
    if (!host) return 1;
    struct ng_acl acl;
    int n=ng_parent_acl(dir,host,&acl);
    if(n<0) return -1;
    /* Guest root can traverse mode 000 directories. Keep the backing
     * directory accessible to the Android UID and store the guest mode
     * separately, as for non-root creators. */
    if(!n && !geteuid() && (mode & 0700)==0700) return 1;
    if(!n && ng_apply_umask(&mode)) return -1;
    if(ng_host_call(SYS_mkdirat,dir,host,0700,0,0)) return -1;
    int fd=ng_store_open(dir,host,O_DIRECTORY|O_NOFOLLOW|O_CLOEXEC);
    struct ng_owner ids={geteuid(),getegid()};
    if(fd>=0 && !fsetxattr(fd,owner_key,&ids,sizeof(ids),0)
            && !(n?ng_inherit(fd,&acl,n,mode,1):fsetxattr(fd,mode_key,&mode,sizeof(mode),0)))
        return ng_finish(fd,0);
    int error=errno;
    if(fd>=0) close(fd);
    ng_host_call(SYS_unlinkat,dir,host,AT_REMOVEDIR,0,0);
    errno=error;
    return -1;
}

#ifndef NG_SCOPED_ABI
/* glibc reads translation catalogs with hidden open calls. Give it a
 * process-local directory handle; never publish the Android root path. */
static pthread_once_t ng_catalog_once = PTHREAD_ONCE_INIT;
static char ng_catalog_dir[48];
static void ng_open_catalogs(void) {
    char resolved[PATH_MAX];
    const char *path = rewrite_path("/usr/share/locale", resolved, sizeof(resolved));
    if (!path || !strcmp(path, "/usr/share/locale")) return;
    int fd = ng_store_open(AT_FDCWD, path, O_PATH | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (fd >= 0) snprintf(ng_catalog_dir, sizeof(ng_catalog_dir), "/proc/self/fd/%d", fd);
}

char *bindtextdomain(const char *domain, const char *dir) {
#if defined(__aarch64__) && defined(__GLIBC__)
    /* 语言域可能在依赖库构造期间首次注册。路径解析与翻译表分配可能
     * 间接创建工作线程，先完成线程 ABI 准备。与普通构造器共用一次初始化。 */
    install_sigsys_handler();
#endif
    char *(*next)(const char *, const char *) = dlsym(RTLD_NEXT, "bindtextdomain");
    if (!next) { errno = ENOSYS; return NULL; }
    if (dir && (!strcmp(dir, "/usr/share/locale") || !strcmp(dir, "/usr/share/locale/"))) {
        pthread_once(&ng_catalog_once, ng_open_catalogs);
        if (*ng_catalog_dir) dir = ng_catalog_dir;
    }
    char *value = next(domain, dir);
    return value && *ng_catalog_dir && !strcmp(value, ng_catalog_dir)
        ? (char *)"/usr/share/locale" : value;
}
#endif

// 匿名 inode 没有可供 names 索引登记的客体路径。普通用户若先创建宿主
// O_TMPFILE 再 linkat，发布的瞬间就变成了 root 文件。不能按 FD 号缓存
// 身份，也不能先公开再补属主。只在本空间目录报告不支持匿名创建，让
// 调用方采用同目录的命名临时文件和原子 rename。绑定目录保留原后端语义。
// 受监督的图形子进程同样需要该检查。Qt 保存 0600 的配置与应用索引时，
// 漏过此入口会让写入看似成功，普通用户下次却读不回自己发布的文件。
static int ng_tmpfile_check(int dir, const char *path, int flags) {
    if (!geteuid() || (flags & O_PATH)) return 0;
    if ((flags & O_CREAT) || ((flags & O_ACCMODE) != O_RDWR && (flags & O_ACCMODE) != O_WRONLY)) {
        errno = EINVAL;
        return -1;
    }
    char buf[PATH_MAX];
    const char *host = ng_host(dir, path, buf);
    if (!host) return 0;
    int fd = ng_store_open(dir, host, O_DIRECTORY | O_CLOEXEC | (flags & O_NOFOLLOW));
    if (fd < 0) return -1;
    char proc[64], full[PATH_MAX];
    snprintf(proc, sizeof(proc), "/proc/self/fd/%d", fd);
    long n = ng_host_call(SYS_readlinkat, AT_FDCWD, proc, full, sizeof(full), 0);
    if (n < 0) return ng_finish(fd, -1);
    if (n == sizeof(full)) { errno = ENAMETOOLONG; return ng_finish(fd, -1); }
    full[n] = 0;
    if (!g_ddnatv_root_len || !is_path_prefix(full, g_ddnatv_root, g_ddnatv_root_len))
        return ng_finish(fd, 0);
    struct stat st;
    if (ng_host_call(SYS_fstat, fd, &st, 0, 0, 0) || ng_dir_meta(fd, &st) ||
            ng_dir_permit(fd, &st, W_OK | X_OK)) return ng_finish(fd, -1);
    errno = EOPNOTSUPP;
    return ng_finish(fd, -1);
}
static int ng_temp_entry(char *pattern, int suffix, int flags, int directory) {
    size_t len = strlen(pattern);
    if (suffix < 0 || (size_t)suffix + 6 > len) { errno = EINVAL; return -1; }
    char *slot = pattern + len - suffix - 6;
    if (memcmp(slot, "XXXXXX", 6)) { errno = EINVAL; return -1; }
    static const char alphabet[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    int saved = errno;
    for (int attempt = 0; attempt < 238328; attempt++) {
        unsigned char bytes[6];
        long n = call_orig_syscall(SYS_getrandom, (unsigned long)bytes, sizeof(bytes), 0, 0, 0, 0);
        if (n < 0) return -1;
        if (n != sizeof(bytes)) { errno = EIO; return -1; }
        for (int i = 0; i < 6; i++) slot[i] = alphabet[bytes[i] % 62];
        int result = directory ? mkdir(pattern, 0700) :
                open(pattern, (flags & ~O_ACCMODE) | O_RDWR | O_CREAT | O_EXCL, 0600);
        if (result >= 0) { errno = saved; return result; }
        if (errno != EEXIST) return -1;
    }
    errno = EEXIST;
    return -1;
}

// libc's internal fopen in setmntent does not pass through the guest path
// resolver. Use the same stream implementation as other guest file reads.
#include <mntent.h>
FILE *setmntent(const char *path, const char *mode) {
    FILE *stream = fopen(path, mode);
    if (stream) {
        int fd = fileno(stream);
        if (fcntl(fd, F_SETFD, FD_CLOEXEC) < 0) {
            int saved = errno;
            fclose(stream);
            errno = saved;
            return NULL;
        }
    }
    return stream;
}
