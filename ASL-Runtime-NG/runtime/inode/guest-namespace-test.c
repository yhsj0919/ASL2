#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/capability.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <stddef.h>
#include <linux/openat2.h>
#include <limits.h>
#include <netinet/in.h>
#include <pthread.h>
#include <stdint.h>
#include <poll.h>
#include <sched.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/statvfs.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <sys/xattr.h>
#include <unistd.h>

#if __has_include(<linux/nsfs.h>)
#include <linux/nsfs.h>
#endif
#ifndef NS_GET_USERNS
#define NS_GET_USERNS _IO(0xb7, 1)
#endif
#ifndef NS_GET_PARENT
#define NS_GET_PARENT _IO(0xb7, 2)
#endif
#ifndef NS_GET_NSTYPE
#define NS_GET_NSTYPE _IO(0xb7, 3)
#endif
#ifndef NS_GET_OWNER_UID
#define NS_GET_OWNER_UID _IO(0xb7, 4)
#endif

/* Ordinary dynamic Linux client. Run as an unprivileged user. */
enum { NEW_DOMAINS = CLONE_NEWUSER | CLONE_NEWPID | CLONE_NEWNET };
struct parent {
    pid_t pid;
    uid_t uid;
    gid_t gid;
};

static int failure(const char *stage, int error) {
    printf("guest_namespaces=failed stage=%s errno=%d (%s)\n", stage, error, strerror(error));
    return 1;
}

static int exited(pid_t child, int expected, const char *stage) {
    int status = 0;
    pid_t found;
    do { found = waitpid(child, &status, 0); } while (found < 0 && errno == EINTR);
    if (found < 0) return failure(stage, errno);
    if (found != child || !WIFEXITED(status) || WEXITSTATUS(status) != expected) {
        printf("wait_mismatch stage=%s child=%d found=%d expected=%d status=%#x\n",
               stage, child, found, expected, status);
        return failure(stage, EPROTO);
    }
    return 0;
}

static int read_text(const char *path, char *text, size_t capacity) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return failure(path, errno);
    size_t used = 0;
    while (used + 1 < capacity) {
        ssize_t size = read(fd, text + used, capacity - used - 1);
        if (size < 0 && errno == EINTR) continue;
        if (size < 0) {
            int error = errno;
            close(fd);
            return failure(path, error);
        }
        if (size == 0) break;
        used += (size_t)size;
    }
    close(fd);
    if (!used || used + 1 == capacity) return failure(path, used ? EOVERFLOW : ENODATA);
    text[used] = '\0';
    return 0;
}

static int check_status(pid_t pid, pid_t ppid) {
    char data[8192], *save = NULL;
    if (read_text("/proc/self/status", data, sizeof(data))) return 1;
    int own = -1, parent = -1;
    for (char *line = strtok_r(data, "\n", &save); line; line = strtok_r(NULL, "\n", &save)) {
        if (!strncmp(line, "Pid:", 4)) sscanf(line, "Pid: %d", &own);
        if (!strncmp(line, "PPid:", 5)) sscanf(line, "PPid: %d", &parent);
    }
    if (own != pid || parent != ppid) {
        printf("status_mismatch pid=%d ppid=%d expected=%d/%d\n", own, parent, pid, ppid);
        return failure("self_status", EPROTO);
    }
    return 0;
}

static int check_map(const char *path, unsigned id) {
    char data[512], extra;
    if (read_text(path, data, sizeof(data))) return 1;
    unsigned inside, outside, count;
    if (sscanf(data, " %u %u %u %c", &inside, &outside, &count, &extra) != 3 ||
        inside != id || outside != id || count != 1) {
        printf("mapping_mismatch path=%s expected=%u/%u/1 got=%.128s\n", path, id, id, data);
        return failure(path, EPROTO);
    }
    return 0;
}

static int empty_map(const char *path) {
    char byte;
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return failure(path, errno);
    ssize_t n;
    do { n = read(fd, &byte, 1); } while (n < 0 && errno == EINTR);
    int error = errno;
    close(fd);
    return n == 0 ? 0 : failure(path, n < 0 ? error : EPROTO);
}

/* One complete record per write. Check the result before closing the FD. */
static int write_mapping(const char *path, const char *line, int rejected, const char *stage) {
    size_t length = strlen(line);
    int fd = open(path, O_WRONLY | O_CLOEXEC);
    ssize_t n = -1;
    if (fd >= 0) {
        do { n = write(fd, line, length); } while (n < 0 && errno == EINTR);
    }
    int error = errno;
    if (fd >= 0) close(fd);
    if (!rejected && n == (ssize_t)length) return 0;
    if (rejected && n < 0 && (error == rejected || (rejected == EINVAL && error == EPERM))) return 0;
    return failure(stage, n < 0 ? error : EPROTO);
}

static int verify_ids(const struct parent *outer) {
    uid_t u, e, s;
    gid_t g, eg, sg;
    if (getresuid(&u, &e, &s) || getresgid(&g, &eg, &sg) || u != outer->uid || e != u || s != u ||
        g != outer->gid || eg != g || sg != g || getgroups(0, NULL) != 0 ||
        getuid() != u || getgid() != g || geteuid() != e || getegid() != eg)
        return failure("mapped_ids", EPROTO);
    return check_map("/proc/self/uid_map", u) || check_map("/proc/self/gid_map", g);
}

static int map_current_user(const struct parent *outer) {
    const char *uid_path = "/proc/self/uid_map", *gid_path = "/proc/self/gid_map";
    if (getuid() != 65534 || geteuid() != 65534 || getgid() != 65534 || getegid() != 65534)
        return failure("unmapped_ids", EPROTO);
    if (empty_map(uid_path) || empty_map(gid_path)) return 1;
    if (access("/proc/self/setgroups", F_OK) || faccessat(AT_FDCWD, uid_path, W_OK, 0))
        return failure("map_access", errno);
    char uid[64], gid[64], invalid[64];
    snprintf(uid, sizeof(uid), "%u %u 1\n", outer->uid, outer->uid);
    snprintf(gid, sizeof(gid), "%u %u 1\n", outer->gid, outer->gid);
    snprintf(invalid, sizeof(invalid), "0 %u 1\n", outer->uid);
    if (write_mapping(uid_path, invalid, EINVAL, "reject_root_map") || empty_map(uid_path) ||
        write_mapping(uid_path, uid, 0, "write_uid_map") ||
        write_mapping("/proc/self/setgroups", "deny\n", 0, "deny_groups") ||
        write_mapping(gid_path, gid, 0, "write_gid_map") ||
        write_mapping(uid_path, uid, EPERM, "reject_uid_remap") ||
        write_mapping(gid_path, gid, EPERM, "reject_gid_remap")) return 1;
    return verify_ids(outer);
}

/* Require a real accepted connection locally, without needing public network access. */
static int parent_access(const char *stage) {
    char data[8192];
    if (read_text("/etc/os-release", data, sizeof(data))) return 1;
    int server = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (server < 0) return failure(stage, errno);
    struct sockaddr_in addr = {.sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
    socklen_t length = sizeof(addr);
    int client = -1, accepted = -1;
    if (bind(server, (struct sockaddr *)&addr, length) || listen(server, 1) ||
        getsockname(server, (struct sockaddr *)&addr, &length) ||
        (client = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0)) < 0 ||
        connect(client, (struct sockaddr *)&addr, length) ||
        (accepted = accept4(server, NULL, NULL, SOCK_CLOEXEC)) < 0) {
        int error = errno;
        if (client >= 0) close(client);
        close(server);
        return failure(stage, error);
    }
    close(accepted);
    close(client);
    close(server);
    printf("%s=ok loopback=ok file=ok\n", stage);
    return 0;
}

