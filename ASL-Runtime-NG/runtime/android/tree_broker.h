#pragma once

#include "tree_broker_net.h"

/* Linux allows one user notification listener along a filter chain. Share
 * it with the sealed /proc directory audit instead of relaxing either gate.
 * Before the first exec the supervisor duplicates the listener over a pidfd
 * for its own stopped-at-bootstrap child. The child cannot name a peer. */
static int broker_install(int channel) {
#define MEDIATE(n) BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K, SYS_##n, 0, 1), \
                   BPF_STMT(BPF_RET|BPF_K, SECCOMP_RET_USER_NOTIF)
#define FORBID(n) BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K, SYS_##n, 0, 1), \
                  BPF_STMT(BPF_RET|BPF_K, SECCOMP_RET_ERRNO | EPERM)
    struct sock_filter code[] = {
        BPF_STMT(BPF_LD|BPF_W|BPF_ABS, offsetof(struct seccomp_data, arch)),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K, AUDIT_ARCH_AARCH64, 1, 0),
        BPF_STMT(BPF_RET|BPF_K, SECCOMP_RET_KILL_PROCESS),
        BPF_STMT(BPF_LD|BPF_W|BPF_ABS, offsetof(struct seccomp_data, nr)),
        /* 需要由内核保留本地 IPC 的发送者身份。单线程组的描述符表必须
         * 确实独占，禁止把 fd 表共享给不同进程。组内线程仍走正常 clone。 */
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K, SYS_clone, 0, 5),
        BPF_STMT(BPF_LD|BPF_W|BPF_ABS, offsetof(struct seccomp_data, args[0])),
        BPF_JUMP(BPF_JMP|BPF_JSET|BPF_K, CLONE_FILES, 0, 2),
        BPF_JUMP(BPF_JMP|BPF_JSET|BPF_K, CLONE_THREAD, 1, 0),
        BPF_STMT(BPF_RET|BPF_K, SECCOMP_RET_ERRNO | EPERM),
        BPF_STMT(BPF_LD|BPF_W|BPF_ABS, offsetof(struct seccomp_data, nr)),
        /* 6.1 上 ADDFD 用 fget，不能传递 FMODE_PATH。普通 openat 的标志
         * 是不可变标量，纯 O_PATH 由内核建立元数据句柄，仍经过 fs_guard
         * 的封根检查。不可换成 O_RDONLY，后者会获得数据读取权且可能释放
         * 同 inode 的记录锁。以该句柄为 dirfd 的数据访问仍需重新核验。
         * openat2 的标志在用户内存中，不得套用这条规则。 */
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K, SYS_openat, 0, 5),
        BPF_STMT(BPF_LD|BPF_W|BPF_ABS, offsetof(struct seccomp_data, args[2])),
        BPF_JUMP(BPF_JMP|BPF_JSET|BPF_K, O_PATH, 0, 2),
        BPF_JUMP(BPF_JMP|BPF_JSET|BPF_K, ~(unsigned)(O_PATH|O_CLOEXEC|O_DIRECTORY|O_NOFOLLOW|O_LARGEFILE), 1, 0),
        BPF_STMT(BPF_RET|BPF_K, SECCOMP_RET_ALLOW),
        BPF_STMT(BPF_RET|BPF_K, SECCOMP_RET_USER_NOTIF),
        MEDIATE(openat2), MEDIATE(mkdirat), MEDIATE(mknodat),
        MEDIATE(unlinkat), MEDIATE(renameat), MEDIATE(renameat2),
        MEDIATE(linkat), MEDIATE(symlinkat), MEDIATE(truncate),
        FORBID(open_by_handle_at), FORBID(open_tree), FORBID(move_mount),
        FORBID(fsopen), FORBID(fspick), FORBID(fsmount), FORBID(mount_setattr),
        FORBID(mount), FORBID(pivot_root), FORBID(umount2), FORBID(fanotify_init),
        MEDIATE(connect), MEDIATE(bind), MEDIATE(sendmsg), MEDIATE(sendmmsg),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K, SYS_sendto, 0, 5),
        BPF_STMT(BPF_LD|BPF_W|BPF_ABS, offsetof(struct seccomp_data, args[4])),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K, 0, 0, 2),
        BPF_STMT(BPF_LD|BPF_W|BPF_ABS, offsetof(struct seccomp_data, args[4])+4),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K, 0, 5, 0),
        BPF_STMT(BPF_RET|BPF_K, SECCOMP_RET_USER_NOTIF),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K, SYS_prctl, 0, 3),
        BPF_STMT(BPF_LD|BPF_W|BPF_ABS, offsetof(struct seccomp_data, args[0])),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K, NG_SELF_DIRECTORY, 0, 1),
        BPF_STMT(BPF_RET|BPF_K, SECCOMP_RET_USER_NOTIF),
        BPF_STMT(BPF_RET|BPF_K, SECCOMP_RET_ALLOW)
    };
