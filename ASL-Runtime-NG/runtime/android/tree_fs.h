#pragma once
#include <sys/vfs.h>
#include <linux/magic.h>
#include <sys/ioctl.h>

/* Restricted guest root. The kernel's fs_struct is never advertised as
 * changed. The tree gate covers direct syscalls and inherited directory
 * handles, including on the parent of a shared-FS helper. */
#define NG_PATH_EVENT 0x4e46
#define NG_FILTER_EVENT 0x4e47
#define NG_CAP_CHROOT (1U << CAP_SYS_CHROOT)
#define NG_CAP_ADMIN (1U << CAP_SYS_ADMIN)
#define NG_CAP_DOMAIN (NG_CAP_CHROOT | NG_CAP_ADMIN)

struct ng_fs {
    unsigned refs;
    int root, cwd;
    uint64_t user;
};

static int fs_locked(const struct ng_task *task) {
    return task->fs && task->fs->root >= 0;
}

#include "tree_broker_path.h"
static void broker_tree_dispatch(struct ng_tree *, pid_t, struct ng_tree_request, int, int, int);

static int fs_matches(pid_t tid, int fd, const struct stat *expected) {
    char name[80];
    struct stat s;
    if (fd < 0 || !S_ISDIR(expected->st_mode)) return 0;
    snprintf(name, sizeof(name), "/proc/%d/fd/%d", tid, fd);
    return !stat(name, &s) && s.st_dev == expected->st_dev && s.st_ino == expected->st_ino;
}

static int fs_is_self_list(const struct ng_task *t, int fd) {
    char name[64];
    struct stat s;
    if (fs_locked(t) && t->process->threads != 1) return 0;
    snprintf(name, sizeof(name), "/proc/%d/fd", t->tid);
    return !stat(name, &s) && fs_matches(t->tid, fd, &s);
}

/* A retained guest proc descriptor is authority to inspect one's own
 * descriptor table. Return the live kernel directory, including every
 * unexpected or stale entry. Never accept a pathname from the requester. */
static int fs_register(struct ng_tree *tree, pid_t sender, int listener) {
    struct ng_task *t = find_task(tree, sender);
    if (!t || !t->ns.user || !t->process ||
        t->process->threads != 1 || fs_locked(t) || listener < 0) return EPERM;
    struct ng_ns_object *owner = t->ns.user;
    if (!t->user && ((!tree->fs_display && !broker.active) || t->process->generation != 1)) return EPERM;
    if (owner->audit >= 0) return EBUSY;
    uint64_t invalid_id = 0;
    if (ioctl(listener, SECCOMP_IOCTL_NOTIF_ID_VALID, &invalid_id) != -1 || errno != ENOENT)
        return EINVAL;
    if (tree->fs_listener < 0) tree->fs_listener = epoll_create1(EPOLL_CLOEXEC);
    if (tree->fs_listener < 0) return errno;
    struct epoll_event ev = {.events = EPOLLIN, .data.fd = listener};
    if (epoll_ctl(tree->fs_listener, EPOLL_CTL_ADD, listener, &ev)) return errno;
    owner->audit = listener;
    TREE_LOG("audit registered tid=%d display=%d user=%llu", sender, tree->fs_display,
             (unsigned long long)t->user);
    return 0;
}

#include "tree_broker.h"