static int denied_socket(int type, const char *stage) {
    int fd = socket(AF_INET, type | SOCK_CLOEXEC, 0);
    if (fd >= 0) { close(fd); return failure(stage, EPROTO); }
    if (errno != EPERM && errno != EACCES) return failure(stage, errno);
    return 0;
}

extern int __fxstatat64(int, int, const char *, struct stat64 *, int);
static int task_count(int expected) {
    int proc = open("/proc/", O_DIRECTORY | O_RDONLY | O_CLOEXEC);
    if (proc < 0) return failure("proc_directory", errno);
    struct stat task;
    if (fstatat(proc, "self/task/", &task, 0) || !S_ISDIR(task.st_mode) ||
        task.st_nlink != (nlink_t)(expected + 2)) return failure("live_thread_count", EPROTO);
    struct stat64 old;
    if (__fxstatat64(0, proc, "self/task/", &old, 0) || old.st_nlink != task.st_nlink ||
        old.st_ino != task.st_ino) return failure("legacy_thread_count", EPROTO);
    int status = openat(proc, "self/status", O_RDONLY | O_CLOEXEC);
    if (status < 0) return failure("relative_status", errno);
    char buf[4096], value[64];
    ssize_t n = read(status, buf, sizeof(buf) - 1);
    close(status);
    close(proc);
    if (n <= 0) return failure("read_relative_status", EPROTO);
    buf[n] = 0;
    snprintf(value, sizeof(value), "Threads:\t%d\n", expected);
    if (!strstr(buf, value)) return failure("status_threads", EPROTO);
    printf("live_threads=%d ", expected);
    return 0;
}

/* PID 1 in another PID domain, sharing the previous user mapping. Its
 * descendant holds the last pipe writer until the monitor terminates it. */
static int nested_init(void *arg) {
    int *ends = arg;
    close(ends[0]);
    alarm(3);
    if (getpid() != 1 || getppid() != 0 || check_status(1, 0)) return 1;
    pid_t worker = fork();
    if (worker < 0) return failure("nested_worker", errno);
    if (!worker) {
        alarm(3);
        if (getpid() != 2 || getppid() != 1 || check_status(2, 1) ||
            write(ends[1], "x", 1) != 1) _exit(1);
    } else {
        close(ends[1]);
        if (worker != 2) return failure("nested_ids", EPROTO);
    }
    for (;;) pause();
}

static int nested_cleanup(void) {
    static _Alignas(16) unsigned char stack[256 * 1024];
    int ends[2];
    if (pipe2(ends, O_CLOEXEC)) return failure("nested_pipe", errno);
    pid_t child = clone(nested_init, stack + sizeof(stack), CLONE_NEWPID | SIGCHLD, ends);
    close(ends[1]);
    if (child != 3) return failure("nested_parent_view", child < 0 ? errno : EPROTO);
    struct pollfd p = {.fd = ends[0], .events = POLLIN};
    char byte;
    if (poll(&p, 1, 1000) != 1 || read(p.fd, &byte, 1) != 1 || byte != 'x')
        return failure("nested_not_ready", EPROTO);
    if (kill(child, SIGKILL)) return failure("nested_kill", errno);
    int status;
    if (waitpid(child, &status, 0) != child || !WIFSIGNALED(status) || WTERMSIG(status) != SIGKILL)
        return failure("nested_wait", EPROTO);
    if (poll(&p, 1, 1000) != 1 || !(p.revents & POLLHUP) || read(p.fd, &byte, 1))
        return failure("nested_writer_survived", EPROTO);
    close(p.fd);
    if (getpid() != 1 || kill(1, 0) || check_status(1, 0)) return failure("nested_outer", EPROTO);
    puts("nested_pid=1 outer_pid=3 init=SIGKILL worker_pipe=EOF outer_alive=ok");
    return 0;
}

static int mapped_child(const struct parent *outer) {
    alarm(4);
    pid_t me = getpid(), parent = getppid();
    printf("child pid=%d ppid=%d uid=%u gid=%u outer=%d\n", me, parent, getuid(), getgid(), outer->pid);
    if (me != 1 || parent != 0) return failure("init_pid", EPROTO);
    if (check_status(1, 0) || verify_ids(outer)) return 1;
    if (task_count(1)) return 1;
    if (kill(me, 0)) return failure("inner_signal_self", errno);
    errno = 0;
    if (setuid(0) != -1 || (errno != EPERM && errno != EINVAL && errno != EACCES))
        return failure("setuid_root", errno ? errno : EPROTO);
    if (getuid() != outer->uid || geteuid() != outer->uid || getgid() != outer->gid)
        return failure("identity_after_denial", EPROTO);
    errno = 0;
    if (kill(outer->pid, 0) != -1 || (errno != EPERM && errno != ESRCH && errno != EACCES))
        return failure("outer_signal", errno ? errno : EPROTO);
    int signal_error = errno;
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/status", outer->pid);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd >= 0) { close(fd); return failure("outer_proc", EPROTO); }
    if (errno != EACCES && errno != ENOENT && errno != EPERM && errno != ESRCH)
        return failure("outer_proc", errno);
    int proc_error = errno;
    /* Address the native parent from the connected outer domain directly.
     * Removing just the libc PID mapping must not permit access. */
    if (syscall(SYS_kill, outer->pid, 0) != -1 || errno != EPERM)
        return failure("native_signal", errno);
    struct open_how how = {.flags = O_RDONLY | O_CLOEXEC};
    fd = syscall(SYS_openat2, AT_FDCWD, path, &how, sizeof(how));
    if (fd >= 0 || (errno != EACCES && errno != ENOENT && errno != EPERM))
        return failure("native_proc", errno);
    if (denied_socket(SOCK_STREAM, "child_tcp") || denied_socket(SOCK_DGRAM, "child_udp")) return 1;
    printf("maps=ok status=ok setuid0=denied signal_errno=%d proc_errno=%d native_signal_proc=denied tcp_udp=denied\n",
           signal_error, proc_error);
    pid_t child = fork();
    if (child < 0) return failure("inner_fork", errno);
    if (!child) {
        alarm(2);
        if (getpid() != 2 || getppid() != 1 || getuid() != outer->uid || getgid() != outer->gid)
            _exit(failure("inner_identity", EPROTO));
        if (check_status(2, 1)) _exit(1);
        _exit(37);
    }
    if (exited(child, 37, "inner_wait")) return 1;
    if (child != 2) return failure("inner_fork_result", EPROTO);
    puts("inner_pid=2 inner_wait=37");
    if (nested_cleanup()) return 1;
    return 23;
}

static int init_child(void *arg) {
    alarm(4);
    const struct parent *outer = arg;
    if (map_current_user(outer)) return 1;
    return mapped_child(outer);
}

static int user_only(void *arg) {
    alarm(4);
    const struct parent *outer = arg;
    pid_t me = getpid();
    for (int level = 0; level < 2; ++level) {
        if (level && unshare(CLONE_NEWUSER)) return failure("nested_user", errno);
        if (me == 1 || getpid() != me || getppid() != outer->pid)
            return failure("user_only_pid", EPROTO);
        if (map_current_user(outer)) return 1;
        if (syscall(SYS_kill, outer->pid, 0) != -1 || errno != EPERM)
            return failure("user_only_signal", EPROTO);
    }
    puts("user_only=ok nested_user=ok empty_maps=ok root_map=denied remap=EPERM native_signal=EPERM");
    return 0;
}

