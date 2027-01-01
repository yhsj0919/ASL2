#pragma once

#include <limits.h>
#include <linux/openat2.h>

/* Some Android kernels have no Landlock LSM. Only an NG supervised tree can
 * use this backend. Pin the launcher's inputs before fork. A path from the
 * guest can select a rule, never create one. No caller-owned pathname is
 * continued in the kernel after an access decision. */
enum broker_access { BR_READ, BR_DEVICE, BR_DISPLAY, BR_ROOT };
struct broker_rule {
    char path[PATH_MAX], alias[PATH_MAX];
    size_t length;
    int fd, directory;
    enum broker_access access;
};
struct ng_broker {
    struct broker_rule rules[16];
    unsigned count, opened, mutations, denied;
    int active, listener;
    struct stat loader;
};
/* libngsession is a single-use process, never reused across spaces. */
static struct ng_broker broker = { .listener = -1 };

static int broker_fail(int error) { errno = error; return -1; }

static int broker_pin(const char *path, int type, enum broker_access access) {
    if (!path || *path != '/' || !path[1] || strlen(path) >= PATH_MAX ||
        broker.count >= sizeof(broker.rules) / sizeof(broker.rules[0]))
        return broker_fail(EINVAL);
    struct broker_rule *r = &broker.rules[broker.count];
    int fd = open(path, O_PATH | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return -1;
    struct stat s;
    if (fstat(fd, &s) || (s.st_mode & S_IFMT) != (unsigned)type) {
        close(fd);
        return broker_fail(EACCES);
    }
    r->length = strlen(path);
    while (r->length > 1 && path[r->length - 1] == '/') --r->length;
    memcpy(r->path, path, r->length);
    /* Android may spell the same private directory /data/data/<app> or
     * /data/user/0/<app>. Only add the alternate spelling after proving
     * that both names point to this exact pinned object. */
    const char *a = "/data/data/", *b = "/data/user/0/";
    if (!strncmp(path, b, strlen(b))) { const char *tmp = a; a = b; b = tmp; }
    if (!strncmp(path, a, strlen(a))) {
        struct stat other;
        if (snprintf(r->alias, sizeof(r->alias), "%s%s", b, r->path+strlen(a)) >= (int)sizeof(r->alias)
            || lstat(r->alias, &other) || other.st_ino != s.st_ino || other.st_dev != s.st_dev)
            r->alias[0] = 0;
    }
    r->directory = S_ISDIR(s.st_mode);
    r->fd = fd;
    r->access = access;
    broker.count++;
    return fd;
}

static int broker_prepare(const char *loader) {
    /* ENOSYS/EOPNOTSUPP identify an absent LSM. Never retry a policy
     * error, a denied operation or an incomplete ruleset on another backend. */
    if (syscall(SYS_landlock_create_ruleset, NULL, 0, LANDLOCK_CREATE_RULESET_VERSION) >= 0 ||
        (errno != ENOSYS && errno != EOPNOTSUPP)) return 0;
    int exe = broker_pin(loader, S_IFREG, BR_READ);
    if (exe < 0 || fstat(exe, &broker.loader) ||
        broker_pin(getenv("DDNATV_ROOT"), S_IFDIR, BR_ROOT) < 0 ||
        broker_pin(getenv("NG_SESSION_LD_PRELOAD"), S_IFREG, BR_READ) < 0 ||
        broker_pin("/dev/null", S_IFCHR, BR_DEVICE) < 0 ||
        broker_pin("/dev/zero", S_IFCHR, BR_DEVICE) < 0 ||
        broker_pin("/dev/urandom", S_IFCHR, BR_READ) < 0) return -1;
    if (getenv("NG_SESSION_DISPLAY")) {
        if (broker_pin(getenv("NG_SESSION_DISPLAY"), S_IFDIR, BR_DISPLAY) < 0 ||
            broker_pin(getenv("NG_SESSION_DRIVER"), S_IFDIR, BR_READ) < 0) return -1;
        const struct { const char *key; int type; enum broker_access access; } options[] = {
            {"NG_SESSION_ICD", S_IFREG, BR_READ}, {"NG_SESSION_CODEC", S_IFDIR, BR_READ},
            {"NG_SESSION_GBM", S_IFREG, BR_READ},
            {"NG_SESSION_PIXBUF", S_IFDIR, BR_READ}, {"NG_SESSION_RENDER_NODE", S_IFCHR, BR_DEVICE},
            {"NG_SESSION_DMA_HEAP", S_IFCHR, BR_READ}
        };
        for (size_t i = 0; i < sizeof(options)/sizeof(options[0]); ++i) {
            const char *path = getenv(options[i].key);
            if (path && ((options[i].type == S_IFCHR && strncmp(path, "/dev/", 5)) ||
                broker_pin(path, options[i].type, options[i].access) < 0)) return -1;
        }
    }
    struct open_how how = {.flags = O_CLOEXEC|O_PATH|O_DIRECTORY,
                            .resolve = RESOLVE_BENEATH|RESOLVE_NO_MAGICLINKS|RESOLVE_NO_XDEV};
    int test = syscall(SYS_openat2, broker.rules[1].fd, ".", &how, sizeof(how));
    if (test < 0) return -1;
    close(test);
    broker.active = 1;
    return 0;
}

static int broker_read(pid_t tid, uint64_t src, void *dst, size_t bytes) {
    struct iovec local = {dst, bytes}, remote = {(void *)src, bytes};
    ssize_t n = process_vm_readv(tid, &local, 1, &remote, 1, 0);
    return n == (ssize_t)bytes ? 0 : broker_fail(EFAULT);
}

static int broker_write(pid_t tid, uint64_t dst, const void *src, size_t bytes) {
    struct iovec local = {(void *)src, bytes}, remote = {(void *)dst, bytes};
    ssize_t n = process_vm_writev(tid, &local, 1, &remote, 1, 0);
    return n == (ssize_t)bytes ? 0 : broker_fail(EFAULT);
}

static int broker_string(pid_t tid, uint64_t src, char out[PATH_MAX]) {
    /* readv may stop at the next unmapped page. Never use a truncated string. */
    struct iovec local = {out, PATH_MAX}, remote = {(void *)src, PATH_MAX};
    ssize_t n = process_vm_readv(tid, &local, 1, &remote, 1, 0);
    if (n <= 0) return broker_fail(EFAULT);
    if (!memchr(out, 0, n)) return broker_fail(n == PATH_MAX ? ENAMETOOLONG : EFAULT);
    return 0;
}

static const struct broker_rule *broker_relative(pid_t tid, int dirfd, const char *name,
                                                 char out[PATH_MAX]) {
    if (!*name) { errno = ENOENT; return NULL; }
    char full[PATH_MAX];
    if (*name != '/') {
        /* A remote dirfd is only a hint. Restart resolution under our pinned
         * root, so an fd swap cannot extend the domain. */
        char p[64];
        if (dirfd == AT_FDCWD) snprintf(p, sizeof(p), "/proc/%d/cwd", tid);
        else snprintf(p, sizeof(p), "/proc/%d/fd/%d", tid, dirfd);
        ssize_t n = readlink(p, full, sizeof(full));
        if (n < 0) return NULL;
        if ((size_t)n + 2 + strlen(name) > sizeof(full)) { errno = ENAMETOOLONG; return NULL; }
        full[n] = '/';
        strcpy(full + n + 1, name);
        name = full;
    }
    const struct broker_rule *best = NULL;
    size_t matched = 0;
    for (unsigned i = 0; i < broker.count; ++i) {
        const struct broker_rule *r = &broker.rules[i];
        size_t n = r->length;
        if (strncmp(name, r->path, n)) {
            n = strlen(r->alias);
            if (!n || strncmp(name, r->alias, n)) continue;
        }
        if (name[n] && !(r->directory && name[n] == '/')) continue;
        if (n > matched) { best = r; matched = n; }
    }
    if (!best) { errno = EACCES; return NULL; }
    name += matched;
    while (*name == '/') ++name;
    strcpy(out, *name ? name : ".");
    return best;
}

static int broker_under(int fd, const char *name, struct open_how how) {
    how.resolve |= RESOLVE_BENEATH | RESOLVE_NO_MAGICLINKS | RESOLVE_NO_XDEV;
    how.flags |= O_CLOEXEC;
    int result = syscall(SYS_openat2, fd, name, &how, sizeof(how));
    if (result < 0 && errno == EXDEV) errno = EACCES;
    return result;
}

static int broker_parent(struct ng_tree *tree, pid_t tid, int dirfd, const char *name,
                         int make_sock, char leaf[NAME_MAX+1]) {
    (void)tree;
    char rel[PATH_MAX];
    const struct broker_rule *r = broker_relative(tid, dirfd, name, rel);
    if (!r) return -1;
    if (r->access != BR_ROOT && !(make_sock && r->access == BR_DISPLAY))
        return broker_fail(EACCES);
    char *slash = strrchr(rel, '/');
    const char *last = slash ? slash + 1 : rel;
    if (!*last || !strcmp(last, ".") || !strcmp(last, "..")) return broker_fail(EACCES);
    if (strlen(last) > NAME_MAX) return broker_fail(ENAMETOOLONG);
    strcpy(leaf, last);
    if (slash) *slash = 0;
    return broker_under(r->fd, slash ? rel : ".", (struct open_how){.flags=O_PATH|O_DIRECTORY});
}

static int broker_open(pid_t tid, int dirfd, const char *name, struct open_how how) {
    char rel[PATH_MAX];
    const struct broker_rule *r = broker_relative(tid, dirfd, name, rel);
    if (!r) return -1;
    // Shell redirection opens /dev/null with O_CREAT|O_TRUNC. Only for
    // pinned writable character devices are both flags side-effect free.
    if (r->access == BR_DEVICE && !r->directory) {
        if ((how.flags & (O_CREAT|O_EXCL)) == (O_CREAT|O_EXCL)) return broker_fail(EEXIST);
        how.flags &= ~(uint64_t)(O_CREAT|O_TRUNC);
        how.mode = 0;
    }
    if (r->access != BR_ROOT && ((how.flags & (O_CREAT|O_TRUNC)) ||
        (how.flags & O_TMPFILE) == O_TMPFILE ||
        ((how.flags & O_ACCMODE) && r->access != BR_DEVICE))) return broker_fail(EACCES);
    if (!r->directory) {
        if (how.flags & O_DIRECTORY) return broker_fail(ENOTDIR);
        /* /proc/self/fd here always names a host-pinned single file.
         * The guest can neither substitute the fd nor select a sibling. */
        char pinned[64];
        snprintf(pinned, sizeof(pinned), "/proc/self/fd/%d", r->fd);
        if (how.flags > UINT32_MAX || how.resolve) return broker_fail(EINVAL);
        return open(pinned, (int)(how.flags & ~O_NOFOLLOW) | O_CLOEXEC, 0);
    }
    /* A guest FIFO without a reader must not stall every other process. */
    int nonblock = !(how.flags & (O_PATH | O_NONBLOCK));
    if (nonblock) how.flags |= O_NONBLOCK;
    int fd = broker_under(r->fd, rel, how);
    if (fd >= 0 && nonblock) {
        int flags = fcntl(fd, F_GETFL);
        if (flags < 0 || fcntl(fd, F_SETFL, flags & ~O_NONBLOCK)) {
            int error = errno;
            close(fd);
            return broker_fail(error);
        }
    }
    return fd;
}