#undef MEDIATE
#undef FORBID
    struct sock_fprog prog = {.len=sizeof(code)/sizeof(code[0]), .filter=code};
    int fd = syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, SECCOMP_FILTER_FLAG_NEW_LISTENER,
                     &prog);
    if (fd < 0) return -1;
    int error = 0;
    if (send(channel, &fd, sizeof(fd), MSG_NOSIGNAL) != sizeof(fd) ||
        recv(channel, &error, sizeof(error), 0) != sizeof(error)) error = EPROTO;
    close(fd);
    if (error) return broker_fail(error);
    /* Prove actual ADDFD+SEND works before entering the loader. A kernel
     * providing an older notification API is not a usable alternative. */
    fd = open("/dev/null", O_RDONLY|O_CLOEXEC);
    if (fd < 0) return -1;
    close(fd);
    return 0;
}

static int broker_accept(struct ng_tree *tree, int port, pid_t root) {
    int number;
    struct ng_task *t = find_task(tree, root);
    if (!t || !t->process || t->process->execs ||
        recv(port, &number, sizeof(number), MSG_DONTWAIT) != sizeof(number)) return broker_fail(EPROTO);
    int listener = syscall(SYS_pidfd_getfd, t->process->pidfd, number, 0);
    int error = listener < 0 ? errno : fs_register(tree, root, listener);
    if (!error) {
        broker.listener = listener;
        TREE_LOG("scope backend=seccomp-notify root=%d rules=%u", root, broker.count);
    } else {
        TREE_LOG("scope registration failed errno=%d", error);
        if (listener >= 0) close(listener);
    }
    return send(port, &error, sizeof(error), MSG_NOSIGNAL) == sizeof(error) ? 0 : -1;
}

/* Resolve each parent under a pinned writable directory. The leaf is one
 * component, and operations below cannot dereference it as a symlink. */
static long broker_mutate(struct ng_tree *tree, pid_t tid, const struct seccomp_notif *q) {
    int nr = q->data.nr;
    const __u64 *a = q->data.args;
    char name[PATH_MAX], other[PATH_MAX], leaf[NAME_MAX+1], dst[NAME_MAX+1];
    int sym = nr == SYS_symlinkat, trunc = nr == SYS_truncate;
    if (broker_string(tid, a[trunc ? 0 : sym ? 2 : 1], name)) return -errno;
    if (trunc) {
        int fd = broker_open(tid, AT_FDCWD, name, (struct open_how){.flags=O_WRONLY|O_NONBLOCK});
        if (fd < 0) return -errno;
        long result = ftruncate(fd, a[1]) ? -errno : 0;
        close(fd);
        return result;
    }
    int base = broker_parent(tree, tid, (int)a[sym ? 1 : 0], name, 0, leaf);
    if (base < 0) return -errno;
    int rc = -1, second = -1;
    switch (nr) {
    case SYS_mkdirat: rc = mkdirat(base, leaf, a[2]); break;
    case SYS_mknodat:
        if ((a[2] & S_IFMT) && !S_ISREG(a[2]) && !S_ISFIFO(a[2])) errno = EPERM;
        else rc = mknodat(base, leaf, a[2], 0);
        break;
    case SYS_unlinkat: rc = unlinkat(base, leaf, a[2]); break;
    case SYS_symlinkat:
        if (!broker_string(tid, a[0], other)) rc = symlinkat(other, base, leaf);
        break;
    case SYS_linkat: case SYS_renameat: case SYS_renameat2:
        if (broker_string(tid, a[3], other)) break;
        second = broker_parent(tree, tid, (int)a[2], other, 0, dst);
        if (second < 0) break;
        if (nr == SYS_linkat) {
            if (a[4]) errno = EACCES;
            else rc = linkat(base, leaf, second, dst, 0);
        } else rc = syscall(SYS_renameat2, base, leaf, second, dst, nr == SYS_renameat ? 0 : a[4]);
        break;
    default: errno = EACCES;
    }
    int error = rc ? errno : 0;
    close(base);
    if (second >= 0) close(second);
    return -error;
}