static int unshare_case(void) {
    alarm(6);
    struct parent outer = {getpid(), getuid(), getgid()};
    if (unshare(NEW_DOMAINS)) return failure("unshare", errno);
    if (getpid() != outer.pid) return failure("unshare_current_pid", EPROTO);
    if (map_current_user(&outer)) return 1;
    pid_t child = fork();
    if (child < 0) return failure("unshare_first_fork", errno);
    if (child == 0) _exit(mapped_child(&outer));
    if (exited(child, 23, "unshare_wait")) return 1;
    errno = 0;
    child = fork();
    if (!child) _exit(0);
    if (child > 0) {
        exited(child, 0, "unexpected_child");
        return failure("recreated_init", EPROTO);
    }
    if (errno != ENOMEM) return failure("closed_pid_domain", errno);
    printf("unshare_scope=ok current_pid=%d closed_domain=ENOMEM\n", outer.pid);
    return 0;
}

/* Exercise distinct creator TIDs under the same authenticated process. */
struct worker {
    struct parent outer;
    unsigned char *stack;
    int failed;
};
static pthread_barrier_t simultaneous;
static void *concurrent_clone(void *arg) {
    struct worker *w = arg;
    pthread_barrier_wait(&simultaneous);
    pid_t pid = clone(init_child, w->stack, NEW_DOMAINS | SIGCHLD, &w->outer);
    w->failed = pid < 0 ? failure("concurrent_clone", errno) : exited(pid, 23, "concurrent_wait");
    return NULL;
}

static int multi_case(struct parent outer) {
    static _Alignas(16) unsigned char stacks[2][1024 * 1024];
    struct worker workers[2];
    pthread_t threads[2];
    if (pthread_barrier_init(&simultaneous, NULL, 3)) return failure("barrier", EINVAL);
    for (int i = 0; i < 2; ++i) {
        workers[i] = (struct worker){outer, stacks[i] + sizeof(stacks[i]), 1};
        int rc = pthread_create(&threads[i], NULL, concurrent_clone, &workers[i]);
        if (rc) return failure("worker", rc);
    }
    if (task_count(3)) return 1;
    if (unshare(NEW_DOMAINS) != -1 || errno != EBUSY) return failure("thread_unshare", EPROTO);
    pthread_barrier_wait(&simultaneous);
    for (int i = 0; i < 2; ++i)
        if (pthread_join(threads[i], NULL) || workers[i].failed) return failure("worker_wait", EPROTO);
    pthread_barrier_destroy(&simultaneous);
    puts("thread_clones=2 separate_pid1=ok multi_unshare=EBUSY");
    return 0;
}

enum { QA_USER_NS, QA_PID_NS, QA_NET_NS, QA_NS_COUNT };
static const char *const ns_path[] = {"/proc/self/ns/user", "/proc/self/ns/pid", "/proc/self/ns/net"};
static const int ns_type[] = {CLONE_NEWUSER, CLONE_NEWPID, CLONE_NEWNET};
struct ns_id { dev_t device; ino_t inode; };
struct ns_set { int fd[QA_NS_COUNT]; struct ns_id id[QA_NS_COUNT]; };
struct ns_transfer { struct parent outer; struct ns_set original; int channel[2]; };

static int ns_match(const struct stat *st, struct ns_id id) {
    return st->st_dev == id.device && st->st_ino == id.inode;
}

static int ns_check(int fd, int index, struct ns_id id, const char *stage) {
    struct stat st;
    if (fstat(fd, &st)) return failure(stage, errno);
    int type = ioctl(fd, NS_GET_NSTYPE, 0UL);
    if (type < 0) return failure(stage, errno);
    if (type != ns_type[index] || !ns_match(&st, id)) return failure(stage, EPROTO);
    return 0;
}

static void ns_close(struct ns_set *set) {
    for (int i = 0; i < QA_NS_COUNT; ++i) if (set->fd[i] >= 0) close(set->fd[i]);
}

/* Open via the absolute path and compare with the two independent lookup APIs. */
static int ns_open(struct ns_set *set, const struct ns_set *outer) {
    int proc = open("/proc", O_DIRECTORY | O_RDONLY | O_CLOEXEC);
    if (proc < 0) return failure("ns_proc", errno);
    for (int i = 0; i < QA_NS_COUNT; ++i) {
        struct stat st, rel;
        if (access(ns_path[i], F_OK) || stat(ns_path[i], &st) ||
            fstatat(proc, ns_path[i] + strlen("/proc/"), &rel, 0))
            return failure(ns_path[i], errno);
        set->id[i] = (struct ns_id){st.st_dev, st.st_ino};
        if (!ns_match(&rel, set->id[i]) || (outer && ns_match(&st, outer->id[i])))
            return failure("ns_lookup_identity", EPROTO);
        for (int j = 0; j < i; ++j)
            if (ns_match(&st, set->id[j])) return failure("ns_shared_inode", EPROTO);
        int fd = open(ns_path[i], O_RDONLY | O_CLOEXEC);
        if (fd < 0) return failure(ns_path[i], errno);
        char label[96], expected[96];
        int length = snprintf(expected, sizeof(expected), "ng-%s:[%llu]",
                              strrchr(ns_path[i], '/') + 1, (unsigned long long)st.st_ino);
        if (readlink(ns_path[i], label, sizeof(label)) != length || memcmp(expected, label, length))
            return failure("ns_readlink", EPROTO);
        struct statx sx;
        if (statx(proc, ns_path[i] + strlen("/proc/"), 0, STATX_INO, &sx) ||
            sx.stx_ino != st.st_ino) return failure("ns_statx", errno);
        if (open(ns_path[i], O_WRONLY) != -1 || errno != EACCES ||
            access(ns_path[i], W_OK) != -1 || errno != EACCES)
            return failure("ns_write", EPROTO);
        int flags = fcntl(fd, F_GETFD);
        if (flags < 0 || !(flags & FD_CLOEXEC)) return failure("ns_cloexec", EPROTO);
        set->fd[i] = dup(fd);
        if (set->fd[i] < 0) return failure("ns_dup", errno);
        close(fd);
        if (ns_check(set->fd[i], i, set->id[i], "ns_duplicate_identity")) return 1;
    }
    close(proc);
    return 0;
}

static int ns_relation(int fd, unsigned long request, const struct ns_set *expected, int index) {
    const char *stage = request == NS_GET_USERNS ? "ns_owning_user" : "ns_parent";
    int related = ioctl(fd, request, 0UL);
    if (related < 0) return failure(stage, errno);
    if (fcntl(related, F_GETFD) != FD_CLOEXEC) return failure("ns_related_cloexec", EPROTO);
    int result = ns_check(related, index, expected->id[index], stage);
    close(related);
    return result;
}

/* The receiver does not call recvmsg until both generating processes are
 * gone. At that point the only references it can acquire are queued rights. */