static void fs_serve_directory(struct ng_tree *tree) {
    struct epoll_event ev;
    if (epoll_wait(tree->fs_listener, &ev, 1, 0) != 1) return;
    int listener = ev.data.fd;
    if (!(ev.events & EPOLLIN)) {
        epoll_ctl(tree->fs_listener, EPOLL_CTL_DEL, listener, NULL);
        return;
    }
    struct seccomp_notif q = {0};
    if (ioctl(listener, SECCOMP_IOCTL_NOTIF_RECV, &q)) return;
    struct ng_task *t = find_task(tree, (pid_t)q.pid);
    if (listener == broker.listener && q.data.nr != SYS_prctl) {
        broker_serve(tree, t, &q, listener);
        return;
    }
    struct seccomp_notif_resp reply = {.id = q.id, .error = -EACCES};
    int dir = (int)q.data.args[2];
    int type = (int)q.data.args[1];
    struct ng_ns_object *authority = t ? t->ns.user : NULL;
    while (authority && authority->audit != listener) authority = authority->parent;
    if (authority && t->process && q.data.nr == SYS_prctl &&
        q.data.arch == AUDIT_ARCH_AARCH64 && q.data.args[0] == NG_SELF_DIRECTORY &&
        (type == NG_FD_LIST || type == NG_TASK_METADATA) &&
        fs_matches(t->tid, dir, &tree->proc_anchor)) {
        char name[64];
        snprintf(name, sizeof(name), "/proc/%d/%s", t->tid, type == NG_FD_LIST ? "fd" : "task");
        int fd = open(name, O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
        if (fd < 0) reply.error = -errno;
        else {
            struct seccomp_notif_addfd add = {.id = q.id, .srcfd = fd, .newfd_flags = O_CLOEXEC,
                                             .flags = SECCOMP_ADDFD_FLAG_SEND};
            int result = ioctl(listener, SECCOMP_IOCTL_NOTIF_ADDFD, &add);
            reply.error = -errno;
            close(fd);
            if (result >= 0) {
                TREE_LOG("proc audit tid=%u type=%d fd=%d", q.pid, type, result);
                return;
            }
        }
    }
    TREE_LOG("proc audit denied tid=%u type=%d errno=%d", q.pid, type, -reply.error);
    ioctl(listener, SECCOMP_IOCTL_NOTIF_SEND, &reply);
}

static void fs_drop(struct ng_tree *tree, struct ng_fs *fs) {
    if (!fs || --fs->refs) return;
    if (fs->cwd >= 0) close(fs->cwd);
    if (fs->root >= 0) close(fs->root);
    tree->fs_released++;
    free(fs);
}

static int fs_bind(struct ng_tree *tree, struct ng_task *child, struct ng_task *creator) {
    if (!tree->ns_enabled) return 0;
    if (creator) {
        if (creator->user != child->user) {
            child->effective = child->permitted = NG_CAP_DOMAIN;
        } else {
            child->effective = creator->effective;
            child->permitted = creator->permitted;
        }
        if (creator->transition.flags & CLONE_FS) {
            if (creator->user != child->user || !creator->fs) { errno = EPERM; return -1; }
            child->fs = creator->fs;
            child->fs->refs++;
            return 0;
        }
    }
    struct ng_fs *fs = malloc(sizeof(*fs));
    if (!fs) return -1;
    *fs = (struct ng_fs){.refs = 1, .root = -1, .cwd = -1, .user = child->user};
    tree->fs_created++;
    if (creator && fs_locked(creator)) {
        fs->root = fcntl(creator->fs->root, F_DUPFD_CLOEXEC, 3);
        if (creator->fs->cwd >= 0)
            fs->cwd = fcntl(creator->fs->cwd, F_DUPFD_CLOEXEC, 3);
        if (fs->root < 0 || (creator->fs->cwd >= 0 && fs->cwd < 0)) {
            fs_drop(tree, fs);
            return -1;
        }
    }
    child->fs = fs;
    return 0;
}

/* The input is an enum, never a caller-supplied host path or PID. Both
 * accepted roots are procfs directories with no createable descendants.
 * Even if the helper exits, holding this inode cannot reopen an outer root. */
static long fs_request(struct ng_tree *tree, struct ng_task *task, const struct ptrace_syscall_info *i) {
    struct ng_fs *fs = task->fs;
    if (!fs || !tree->ns_enabled) return -EPERM;
    const uint64_t op = i->seccomp.args[1];
    switch (op) {
    case NG_FS_DISPLAY: return tree->fs_display;
    case NG_FS_CHILD_AUDIT: return tree->child_audit;
    case NG_FS_STATIC_DIRENTS: return !task->user && !fs_locked(task);
    case NG_FS_COUNT_NAMES: case NG_FS_COUNT_MORE:
        if (!tree->fs_display || task->user || fs_locked(task)) return -EACCES;
        if (op == NG_FS_COUNT_MORE && !i->seccomp.args[2]) return -EINVAL;
        return ng_alias_step(&tree->count_cursor, task->tid, tree->aliases.base,
                             i->seccomp.args[2], i->seccomp.args[3], i->seccomp.args[4],
                             op == NG_FS_COUNT_MORE ? i->seccomp.args[2] : 0);
    case NG_FS_SINGLE_NAME:
        if (!tree->fs_display || task->user || fs_locked(task)) return -EACCES;
        return ng_alias_lookup(&tree->aliases, i->seccomp.args[2],
                               i->seccomp.args[3], i->seccomp.args[4]);
    case NG_FS_STACK_TOP:
    case NG_FS_STACK_LIMIT: {
        /* libc reads self/maps to find the initial thread's grow-down VMA.
         * Return its bounds only. No path, target pid or writable descriptor
         * is accepted from the caller. */
        if (fs_locked(task)) return -EACCES;
        char name[64], row[256];
        snprintf(name, sizeof(name), "/proc/%d/maps", task->tid);
        FILE *maps = fopen(name, "re");
        if (!maps) return -errno;
        unsigned long previous = 0;
        long result = -ENOENT;
        while (fgets(row, sizeof(row), maps)) {
            unsigned long lo, hi;
            int end = 0;
            if (sscanf(row, "%lx-%lx %*s %*s %*s %*s %n", &lo, &hi, &end) != 2 || !end)
                continue;
            if (!strcmp(row + end, "[stack]\n") && previous <= lo) {
                result = op == NG_FS_STACK_TOP ? (long)hi : (long)(hi - previous);
                break;
            }
            previous = hi;
        }
        fclose(maps);
        return result;
    }
    case NG_FS_AUDIT: {
        for (struct ng_ns_object *u = task->ns.user; u; u = u->parent)
            if (u->audit >= 0) return 1;
        return 0;
    }
    case NG_FS_IS_FD_LIST: return fs_is_self_list(task, (int)i->seccomp.args[2]);
    case NG_FS_GET_CAPS:
        return (long)(((uint64_t)task->permitted << 32) | task->effective);
    case NG_FS_DROP_CAPS: {
        uint64_t p = i->seccomp.args[2], e = i->seccomp.args[3];
        if ((p & ~(uint64_t)task->permitted) || (e & ~p)) return -EPERM;
        task->permitted = p;
        task->effective = e;
        TREE_LOG("guest caps tid=%d user=%llu permitted=%#x effective=%#x", task->tid,
                 (unsigned long long)task->user, task->permitted, task->effective);
        return 0;
    }
    case NG_FS_STATE:
        return fs->cwd >= 0 ? 2 : fs_locked(task);
    case NG_FS_CHDIR_ROOT: {
        if (!fs_locked(task)) return -EINVAL;
        int copy = fcntl(fs->root, F_DUPFD_CLOEXEC, 3);
        if (copy < 0) return -errno;
        if (fs->cwd >= 0) close(fs->cwd);
        fs->cwd = copy;
        return 0;
    }
    case NG_FS_SEAL_FDINFO: case NG_FS_SEAL_FD:
        break;
    default: return -EINVAL;
    }
    if (fs_locked(task) || !task->user || !(task->effective & NG_CAP_CHROOT) ||
        (task->mapped & NG_IDS_READY) != NG_IDS_READY) return -EPERM;
    for (struct ng_task *t = tree->tasks; t; t = t->next) {
        if (t->fs != fs) continue;
        if (t->user != task->user || !t->process || t->process->threads != 1 ||
            (t->transition.call && !(t->transition.flags & CLONE_FS))) return -EBUSY;
    }
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/%s", task->tid, op == NG_FS_SEAL_FD ? "fd" : "fdinfo");
    int fd = open(path, O_PATH | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return -errno;
    struct statfs st;
    if (fstatfs(fd, &st) || st.f_type != PROC_SUPER_MAGIC) {
        close(fd);
        return -EACCES;
    }
    fs->user = task->user;
    fs->root = fd;
    TREE_LOG("guest root sealed tid=%d user=%llu shared=%u proc=%s", task->tid,
             (unsigned long long)task->user, fs->refs, op == NG_FS_SEAL_FD ? "fd" : "fdinfo");
    return 0;
}

/* Installed before the first guest exec, only for supervised scoped trees.
 * Direction is irrevocable: all operations below are denied once the task's
 * shared root closes. No user pathname is inspected and then continued. */
static int fs_guard(void) {
#define PATH_CALL(name) \
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_##name, 0, 1), \
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRACE | NG_PATH_EVENT)
    struct sock_filter filters[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AUDIT_ARCH_AARCH64, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_KILL_PROCESS),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_seccomp, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRACE | NG_FILTER_EVENT),
        PATH_CALL(openat), PATH_CALL(openat2), PATH_CALL(newfstatat), PATH_CALL(statx),
        PATH_CALL(readlinkat), PATH_CALL(getdents64), PATH_CALL(chdir), PATH_CALL(fchdir),
        PATH_CALL(getcwd), PATH_CALL(faccessat), PATH_CALL(faccessat2), PATH_CALL(statfs),
        PATH_CALL(execve), PATH_CALL(execveat), PATH_CALL(truncate), PATH_CALL(utimensat),
        PATH_CALL(mkdirat), PATH_CALL(mknodat), PATH_CALL(renameat), PATH_CALL(renameat2),
        PATH_CALL(unlinkat), PATH_CALL(linkat), PATH_CALL(symlinkat), PATH_CALL(fchmodat),
        PATH_CALL(fchownat), PATH_CALL(setxattr), PATH_CALL(lsetxattr), PATH_CALL(getxattr),
        PATH_CALL(lgetxattr), PATH_CALL(listxattr), PATH_CALL(llistxattr),
        PATH_CALL(removexattr), PATH_CALL(lremovexattr), PATH_CALL(inotify_add_watch),
        PATH_CALL(name_to_handle_at), PATH_CALL(open_by_handle_at), PATH_CALL(open_tree),
        PATH_CALL(move_mount), PATH_CALL(mount), PATH_CALL(umount2), PATH_CALL(pivot_root),
        PATH_CALL(fsopen), PATH_CALL(fspick), PATH_CALL(fsmount), PATH_CALL(mount_setattr),
        PATH_CALL(fanotify_mark), PATH_CALL(swapon), PATH_CALL(swapoff), PATH_CALL(acct),
#ifdef SYS_fchmodat2
        PATH_CALL(fchmodat2),
#endif
#ifdef SYS_setxattrat
        PATH_CALL(setxattrat), PATH_CALL(getxattrat), PATH_CALL(listxattrat), PATH_CALL(removexattrat),
#endif
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW)
    };
#undef PATH_CALL
    struct sock_fprog program = {.len = sizeof(filters)/sizeof(*filters), .filter = filters};
    return prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &program, 0, 0);
}