/* Shell process substitution reopens its own pipe as /dev/fd/N. Duplicate
 * only a live pipe with the same direction. Never expose a proc traversal
 * path, or convert a read-only handle into a writable one. */
static int broker_pipe(struct ng_task *task, const char *number, struct open_how how) {
    if (*number < '0' || *number > '9' || how.resolve ||
        (how.flags & ~(uint64_t)(O_ACCMODE|O_CLOEXEC|O_LARGEFILE|O_CREAT|O_TRUNC)))
        return broker_fail(EACCES);
    char *end;
    unsigned long slot = strtoul(number, &end, 10);
    if (*end || slot > INT_MAX) return broker_fail(EACCES);
    int fd = ng_net_duplicate(task, (int)slot);
    if (fd < 0) return -1;
    struct stat st;
    int flags = fcntl(fd, F_GETFL);
    if (fstat(fd, &st) || !S_ISFIFO(st.st_mode) || flags < 0 ||
        ((flags ^ how.flags) & O_ACCMODE)) {
        close(fd);
        return broker_fail(EACCES);
    }
    return fd;
}

static long broker_file(struct ng_task *task, const struct seccomp_notif *q, int listener) {
    pid_t tid = task->tid;
    const __u64 *a = q->data.args;
    struct open_how how = {};
    if (q->data.nr == SYS_openat2) {
        if (a[3] != sizeof(how)) return a[3] < sizeof(how) ? -EINVAL : -E2BIG;
        if (broker_read(tid, a[2], &how, sizeof(how))) return -errno;
    } else {
        how.flags = (unsigned)a[2];
        if ((how.flags & O_CREAT) || (how.flags & O_TMPFILE) == O_TMPFILE) how.mode = a[3] & 07777;
    }
    char name[PATH_MAX];
    if (broker_string(tid, a[1], name)) return -errno;
    if (ioctl(listener, SECCOMP_IOCTL_NOTIF_ID_VALID, &q->id)) return -ENOENT;
    int fd = !strncmp(name, "/dev/fd/", 8) ? broker_pipe(task, name+8, how) :
             !strncmp(name, "/proc/self/fd/", 14) ? broker_pipe(task, name+14, how) :
             broker_open(tid, (int)a[0], name, how);
    if (fd < 0) return -errno;
    struct seccomp_notif_addfd add = {.id=q->id, .srcfd=fd,
        .newfd_flags=how.flags & O_CLOEXEC, .flags=SECCOMP_ADDFD_FLAG_SEND};
    int rc = ioctl(listener, SECCOMP_IOCTL_NOTIF_ADDFD, &add);
    int error = errno;
    close(fd);
    if (rc < 0) return error == EBADF && (how.flags & O_PATH) ? -EOPNOTSUPP : -error;
    broker.opened++;
    return NG_BROKER_DEFERRED;
}

static void broker_serve(struct ng_tree *tree, struct ng_task *t, const struct seccomp_notif *q,
                         int listener) {
    long rc = -EACCES;
    if (t && t->process && q->data.arch == AUDIT_ARCH_AARCH64 &&
        !ioctl(listener, SECCOMP_IOCTL_NOTIF_ID_VALID, &q->id)) {
        switch (q->data.nr) {
        case SYS_connect: case SYS_bind:
            if (t->ns.net ? t->ns.net->restricted : t->net_restricted) { rc = -EPERM; break; }
            __attribute__((fallthrough));
        case SYS_sendmsg: case SYS_sendmmsg: case SYS_sendto:
            rc = broker_socket_call(tree, t, q, listener);
            break;
        case SYS_openat: case SYS_openat2:
            if (!fs_locked(t)) rc = broker_file(t, q, listener);
            break;
        default:
            if (!fs_locked(t)) rc = broker_mutate(tree, t->tid, q);
            if (!rc) broker.mutations++;
        }
    }
    if (rc == NG_BROKER_DEFERRED) return;
    if (rc == -EACCES || rc == -EPERM) {
        if (++broker.denied <= 8) TREE_LOG("scope denied nr=%d tid=%u errno=%ld", q->data.nr, q->pid, -rc);
    }
    struct seccomp_notif_resp response = {.id=q->id, .error=rc < 0 ? rc : 0, .val=rc < 0 ? 0 : rc};
    ioctl(listener, SECCOMP_IOCTL_NOTIF_SEND, &response);
}