static int ns_transfer_fds(int channel, struct ns_set *set, int sending) {
    union { struct cmsghdr align; char data[CMSG_SPACE(sizeof(set->fd))]; } control = {0};
    struct iovec payload = {set->id, sizeof(set->id)};
    struct msghdr msg = {.msg_iov = &payload, .msg_iovlen = 1,
                         .msg_control = control.data, .msg_controllen = sizeof(control.data)};
    struct cmsghdr *header = CMSG_FIRSTHDR(&msg);
    if (sending) {
        header->cmsg_level = SOL_SOCKET;
        header->cmsg_type = SCM_RIGHTS;
        header->cmsg_len = CMSG_LEN(sizeof(set->fd));
        memcpy(CMSG_DATA(header), set->fd, sizeof(set->fd));
    }
    ssize_t n;
    do {
        n = sending ? sendmsg(channel, &msg, MSG_NOSIGNAL) : recvmsg(channel, &msg, MSG_CMSG_CLOEXEC);
    } while (n < 0 && errno == EINTR);
    if (n != (ssize_t)sizeof(set->id)) return failure("ns_transfer", n < 0 ? errno : EPROTO);
    if (!sending) {
        header = CMSG_FIRSTHDR(&msg);
        if (!header || (msg.msg_flags & (MSG_CTRUNC | MSG_TRUNC)) || header->cmsg_level != SOL_SOCKET ||
            header->cmsg_type != SCM_RIGHTS || header->cmsg_len != CMSG_LEN(sizeof(set->fd)))
            return failure("ns_rights", EPROTO);
        memcpy(set->fd, CMSG_DATA(header), sizeof(set->fd));
    }
    return 0;
}

static int ns_child(void *arg) {
    struct ns_transfer *x = arg;
    alarm(4);
    close(x->channel[0]);
    struct ns_set current;
    if (map_current_user(&x->outer) || ns_open(&current, &x->original)) return 1;
    for (int i = 0; i < QA_NS_COUNT; ++i) {
        if (i != QA_NET_NS && (ioctl(current.fd[i], NS_GET_PARENT, 0UL) != -1 || errno != EPERM))
            return failure("ns_forbidden_parent", errno ? errno : EPROTO);
        if (setns(x->original.fd[i], ns_type[i]) != -1 || (errno != EPERM && errno != EACCES))
            return failure("ns_forbidden_join", errno ? errno : EPROTO);
    }
    ns_close(&x->original);
    if (getpid() != 1 || getppid() != 0 || getuid() != x->outer.uid ||
        syscall(SYS_kill, x->outer.pid, 0) != -1 || errno != EPERM)
        return failure("ns_boundary_after_join", EPROTO);
    if (denied_socket(SOCK_STREAM, "ns_network_after_join")) return 1;
    pid_t writer = fork();
    if (writer < 0) return failure("ns_writer", errno);
    if (!writer) {
        alarm(2);
        for (int i = 0; i < QA_NS_COUNT; ++i) {
            struct stat st;
            if (ns_check(current.fd[i], i, current.id[i], "ns_inherit")) _exit(1);
            if (stat(ns_path[i], &st) || !ns_match(&st, current.id[i]))
                _exit(failure("ns_fork_membership", EPROTO));
        }
        int result = ns_transfer_fds(x->channel[1], &current, 1);
        ns_close(&current);
        close(x->channel[1]);
        _exit(result);
    }
    ns_close(&current);
    close(x->channel[1]);
    return exited(writer, 0, "ns_writer_exit");
}

static int namespace_fds(struct parent outer) {
    static _Alignas(16) unsigned char stack[256 * 1024];
    struct ns_transfer x = {.outer = outer};
    if (ns_open(&x.original, NULL)) return 1;
    if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, x.channel)) return failure("ns_pair", errno);
    pid_t child = clone(ns_child, stack + sizeof(stack), NEW_DOMAINS | SIGCHLD, &x);
    if (child < 0) return failure("ns_clone", errno);
    close(x.channel[1]);
    if (exited(child, 0, "ns_child_exit")) return 1;
    struct ns_set received;
    if (ns_transfer_fds(x.channel[0], &received, 0)) return 1;
    close(x.channel[0]);
    for (int i = 0; i < QA_NS_COUNT; ++i) {
        if (ns_check(received.fd[i], i, received.id[i], "ns_after_exit")) return 1;
        if (i != QA_NET_NS && ns_relation(received.fd[i], NS_GET_PARENT, &x.original, i)) return 1;
        if (i != QA_USER_NS && ns_relation(received.fd[i], NS_GET_USERNS, &received, QA_USER_NS)) return 1;
    }
    uid_t creator = (uid_t)-1;
    if (ioctl(received.fd[QA_USER_NS], NS_GET_OWNER_UID, &creator)) return failure("ns_owner_uid", errno);
    if (creator != outer.uid) return failure("ns_wrong_owner", EPROTO);
    close(received.fd[QA_USER_NS]);
    received.fd[QA_USER_NS] = -1;
    if (ns_relation(received.fd[QA_PID_NS], NS_GET_USERNS, &received, QA_USER_NS) ||
        ns_relation(received.fd[QA_NET_NS], NS_GET_USERNS, &received, QA_USER_NS)) return 1;
    int unrelated[2];
    if (pipe(unrelated)) return failure("ns_pipe", errno);
    if (ioctl(unrelated[0], NS_GET_NSTYPE) != -1 || errno != ENOTTY)
        return failure("ns_reject_pipe", EPROTO);
    close(unrelated[0]);
    close(unrelated[1]);
    ns_close(&received);
    ns_close(&x.original);
    puts("namespace_fds=ok stat_dup_fork=ok queued_rights_after_exit=ok owner_parent=ok setns=denied statx_readlink=ok foreign_pipe=denied");
    return 0;
}

/* unshare(USER) must not transfer ownership of existing PID/NET objects.
 * unshare(PID) takes effect for the next process, not the caller. */
static int ns_changes(struct parent outer) {
    struct ns_set before, after;
    if (ns_open(&before, NULL) || unshare(CLONE_NEWUSER) || map_current_user(&outer) ||
        unshare(CLONE_NEWPID) || ns_open(&after, NULL)) return 1;
    if (before.id[QA_USER_NS].inode == after.id[QA_USER_NS].inode ||
        ns_check(before.fd[QA_USER_NS], QA_USER_NS, before.id[QA_USER_NS], "ns_old_user")) return 1;
    for (int i = QA_PID_NS; i <= QA_NET_NS; ++i) {
        if (ns_check(after.fd[i], i, before.id[i], "ns_same_domain") ||
            ioctl(after.fd[i], NS_GET_USERNS) != -1 || errno != EPERM)
            return failure("ns_reparented", EPROTO);
    }
    pid_t child = fork();
    if (child < 0) return failure("ns_future", errno);
    if (!child) {
        struct stat st;
        int current = open(ns_path[QA_PID_NS], O_RDONLY);
        if (getpid() != 1 || current < 0 || fstat(current, &st) || ns_match(&st, before.id[QA_PID_NS]) ||
            ns_relation(current, NS_GET_USERNS, &after, QA_USER_NS)) _exit(1);
        _exit(0);
    }
    if (exited(child, 0, "ns_future_wait")) return 1;
    ns_close(&after);
    ns_close(&before);
    puts("ns_old_fd=ok ns_future_pid=ok unchanged_owner=ok");
    return 0;
}

static int change_umask(void *arg) {
    (void)arg;
    umask(0057);
    return 19;
}

static int clean_pre_exec(void *arg) {
    struct parent *outer = arg;
    if (close_range(3, UINT_MAX, 0)) return failure("clean_pre_exec_close", errno);
    if (map_current_user(outer) || getpid() != 1 || getppid() != 0 ||
        denied_socket(SOCK_STREAM, "clean_pre_exec_network")) return 1;
    if (open("/proc/self/ns/user", O_RDONLY) >= 0 || errno != ENOTCONN)
        return failure("clean_pre_exec_control", errno);
    if (unshare(CLONE_NEWUSER) || map_current_user(outer) ||
        denied_socket(SOCK_DGRAM, "clean_nested_network"))
        return failure("clean_nested_user", errno);
    static _Alignas(16) unsigned char stack[128 * 1024];
    mode_t old = umask(0022);
    pid_t helper = clone(change_umask, stack + sizeof(stack),
                         CLONE_VM | CLONE_VFORK | CLONE_SETTLS | CLONE_FS | SIGCHLD,
                         NULL, NULL, __builtin_thread_pointer(), NULL);
    if (helper != 2 || exited(helper, 19, "fs_helper_exit") || umask(old) != 0057)
        return failure("fs_shared_umask", errno);
    puts("shared_fs_wait=ok");
    char id[32];
    snprintf(id, sizeof(id), "%u", outer->uid);
    execl("/usr/bin/bash", "bash", "--noprofile", "--norc", "-c",
          "test $$ = 1 && test \"$EUID\" = \"$1\" && echo clean_pre_exec=ok",
          "clean-pre-exec", id, NULL);
    return failure("clean_pre_exec_exec", errno);
}

/* The ordinary libc syscall() entry is part of the guest ABI. Verify its
 * boundaries independently with kernel calls from this same ARM64 task. */
static long kernel_call4(long nr, long a, long b, long c, long d) {
    register long x0 __asm__("x0") = a;
    register long x1 __asm__("x1") = b;
    register long x2 __asm__("x2") = c;
    register long x3 __asm__("x3") = d;
    register long x8 __asm__("x8") = nr;
    __asm__ volatile("svc 0" : "+r"(x0) : "r"(x1), "r"(x2), "r"(x3), "r"(x8) : "memory", "cc");
    if (x0 < 0) {
        errno = (int)-x0;
        return -1;
    }
    return x0;
}

struct root_test {
    struct parent outer;
    int etc_fd, proc_fd, vfork_mode;
};

static int must_deny(long rc, const char *stage) {
    if (rc != -1) return failure(stage, EPROTO);
    if (errno != EPERM && errno != EACCES && errno != ENOENT) return failure(stage, errno);
    return 0;
}

/* Use the same inherited directory and the same arguments on both sides
 * of the transition. A missing file before chroot cannot count as a denial. */
static int kernel_paths(int dir, int sealed) {
    struct stat st;
    char link[64], text[PATH_MAX];
    snprintf(link, sizeof(link), "/proc/self/fd/%d", dir);
    long fd = kernel_call4(SYS_openat, dir, (long)".", O_RDONLY | O_DIRECTORY | O_CLOEXEC, 0);
    if (sealed) {
        if (must_deny(fd, "root_raw_openat")) return 1;
    } else if (fd < 0) return failure("root_control_openat", errno);
    else close((int)fd);
    long rc = kernel_call4(SYS_newfstatat, dir, (long)".", (long)&st, 0);
    if (sealed) {
        if (must_deny(rc, "root_raw_stat")) return 1;
    } else if (rc || !S_ISDIR(st.st_mode)) return failure("root_control_stat", rc ? errno : EPROTO);
    rc = kernel_call4(SYS_readlinkat, AT_FDCWD, (long)link, (long)text, sizeof(text));
    if (sealed) {
        if (must_deny(rc, "root_raw_readlinkat")) return 1;
    } else if (rc <= 0) return failure("root_control_readlinkat", rc ? errno : EPROTO);
    rc = kernel_call4(SYS_getdents64, dir, (long)text, sizeof(text), 0);
    if (sealed) return must_deny(rc, "root_raw_getdents");
    if (rc <= 0 || lseek(dir, 0, SEEK_SET) != 0)
        return failure("root_control_getdents", rc == 0 ? EPROTO : errno);
    return 0;
}

/* A vfork callback must not use stdio, mutate shared application state
 * or return from the parent function. clone supplies a dedicated stack. */
static int enter_empty_root(void *unused) {
    (void)unused;
    if (chroot("/proc/self/fdinfo/")) return 41;
    if (chdir("/")) return 42;
    return 0;
}

static int check_empty_root(const struct root_test *t) {
    char cwd[PATH_MAX];
    struct stat st;
    if (!getcwd(cwd, sizeof(cwd)) || strcmp(cwd, "/")) return failure("root_cwd", EPROTO);
    /* A directory deliberately left open must be visible to a real FD audit,
     * even though path operations relative to it are denied. */
    int list = openat(t->proc_fd, "self/fd/", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (list < 0) return failure("root_audit_open", errno);
    DIR *stream = fdopendir(list);
    if (!stream) return failure("root_audit_dir", errno);
    char name[32];
    snprintf(name, sizeof(name), "%d", t->etc_fd);
    int found = 0;
    for (struct dirent *e; (e = readdir(stream)) != NULL; )
        if (!strcmp(e->d_name, name) && !fstatat(list, name, &st, 0) && S_ISDIR(st.st_mode)) found = 1;
    if (!found || must_deny(openat(list, name, O_RDONLY), "root_audit_reopen"))
        return failure("root_audit_missing", EPROTO);
    closedir(stream);
    int anchor = openat(t->proc_fd, ".", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (anchor < 0 || anchor == t->proc_fd || !(fcntl(anchor, F_GETFD) & FD_CLOEXEC) ||
        fstatat(anchor, "self/task/", &st, 0) || st.st_nlink != 3)
        return failure("root_task_count", errno);
    if (must_deny(openat(anchor, "../etc/os-release", O_RDONLY), "root_audit_dotdot")) return 1;
    close(anchor);
    puts("live_fd_audit=ok directory_reopen=denied");
    if (kernel_paths(t->etc_fd, 1) ||
        must_deny(open("/etc/os-release", O_RDONLY), "root_absolute") ||
        must_deny(open("../etc/os-release", O_RDONLY), "root_dotdot") ||
        must_deny(openat(t->etc_fd, "os-release", O_RDONLY), "root_old_file") ||
        must_deny(fchdir(t->etc_fd), "root_old_cwd") ||
        must_deny(stat("/proc", &st), "root_proc_stat") ||
        must_deny(open("/proc/self/status", O_RDONLY), "root_proc_status") ||
        must_deny(open("/proc/self/stat", O_RDONLY), "root_proc_self_stat") ||
        must_deny(openat(t->proc_fd, "self/status", O_RDONLY), "root_old_proc") ||
        must_deny(chroot(".."), "root_widen") ||
        must_deny(open("/etc/os-release", O_RDONLY), "root_after_widen")) return 1;
    return 0;
}

static int verify_caps(unsigned expected);
static int set_caps(unsigned mask);

static void *sealed_worker(void *arg) {
    const struct root_test *t = arg;
    char cwd[32];
    if (getpid() != 1 || getuid() != t->outer.uid || getgid() != t->outer.gid ||
        !getcwd(cwd, sizeof(cwd)) || strcmp(cwd, "/") || kernel_paths(t->etc_fd, 1))
        return arg;
    return NULL;
}

static int sealed_pid_init(void *arg) {
    const struct root_test *t = arg;
    alarm(4);
    if (getpid() != 1 || getppid() || verify_caps(1U << CAP_SYS_ADMIN) ||
        set_caps(0) || verify_caps(0) || kernel_paths(t->etc_fd, 1)) return 1;
    if (!unshare(CLONE_NEWUSER) || errno != EPERM) return failure("sealed_user", EPROTO);
    if (!set_caps(1U << CAP_SYS_ADMIN) || errno != EPERM) return failure("sealed_admin", EPROTO);
    char cwd[32];
    if (!getcwd(cwd, sizeof(cwd)) || strcmp(cwd, "/")) return failure("sealed_cwd", EPROTO);
    /* Workers may start after the application has blocked further
     * control requests. No identity or root change is permitted here. */
    struct sock_filter code[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_getsockopt, 1, 0),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_prctl, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW)
    };
    struct sock_fprog filter = {.len = sizeof(code) / sizeof(code[0]), .filter = code};
    if (syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, &filter))
        return failure("worker_filter", errno);
    pthread_t thread;
    void *answer;
    if (pthread_create(&thread, NULL, sealed_worker, arg) ||
        pthread_join(thread, &answer) || answer)
        return failure("sealed_worker", EPROTO);
    puts("sealed_worker=ok");
    return 0;
}

static int shared_root_child(void *arg) {
    struct root_test *t = arg;
    alarm(5);
    if (getpid() != 1 || map_current_user(&t->outer) || kernel_paths(t->etc_fd, 0)) return 1;
    int before = openat(t->etc_fd, "os-release", O_RDONLY);
    if (before < 0) return failure("root_old_file_control", errno);
    close(before);
    before = openat(t->proc_fd, "self/status", O_RDONLY);
    if (before < 0) return failure("root_old_proc_control", errno);
    close(before);
    static _Alignas(16) unsigned char stack[256 * 1024];
    int flags = CLONE_FS | SIGCHLD;
    if (t->vfork_mode) flags |= CLONE_VM | CLONE_VFORK | CLONE_SETTLS;
    pid_t helper = clone(enter_empty_root, stack + sizeof(stack), flags, NULL,
                         NULL, __builtin_thread_pointer(), NULL);
    if (helper < 0) return failure("root_clone_fs", errno);
    if (helper != 2 || exited(helper, 0, "root_helper")) return 1;
    /* The helper is now gone. The change must still constrain its parent. */
    if (check_empty_root(t)) return 1;
    if (t->vfork_mode) {
        const char *s = getenv("NG_TREE_FD");
        if (!s || atoi(s) < 3 || close(atoi(s))) return failure("seal_channel", EPROTO);
    }
    if (set_caps(1U << CAP_SYS_ADMIN)) return failure("sealed_set", errno);
    pid_t nested = clone(sealed_pid_init, stack + sizeof(stack), CLONE_NEWPID | SIGCHLD, t);
    if (nested < 0 || exited(nested, 0, "sealed_child")) return failure("sealed_pid", errno);
    if (verify_caps(1U << CAP_SYS_ADMIN) || set_caps(0) || verify_caps(0)) return 1;
    if (clone(sealed_pid_init, stack + sizeof(stack), CLONE_NEWPID | SIGCHLD, t) != -1 ||
        errno != EPERM) return failure("sealed_after_drop", EPROTO);
    puts("sealed_pid=ok inherited_root=ok child_drop=ok sealed_clone_after_drop=denied");
    return 0;
}

static int verify_caps(unsigned expected) {
    struct __user_cap_header_struct h = {.version = _LINUX_CAPABILITY_VERSION_3, .pid = 0};
    struct __user_cap_data_struct caps[2] = {0};
    if (syscall(SYS_capget, &h, caps)) return failure("caps_guest_query", errno);
    if (caps[0].effective != expected || caps[0].permitted != expected || caps[0].inheritable ||
        caps[1].effective || caps[1].permitted || caps[1].inheritable)
        return failure("caps_guest_mask", EPROTO);
    if (kernel_call4(SYS_capget, (long)&h, (long)caps, 0, 0)) return failure("caps_host_query", errno);
    for (int i = 0; i < 2; ++i)
        if (caps[i].effective || caps[i].permitted || caps[i].inheritable)
            return failure("caps_host_mask", EPROTO);
    return 0;
}

static int set_caps(unsigned mask) {
    struct __user_cap_header_struct h = {.version = _LINUX_CAPABILITY_VERSION_3, .pid = 0};
    struct __user_cap_data_struct caps[2] = {{.effective = mask, .permitted = mask}};
    return (int)syscall(SYS_capset, &h, caps);
}

static int drop_caps_child(void *arg) {
    unsigned admin = 1U << CAP_SYS_ADMIN, initial = admin | (1U << CAP_SYS_CHROOT);
    alarm(5);
    if (map_current_user(arg) || verify_caps(initial)) return 1;
    if (set_caps(admin)) return failure("caps_drop_chroot", errno);
    if (verify_caps(admin)) return 1;
    if (!chroot("/proc/self/fdinfo/") || errno != EPERM) return failure("caps_chroot", EPROTO);
    if (set_caps(0)) return failure("caps_drop_admin", errno);
    if (verify_caps(0)) return 1;
    if (!unshare(CLONE_NEWPID) || errno != EPERM) return failure("caps_newpid", EPROTO);
    if (!set_caps(initial) || errno != EPERM) return failure("caps_restore", EPROTO);
    return verify_caps(0);
}

static int check_filter_errors(void) {
    int fd = syscall(SYS_memfd_create, "ng-mode", 0);
    struct stat before;
    if (fd < 0 || fstat(fd, &before)) return failure("mode_fd", errno);
    if (fchmod(-1, 0600) != -1 || errno != EBADF) return failure("mode_control", errno);
    // 同一个普通用户 FD 在安装过滤器前可设普通模式。过滤器拒绝后，
    // 即使只想重复设置原值，也必须返回拒绝且不得变更客体元数据。
    char file[] = "/tmp/ng-mode-XXXXXX";
    int owned = mkstemp(file);
    struct stat initial;
    if (owned < 0 || unlink(file) || fchmod(owned, 0644) || fstat(owned, &initial) ||
        initial.st_uid != geteuid() || (initial.st_mode & 07777) != 0644)
        return failure("owned_mode_control", errno);
    struct sock_filter code[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_fchmod, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW)
    };
    struct sock_fprog filter = {.len = sizeof(code) / sizeof(code[0]), .filter = code};
    if (syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, &filter)) return failure("mode_filter", errno);
    struct stat st;
    if (fchmod(fd, (before.st_mode & 0777) ^ 0100) != -1 || errno != EPERM ||
        fchmod(-1, 0600) != -1 || errno != EPERM ||
        fchmod(owned, 0644) != -1 || errno != EPERM ||
        fchmod(owned, 0700) != -1 || errno != EPERM ||
        fstat(owned, &st) || st.st_mode != initial.st_mode ||
        fstat(fd, &st) || st.st_mode != before.st_mode)
        return failure("mode_denial", EPROTO);
    close(owned);
    close(fd);
    puts("kernel_fchmod=EBADF/EPERM mode_unchanged=ok");
    return 0;
}

static int shared_root_cases(struct parent outer) {
    pid_t probe = fork();
    if (!probe) _exit(check_filter_errors());
    if (probe < 0 || exited(probe, 0, "mode_wait")) return 1;
    static _Alignas(16) unsigned char stack[1024 * 1024];
    struct root_test t = {.outer = outer};
    t.etc_fd = open("/etc", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    t.proc_fd = open("/proc", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (t.etc_fd < 0 || t.proc_fd < 0) return failure("root_control_dir", errno);
    for (t.vfork_mode = 0; t.vfork_mode <= 1; ++t.vfork_mode) {
        pid_t child = clone(shared_root_child, stack + sizeof(stack), NEW_DOMAINS | SIGCHLD, &t);
        if (child < 0) return failure("root_domain", errno);
        if (exited(child, 0, t.vfork_mode ? "root_vfork" : "root_shared")) return 1;
        char data[8192];
        if (read_text("/etc/os-release", data, sizeof(data)) || kernel_paths(t.etc_fd, 0)) return 1;
    }
    close(t.etc_fd);
    close(t.proc_fd);
    puts("shared_root=ok vfork_root=ok raw_paths=denied old_dirfds=denied outer_root=ok");
    pid_t child = clone(drop_caps_child, stack + sizeof(stack), NEW_DOMAINS | SIGCHLD, &outer);
    if (child < 0) return failure("caps_domain", errno);
    if (exited(child, 0, "caps_wait")) return 1;
    puts("guest_caps=ok host_caps=zero regain=denied");
    return 0;
}

static int verify_main_stack(void) {
    pthread_attr_t attr;
    void *base;
    size_t size;
    int rc = pthread_getattr_np(pthread_self(), &attr);
    if (rc) return failure("initial_attributes", rc);
    rc = pthread_attr_getstack(&attr, &base, &size);
    pthread_attr_destroy(&attr);
    if (rc || (uintptr_t)&attr - (uintptr_t)base >= size) return failure("initial_stack", EFAULT);
    return 0;
}

static int run_cases(void) {
    struct parent outer = {getpid(), getuid(), getgid()};
    if (!outer.uid || !outer.gid) return failure("non_root_required", EINVAL);
    if (parent_access("parent_before")) return 1;
    if (shared_root_cases(outer)) return 1;
    if (namespace_fds(outer)) return 1;
    pid_t changed = fork();
    if (changed < 0) return failure("ns_changes_fork", errno);
    if (!changed) _exit(ns_changes(outer));
    if (exited(changed, 0, "ns_changes_wait")) return 1;
    static _Alignas(16) unsigned char stack[1024 * 1024];
    if (access("/proc/self/setgroups", R_OK)) return failure("outer_setgroups", errno);
    pid_t child = clone(clean_pre_exec, stack + sizeof(stack), NEW_DOMAINS | SIGCHLD, &outer);
    if (child < 0 || exited(child, 0, "clean_pre_exec_wait")) return 1;
    child = clone(init_child, stack + sizeof(stack), NEW_DOMAINS | SIGCHLD, &outer);
    int first = child < 0 ? failure("clone", errno) : exited(child, 23, "clone_wait");
    if (!first) printf("clone_scope=ok child_in_parent=%d\n", child);
    child = clone(user_only, stack + sizeof(stack), CLONE_NEWUSER | SIGCHLD, &outer);
    if (child < 0) return failure("user_only_clone", errno);
    if (exited(child, 0, "user_only_wait")) return 1;
    child = fork();
    if (!child) {
        if (verify_main_stack()) _exit(1);
        puts("fork_stack=ok");
        _exit(unshare_case());
    }
    int second = child < 0 ? failure("unshare_worker", errno) : exited(child, 0, "unshare_worker_wait");
    if (multi_case(outer)) return 1;
    child = fork();
    if (child < 0) return failure("clean_exec_fork", errno);
    if (!child) {
        char id[32];
        snprintf(id, sizeof(id), "%u", outer.uid);
        if (close_range(3, UINT_MAX, 0)) _exit(failure("close_range", errno));
        execl("/usr/bin/bash", "bash", "--noprofile", "--norc", "-c",
              "test \"$EUID\" = \"$1\" && echo clean_exec_identity=ok", "clean-exec", id, NULL);
        _exit(failure("clean_exec", errno));
    }
    if (exited(child, 0, "clean_exec_wait")) return 1;
    if (getpid() != outer.pid || getuid() != outer.uid || getgid() != outer.gid)
        return failure("parent_identity", EPROTO);
    if (parent_access("parent_after") || first || second) return 1;
    puts("guest_namespaces=ok");
    return 0;
}

/* Use the legacy glibc symbols exported on ARM64 as well as the current
 * stat ABI. A metadata lookup must not drop another fd's POSIX lock. */
extern int __xstat64(int, const char *, struct stat64 *);
extern int __lxstat64(int, const char *, struct stat64 *);
extern int __fxstat64(int, int, struct stat64 *);

static int lock_query(const char *dir) {
    char path[PATH_MAX], alias[PATH_MAX], moved[PATH_MAX];
    if (snprintf(path, sizeof(path), "%s/lock", dir) >= (int)sizeof(path) ||
        snprintf(alias, sizeof(alias), "%s/lock2", dir) >= (int)sizeof(alias) ||
        snprintf(moved, sizeof(moved), "%s/lock3", dir) >= (int)sizeof(moved))
        return failure("file_path", ENAMETOOLONG);
    int fd = open(path, O_RDWR | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
    if (fd < 0) return failure("lock_create", errno);
    int error = EPROTO;
    struct stat st;
    struct stat64 a, b, c;
    struct flock lk = { .l_type = F_WRLCK, .l_whence = SEEK_SET, .l_len = 16 };
    if (fcntl(fd, F_SETLK, &lk) || fstat(fd, &st) || st.st_uid != getuid() ||
        __xstat64(0, path, &a) || __lxstat64(0, path, &b) || __fxstat64(0, fd, &c) ||
        !S_ISREG(a.st_mode) || b.st_mode != a.st_mode || c.st_mode != a.st_mode ||
        a.st_ino != st.st_ino || b.st_ino != st.st_ino || c.st_ino != st.st_ino ||
        a.st_uid != st.st_uid || b.st_uid != st.st_uid || c.st_uid != st.st_uid ||
        access(path, R_OK|W_OK) || faccessat(AT_FDCWD, path, R_OK, 0)) goto done;
    if (chmod(path, 0) || !access(path, R_OK) || errno != EACCES ||
        stat(path, &st) || (st.st_mode & 0777)) goto done;
    struct statfs fs, ffs;
    struct statvfs vs, fvs;
    if (statfs(path, &fs) || fstatfs(fd, &ffs) || fs.f_type != ffs.f_type ||
        fs.f_bsize != ffs.f_bsize || fs.f_blocks != ffs.f_blocks ||
        statvfs(path, &vs) || fstatvfs(fd, &fvs) || vs.f_frsize != fvs.f_frsize ||
        vs.f_blocks != fvs.f_blocks || chmod(path, 0600)) goto done;
    if (getxattr(path, "system.posix_acl_access", NULL, 0) != -1 || errno != ENODATA) goto done;
    if (linkat(AT_FDCWD, path, AT_FDCWD, alias, 0) ||
        stat(alias, &st) || st.st_nlink != 2 || st.st_ino != a.st_ino) goto done;
    if (rename(alias, moved) || utimensat(AT_FDCWD, moved, NULL, 0) ||
        unlink(moved) || fstat(fd, &st) || st.st_nlink != 1) goto done;
    pid_t child = fork();
    if (!child) _exit(fcntl(fd, F_GETLK, &lk) || lk.l_type != F_WRLCK || lk.l_pid != getppid());
    if (child > 0 && !exited(child, 0, "fcntl_lock_kept")) error = 0;
done:
    close(fd);
    if (unlink(path) || error) return failure("metadata_lock", error ? error : errno);
    return 0;
}

static int restrict_metadata(int syscall_number) {
    struct sock_filter rules[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, syscall_number, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EACCES),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
    };
    struct sock_fprog p = { .len = sizeof(rules)/sizeof(rules[0]), .filter = rules };
    return prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) ||
        syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0, &p);
}

static int check_resource(const char *root, const char *item, int allowed) {
    char path[PATH_MAX];
    if (snprintf(path, sizeof(path), "%s/fonts/%s/glyph", root, item) >= (int)sizeof(path))
        return failure("resource_path", ENAMETOOLONG);
    int fd = open(path, O_RDONLY|O_CLOEXEC);
    if (fd < 0) return !allowed && errno == EACCES ? 0 : failure(item, errno);
    unsigned char byte = 0;
    int ok = read(fd, &byte, 1) == 1 && byte == 42;
    close(fd);
    if (!allowed || !ok || access(path, R_OK)) return failure(item, EPROTO);
    return 0;
}

// 普通运行时按最后一个 ')' 定位 comm 的末尾。逐列检查 RSS、客体关系和
// 被隐藏的尾部字段，避免误把宿主 stat 整行或 statm 代作进程视图。
static int check_self_stat(pid_t *number, pid_t parent) {
    char data[1024], *tail = NULL;
    if (read_text("/proc/self/stat", data, sizeof(data))) return 1;
    char *end = strrchr(data, ')');
    long id = strtol(data, &tail, 10);
    if (id < 1 || id > INT_MAX || !end || strncmp(tail, " (", 2) || end < tail + 2 ||
        end[1] != ' ' || !end[2] || end[3] != ' ' || strchr(data, '/'))
        return failure("self_stat_header", EPROTO);
    long long values[53] = {0};
    tail = end + 4;
    for (int i = 4; i <= 52; i++) {
        char *next;
        values[i] = strtoll(tail, &next, 10);
        if (next == tail || *next != (i < 52 ? ' ' : '\n') || (i >= 25 && values[i]))
            return failure("self_stat_columns", EPROTO);
        tail = next + 1;
    }
    if (*tail || values[20] < 1 || values[23] < 1 || values[24] < 1 ||
        values[24] > values[23] / sysconf(_SC_PAGESIZE))
        return failure("self_stat_rss", EPROTO);
    if ((parent > 0 && (values[4] != parent || id == parent)) ||
        (getpgrp() == getpid() && values[5] != id))
        return failure("self_stat_identity", EPROTO);
    *number = (pid_t)id;
    return 0;
}

static int check_task_list(void) {
    char path[96], data[128];
    pid_t self = getpid();
    snprintf(path,sizeof(path),"/proc/%d/task",self);
    DIR *tasks = opendir(path);
    if (!tasks) return failure("task_list", errno);
    int seen = 0;
    struct dirent *d;
    while ((d = readdir(tasks)))
        if (d->d_type == DT_DIR && atoi(d->d_name) == self) seen++;
    rewinddir(tasks);
    if (!seen || !readdir64(tasks) || closedir(tasks)) return failure("task_self", EPROTO);
    snprintf(path,sizeof(path),"/proc/%d/task/%d/comm",self,self);
    if (read_text(path, data, sizeof(data)) || read_text("/proc/self/statm", data, sizeof(data))) return 1;
    unsigned long total, resident, shared;
    if (sscanf(data, "%lu %lu %lu", &total, &resident, &shared) != 3 ||
        !total || !resident || resident > total || shared > resident) return failure("statm", EPROTO);
    pid_t number;
    if (check_self_stat(&number, 0) ||
        must_deny(open("/proc/self/stat", O_WRONLY), "self_stat_write")) return 1;
    pid_t child = fork();
    if (!child) {
        snprintf(path,sizeof(path),"/proc/%d/task",self);
        if (opendir(path) || (errno != ENOENT && errno != EACCES)) _exit(1);
        snprintf(path,sizeof(path),"/proc/%d/statm",self);
        if (open(path,O_RDONLY) >= 0 || (errno != ENOENT && errno != EACCES)) _exit(2);
        snprintf(path,sizeof(path),"/proc/%d/stat",self);
        if (must_deny(open(path,O_RDONLY), "stat_parent_denied")) _exit(3);
        pid_t own;
        if (check_self_stat(&own, number)) _exit(4);
        _exit(0);
    }
    return child < 0 ? failure("task_fork", errno) : exited(child, 0, "task_parent_denied");
}

/* Replicate a browser exiting while its other threads are stopped for
 * access checks. Signal zero only probes the calling process. */
static void *probe_on_exit(void *unused) {
    (void)unused;
    pid_t self = (pid_t)syscall(SYS_getpid);
    if (self <= 0 || syscall(SYS_kill, self, 0)) _exit(23);
    pthread_barrier_wait(&simultaneous);
    for (int i = 0; i < 256; ++i)
        if (syscall(SYS_kill, self, 0)) _exit(24);
    return NULL;
}

static int check_concurrent_exit(void) {
    for (int i = 0; i < 12; ++i) {
        pid_t child = fork();
        if (child < 0) return failure("exit_fork", errno);
        if (!child) {
            alarm(3);
            pthread_t workers[3];
            if (pthread_barrier_init(&simultaneous, NULL, 4)) _exit(21);
            for (int j = 0; j < 3; ++j)
                if (pthread_create(&workers[j], NULL, probe_on_exit, NULL)) _exit(22);
            pthread_barrier_wait(&simultaneous);
            sched_yield();
            _exit(0);
        }
        if (exited(child, 0, "exit_group_wait")) return 1;
    }
    puts("exit_group=12/12 surviving_parent=ok");
    return 0;
}

static int metadata_trial(void) {
    const char *dir = getenv("XDG_DATA_HOME");
    if (!dir || strncmp(dir, "/tmp/ng-tree-", 13)) return failure("data_home", EINVAL);
    if (check_task_list() || check_resource(dir, "allow", 1) || check_resource(dir, "deny", 0)) return 1;
    char path[PATH_MAX];
    if (snprintf(path, sizeof(path), "%s/fonts/change", dir) >= (int)sizeof(path)) return 1;
    for (int stage=0; stage<3; ++stage) {
        if (stage == 1 && chmod(path, 0)) return failure("metadata_chmod", errno);
        pid_t child = fork();
        if (!child) {
            if (restrict_metadata(stage == 2 ? SYS_openat : SYS_fgetxattr))
                _exit(failure("metadata_filter", errno));
            if (check_resource(dir, "allow", stage != 2) || check_resource(dir, "deny", 0) ||
                    check_resource(dir, "change", stage == 0)) _exit(1);
            _exit(0);
        }
        if (child < 0 || exited(child,0,"metadata_worker")) return 1;
    }
    if (check_resource(dir, "change", 0) || lock_query(dir) || check_concurrent_exit()) return 1;
    puts("metadata=ok named_acl=allow/deny stale=denied kernel_open=denied stat64=ok lock=held tasks=self parent=denied statfs=ok statvfs=ok locked_mutations=chmod/acl/link/rename/utime/unlink");
    return 0;
}

int main(int argc, char **argv) {
    setvbuf(stdout, NULL, _IONBF, 0);
    if (argc == 2 && !strcmp(argv[1], "--mode-filter")) return check_filter_errors();
    if (argc == 2 && !strcmp(argv[1], "--metadata")) return metadata_trial();
    if (verify_main_stack()) return 1;
    puts("initial_stack=ok");
    /* Do not confuse an outer PID with either inner visible number. */
    for (int depth = 0; depth <= 2; ++depth) {
        alarm(13 - depth);
        if (getpid() > 2) return run_cases();
        if (depth == 2) break;
        pid_t child = fork();
        if (child < 0) return failure("outer_fork", errno);
        if (child > 0) return exited(child, 0, "outer_wait");
    }
    return failure("ambiguous_outer_pid", EPROTO);
}
