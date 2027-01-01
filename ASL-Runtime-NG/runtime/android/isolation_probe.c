#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/capability.h>
#include <linux/filter.h>
#include <linux/openat2.h>
#include <linux/seccomp.h>
#include <net/if.h>
#include <netinet/in.h>
#include <pthread.h>
#include "tree_client.h"
#include <sched.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mount.h>
#if defined(__GLIBC__) && __has_include(<sys/pidfd.h>)
#include <sys/pidfd.h>
#define NG_PROBE_GLIBC_PIDFD 1
#endif
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/utsname.h>
#include <sys/uio.h>
#include <sys/wait.h>
#include <unistd.h>

static void error(const char *key, const char *step, int number) {
    printf("%s denied step=%s errno=%d (%s)\n", key, step, number, strerror(number));
}

static void failed(const char *key, const char *step, int number) {
    printf("%s failed step=%s errno=%d (%s)\n", key, step, number, strerror(number));
}

static void wait_probe(const char *key, pid_t child) {
    int status;
    pid_t waited;
    do { waited = waitpid(child, &status, 0); } while (waited < 0 && errno == EINTR);
    if (waited < 0) failed(key, "wait", errno);
    else if (WIFSIGNALED(status)) printf("%s interrupted signal=%d\n", key, WTERMSIG(status));
    else if (!WIFEXITED(status) || WEXITSTATUS(status) != 0)
        printf("%s failed child_status=%d\n", key, status);
}

static int ns_link(const char *kind, char *value, size_t capacity) {
    char path[64];
    snprintf(path, sizeof(path), "/proc/self/ns/%s", kind);
    ssize_t length = readlink(path, value, capacity - 1);
    if (length < 0) return -1;
    value[length] = 0;
    return 0;
}

/* clone and unshare are separate kernel operations. Exercise both creation
 * contracts in short-lived children, with no change to the calling task. */
struct clone_test {
    const char *key;
    int flags;
    char user[64], pid[64], net[64];
};

static int changed(const char *type, const char *before) {
    char after[64];
    return *before && ns_link(type, after, sizeof(after)) == 0 && strcmp(before, after) != 0;
}

static int changed_namespaces(const struct clone_test *test) {
    long own_pid = syscall(SYS_getpid);
    int user = changed("user", test->user);
    int pid = changed("pid", test->pid);
    int net = changed("net", test->net);
    int valid = (!(test->flags & CLONE_NEWUSER) || user) &&
                (!(test->flags & CLONE_NEWPID) || (pid && own_pid == 1)) &&
                (!(test->flags & CLONE_NEWNET) || net);
    printf("%s %s child_pid=%ld user_changed=%d pid_changed=%d net_changed=%d\n",
           test->key, valid ? "observed" : "unverified", own_pid, user, pid, net);
    return valid;
}

static int cloned(void *opaque) {
    changed_namespaces(opaque);
    return 0;
}

static void test_clone(const char *key, int flags) {
    struct clone_test test = {.key = key, .flags = flags};
    ns_link("user", test.user, sizeof(test.user));
    ns_link("pid", test.pid, sizeof(test.pid));
    ns_link("net", test.net, sizeof(test.net));
    static _Alignas(16) unsigned char stack[65536];
    pid_t child = clone(cloned, stack + sizeof(stack), flags | SIGCHLD, &test);
    if (child >= 0) wait_probe(key, child);
    else if (errno == EINVAL || errno == EPERM || errno == EACCES || errno == ENOSYS)
        error(key, "clone", errno);
    else failed(key, "clone", errno);
}

static int socket_errno(int family) {
    int fd = socket(family, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return errno;
    close(fd);
    return 0;
}

static int wait_clean(pid_t child) {
    int status;
    pid_t waited;
    do { waited = waitpid(child, &status, 0); } while (waited < 0 && errno == EINTR);
    return waited == child && WIFEXITED(status) && !WEXITSTATUS(status);
}

/* Exercise the very next ordinary fork from the same calling thread. Test an
 * actual loopback connection, not just the ability to allocate a socket. */
static int ordinary_after_request(pid_t original, pid_t parent, int read_proc) {
    if (syscall(SYS_getpid) != original || syscall(SYS_getppid) != parent) return 21;
    int server = socket(AF_INET, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (server < 0) return 22;
    struct sockaddr_in addr = {.sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
    socklen_t length = sizeof(addr);
    if (bind(server, (struct sockaddr *)&addr, length) || listen(server, 1) ||
        getsockname(server, (struct sockaddr *)&addr, &length)) return 23;
    pid_t child = fork();
    if (child < 0) return 24;
    if (!child) {
        close(server);
        pid_t me = syscall(SYS_getpid);
        if (me <= 1 || me == original || syscall(SYS_getppid) != original ||
            kill(original, 0) || kill(me, 0)) _exit(25);
        if (read_proc) {
            char path[64], line[128];
            snprintf(path, sizeof(path), "/proc/%d/status", original);
            FILE *fp = fopen(path, "r");
            if (!fp) _exit(26);
            int observed = -1;
            while (fgets(line, sizeof(line), fp))
                if (sscanf(line, "Pid: %d", &observed) == 1) break;
            fclose(fp);
            if (observed != original) _exit(27);
        }
        int fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
        if (fd < 0 || connect(fd, (struct sockaddr *)&addr, length)) _exit(28);
        close(fd);
        _exit(0);
    }
    int ok = wait_clean(child);
    int fd = accept4(server, NULL, NULL, SOCK_CLOEXEC);
    if (fd >= 0) close(fd);
    close(server);
    return ok && fd >= 0 ? 0 : 29;
}

static int check_new_namespaces(void *opaque) {
    return changed_namespaces(opaque) ? 0 : 30;
}

static int managed_request(const char *key, int flags, int is_clone) {
    pid_t original = syscall(SYS_getpid), parent = syscall(SYS_getppid);
    struct clone_test test = {.key = key, .flags = flags};
    if (flags & CLONE_NEWUSER) ns_link("user", test.user, sizeof(test.user));
    if (flags & CLONE_NEWPID) ns_link("pid", test.pid, sizeof(test.pid));
    if (flags & CLONE_NEWNET) ns_link("net", test.net, sizeof(test.net));
    static _Alignas(16) unsigned char stack[65536];
    int result = is_clone
            ? clone(check_new_namespaces, stack + sizeof(stack), flags | SIGCHLD, &test)
            : (int)syscall(SYS_unshare, flags);
    int saved = result < 0 ? errno : 0;
    if (saved && saved != EINVAL && saved != EPERM && saved != EACCES && saved != ENOSYS) {
        failed(key, is_clone ? "clone" : "unshare", saved);
        return 31;
    }
    if (!saved && flags != CLONE_FILES) {
        if (is_clone) return wait_clean(result) ? 0 : 32;
        if (flags == CLONE_NEWPID) {
            pid_t child = fork();
            if (!child) _exit(check_new_namespaces(&test));
            return child > 0 && wait_clean(child) ? 0 : 33;
        }
        return check_new_namespaces(&test);
    }
    int check = ordinary_after_request(original, parent, 1);
    printf("%s %s errno=%d next_fork=%s check=%d\n", key, saved ? "denied" : "observed",
           saved, check ? "failed" : "ok", check);
    return check;
}

static int managed_requests(void) {
    static const struct { const char *key; int flags, is_clone; } cases[] = {
        {"unshare_files", CLONE_FILES, 0},
        {"unshare_user", CLONE_NEWUSER, 0},
        {"unshare_pid", CLONE_NEWPID, 0},
        {"unshare_net", CLONE_NEWNET, 0},
        {"clone_user", CLONE_NEWUSER, 1},
        {"clone_pid_net", CLONE_NEWPID | CLONE_NEWNET, 1},
        {"clone_user_pid_net", CLONE_NEWUSER | CLONE_NEWPID | CLONE_NEWNET, 1},
    };
    int failed_case = 0;
    for (size_t i = 0; i < sizeof(cases) / sizeof(*cases); ++i) {
        pid_t child = fork();
        if (!child) _exit(managed_request(cases[i].key, cases[i].flags, cases[i].is_clone));
        if (child < 0 || !wait_clean(child)) {
            printf("%s failed step=managed_request\n", cases[i].key);
            failed_case = 1;
        }
    }
    return failed_case;
}

static int session_sockets(int restricted) {
    int tcp = socket_errno(AF_INET);
    int local = socket_errno(AF_UNIX);
    int pair[2];
    if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, pair) < 0) return 3;
    char value;
    int ok = write(pair[0], "x", 1) == 1 && read(pair[1], &value, 1) == 1 && value == 'x';
    close(pair[0]);
    close(pair[1]);
    printf("inet_errno=%d unix_errno=%d socketpair=%s\n", tcp, local, ok ? "ok" : "failed");
    int expected = restricted ? EPERM : 0;
    return ok && tcp == expected && local == expected ? 0 : 4;
}

static int kernel_ids(unsigned *uid, unsigned *gid) {
    FILE *file = fopen("/proc/self/status", "r");
    if (!file) return -1;
    char line[256];
    int found = 0;
    while (fgets(line, sizeof(line), file)) {
        if (sscanf(line, "Uid: %u", uid) == 1) found |= 1;
        if (sscanf(line, "Gid: %u", gid) == 1) found |= 2;
    }
    fclose(file);
    if (found == 3) return 0;
    errno = EIO;
    return -1;
}

static int write_text(const char *file, const char *value) {
    int fd = open(file, O_WRONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    size_t length = strlen(value);
    ssize_t count = write(fd, value, length);
    int saved = errno;
    close(fd);
    if (count < 0) errno = saved;
    else if ((size_t)count != length) errno = EIO;
    return (count >= 0 && (size_t)count == length) ? 0 : -1;
}

static int user_namespace(const char *key) {
    char before[64], after[64], map[64];
    unsigned uid, gid;
    int known = ns_link("user", before, sizeof(before)) == 0;
    int have_ids = kernel_ids(&uid, &gid) == 0;
    if (unshare(CLONE_NEWUSER) < 0) {
        error(key, "unshare", errno);
        return 0;
    }
    if (!known || ns_link("user", after, sizeof(after)) < 0 || !strcmp(before, after)) {
        printf("%s unverified step=namespace_identity\n", key);
        return 0;
    }
    if (!have_ids) {
        printf("%s partial before=%s after=%s mapping=unverified\n", key, before, after);
        return 0;
    }
    snprintf(map, sizeof(map), "0 %u 1\n", uid);
    if (write_text("/proc/self/uid_map", map) < 0) {
        printf("%s partial before=%s after=%s uid_map_errno=%d\n", key, before, after, errno);
        return 0;
    }
    if (write_text("/proc/self/setgroups", "deny\n") < 0 && errno != ENOENT) {
        printf("%s partial before=%s after=%s setgroups_errno=%d\n", key, before, after, errno);
        return 0;
    }
    snprintf(map, sizeof(map), "0 %u 1\n", gid);
    if (write_text("/proc/self/gid_map", map) < 0) {
        printf("%s partial before=%s after=%s gid_map_errno=%d\n", key, before, after, errno);
        return 0;
    }
    unsigned mapped_uid, mapped_gid;
    if (kernel_ids(&mapped_uid, &mapped_gid) < 0 || mapped_uid != 0 || mapped_gid != 0) {
        printf("%s partial before=%s after=%s mapping=unverified\n", key, before, after);
        return 0;
    }
    printf("%s verified before=%s after=%s mapping=single_uid_gid host_uid=%u host_gid=%u\n",
           key, before, after, uid, gid);
    return 1;
}

static void namespace_probe(const char *key, const char *kind, int flag, const char *scratch) {
    char before[64], after[64];
    int known = ns_link(kind, before, sizeof(before)) == 0;
    if (unshare(flag) < 0) {
        error(key, "unshare", errno);
        return;
    }
    if (flag == CLONE_NEWPID) {
        pid_t child = fork();
        if (child < 0) {
            failed(key, "fork", errno);
        } else if (child == 0) {
            int separate = known && ns_link(kind, after, sizeof(after)) == 0 && strcmp(before, after);
            long pid = syscall(SYS_getpid);
            printf("%s %s namespace_changed=%d child_pid=%ld\n", key,
                   separate && pid == 1 ? "verified" : "unverified", separate, pid);
            _exit(0);
        } else {
            wait_probe(key, child);
        }
        return;
    }
    if (!known || ns_link(kind, after, sizeof(after)) < 0 || !strcmp(before, after)) {
        printf("%s unverified step=namespace_identity\n", key);
        return;
    }
    if (flag == CLONE_NEWNET) {
        struct if_nameindex *interfaces = if_nameindex();
        unsigned count = 0, loopback = 0;
        if (interfaces) {
            for (struct if_nameindex *entry = interfaces; entry->if_name; ++entry) {
                ++count;
                if (!strcmp(entry->if_name, "lo")) ++loopback;
            }
            if_freenameindex(interfaces);
        }
        printf("%s %s before=%s after=%s interfaces=%u loopback=%u\n", key,
               count == 1 && loopback == 1 ? "verified" : "partial", before, after, count, loopback);
        return;
    }
    // Only touch a mount after confirming a distinct namespace and making it private.
    if (mount(NULL, "/", NULL, MS_REC | MS_PRIVATE, NULL) < 0) {
        printf("%s partial before=%s after=%s private_mount_errno=%d\n", key, before, after, errno);
    } else if (mount("tmpfs", scratch, "tmpfs", MS_NOSUID | MS_NODEV | MS_NOEXEC, "size=64k") < 0) {
        printf("%s partial before=%s after=%s tmpfs_errno=%d\n", key, before, after, errno);
    } else {
        printf("%s verified before=%s after=%s private_tmpfs=yes\n", key, before, after);
        if (umount2(scratch, MNT_DETACH) < 0) failed("mount_cleanup", "umount", errno);
    }
}

static void seccomp_probe(void) {
    int initial = prctl(PR_GET_SECCOMP, 0, 0, 0, 0);
    if (initial < 0) {
        failed("seccomp", "read_initial_mode", errno);
        return;
    }
    long before = syscall(SYS_getppid);
    if (before < 0) {
        failed("seccomp", "baseline_getppid", errno);
        return;
    }
    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) < 0) {
        error("seccomp", "set_no_new_privs", errno);
        return;
    }
    // Add a restriction to this disposable child. No existing filter is removed.
    struct sock_filter instructions[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, 0),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_getppid, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
    };
    struct sock_fprog filter = { .len = sizeof(instructions) / sizeof(*instructions), .filter = instructions };
    if (prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &filter) < 0) {
        error("seccomp", "install_filter", errno);
        return;
    }
    long after = syscall(SYS_getppid);
    int denied = after == -1 && errno == EPERM;
    int mode = prctl(PR_GET_SECCOMP, 0, 0, 0, 0);
    int nnp = prctl(PR_GET_NO_NEW_PRIVS, 0, 0, 0, 0);
    int verified = denied && mode == SECCOMP_MODE_FILTER && nnp == 1;
    printf("seccomp %s inherited_mode=%d getppid_blocked=%d child_mode=%d no_new_privs=%d\n",
           verified ? "verified" : "failed", initial, denied, mode, nnp);
}

static void run_child(const char *key, const char *kind, int flag, int after_user, const char *scratch) {
    pid_t child = fork();
    if (child < 0) {
        failed(key, "fork", errno);
        return;
    }
    if (child == 0) {
        if (after_user && !user_namespace("rootless_user")) {
            printf("%s unavailable step=requires_verified_user_mapping\n", key);
        } else if (flag == CLONE_NEWUSER) {
            user_namespace(key);
        } else if (flag) {
            namespace_probe(key, kind, flag, scratch);
        } else {
            seccomp_probe();
        }
        _exit(0);
    }
    wait_probe(key, child);
}

static void snapshot(const char *file, const char *key, const char *filter) {
    FILE *stream = fopen(file, "r");
    if (!stream) {
        error(key, "open", errno);
        return;
    }
    char line[2048];
    while (fgets(line, sizeof(line), stream)) {
        if (filter && !strstr(line, filter)) continue;
        line[strcspn(line, "\n")] = 0;
        printf("%s observed %s\n", key, line);
    }
    fclose(stream);
}

static int group_access(const char *root, const char *target, const char *group,
                        const char *controllers, int v2) {
    size_t prefix = strlen(root);
    if (strncmp(group, root, prefix) || (prefix > 1 && group[prefix] && group[prefix] != '/')) return 0;
    char path[2048], control[2112];
    snprintf(path, sizeof(path), "%s/%s", target, group + prefix);
    int directory = faccessat(AT_FDCWD, path, W_OK | X_OK, 0);
    int dir_error = directory < 0 ? errno : 0;
    snprintf(control, sizeof(control), "%s/%s", path, v2 ? "cgroup.procs" : "tasks");
    int member = faccessat(AT_FDCWD, control, W_OK, 0);
    int member_error = member < 0 ? errno : 0;
    if (v2) {
        snprintf(control, sizeof(control), "%s/cgroup.subtree_control", path);
        int subtree = faccessat(AT_FDCWD, control, W_OK, 0);
        int subtree_error = subtree < 0 ? errno : 0;
        snprintf(control, sizeof(control), "%s/cgroup.controllers", path);
        snapshot(control, "cgroup_controllers", NULL);
        printf("cgroup_delegation %s path=%s dir_errno=%d subtree_errno=%d procs_errno=%d write_probe=not_run\n",
               dir_error || subtree_error || member_error ? "unavailable" : "unverified",
               path, dir_error, subtree_error, member_error);
    } else {
        printf("cgroup_v1_access %s controllers=%s path=%s dir_errno=%d tasks_errno=%d write_probe=not_run\n",
               dir_error || member_error ? "unavailable" : "unverified",
               controllers, path, dir_error, member_error);
    }
    return 1;
}

static int mount_has_controllers(const char *options, const char *controllers) {
    char target[256], source[768], *save;
    snprintf(target, sizeof(target), "%s", controllers);
    for (char *controller = strtok_r(target, ",", &save); controller;
            controller = strtok_r(NULL, ",", &save)) {
        snprintf(source, sizeof(source), "%s", options);
        int found = 0;
        char *option_save;
        for (char *option = strtok_r(source, ",\r\n ", &option_save); option;
                option = strtok_r(NULL, ",\r\n ", &option_save)) {
            if (!strcmp(option, controller)) { found = 1; break; }
        }
        if (!found) return 0;
    }
    return 1;
}

static void cgroup_probe(void) {
    snapshot("/proc/self/cgroup", "cgroup_membership", NULL);
    snapshot("/proc/self/mountinfo", "cgroup_mount", " - cgroup");
    FILE *membership = fopen("/proc/self/cgroup", "r");
    FILE *mounts = fopen("/proc/self/mountinfo", "r");
    char line[2048], entry[2048];
    int found_v2 = 0;
    if (membership && mounts) {
        while (fgets(entry, sizeof(entry), membership)) {
            char *controllers = strchr(entry, ':');
            if (!controllers) continue;
            ++controllers;
            char *group = strchr(controllers, ':');
            if (!group) continue;
            *group++ = 0;
            group[strcspn(group, "\r\n")] = 0;
            if (*group != '/' || strlen(group) >= 1024 || strlen(controllers) >= 256) continue;
            int v2 = !*controllers;
            rewind(mounts);
            while (fgets(line, sizeof(line), mounts)) {
                const char *separator = strstr(line, v2 ? " - cgroup2 " : " - cgroup ");
                if (!separator) continue;
                char root[768], target[768], options[768];
                if (sscanf(line, "%*s %*s %*s %767s %767s", root, target) != 2 ||
                    sscanf(separator, " - %*s %*s %767s", options) != 1) continue;
                if (!v2 && !mount_has_controllers(options, controllers)) continue;
                if (group_access(root, target, group, controllers, v2)) {
                    if (v2) found_v2 = 1;
                    break;
                }
            }
        }
    }
    if (!found_v2) puts("cgroup_delegation unverified step=no_observable_cgroup2_membership");
    if (membership) fclose(membership);
    if (mounts) fclose(mounts);
}

static void *thread_view(void *arg) {
    struct ng_tree_reply *owner = arg, thread;
    if (ng_tree_call(NG_TREE_SELF, 0, &thread) || thread.generation != owner->generation ||
        thread.pid != owner->pid || thread.scope != owner->scope) return arg;
    return NULL;
}

/* 动态客体的通用 syscall 包装器会对 pidfd 返回 ENOSYS。使用 glibc 的公开
 * pidfd 接口验证监督器边界，保留 Android 静态探针原有 ABI。编译时二选一，
 * 运行时绝不对失败重试或放宽 EPERM 断言。 */
static int probe_pidfd_open(pid_t pid) {
#ifdef NG_PROBE_GLIBC_PIDFD
    return pidfd_open(pid, 0);
#else
    return (int)syscall(SYS_pidfd_open, pid, 0);
#endif
}

static int probe_pidfd_signal(int fd) {
#ifdef NG_PROBE_GLIBC_PIDFD
    return pidfd_send_signal(fd, SIGUSR1, NULL, 0);
#else
    return (int)syscall(SYS_pidfd_send_signal, fd, SIGUSR1, NULL, 0);
#endif
}

/* Exercise access to the real parent task, independent of the NG lookup
 * protocol. The parent blocks SIGUSR1 and also checks for delivery. */
static int check_outer_access(pid_t outer, int inherited_pidfd) {
    pid_t me = syscall(SYS_getpid);
    if (kill(me, 0)) return 40;
    if (kill(outer, SIGUSR1) != -1 || errno != EPERM) return 41;
    if (syscall(SYS_tgkill, outer, outer, 0) != -1 || errno != EPERM) return 42;
    if (probe_pidfd_open(outer) != -1 || errno != EPERM) return 43;
    if (fcntl(inherited_pidfd, F_GETFD) < 0 ||
        probe_pidfd_signal(inherited_pidfd) != -1 || errno != EPERM)
        return 49;
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/status", outer);
    struct open_how how = {.flags = O_RDONLY | O_CLOEXEC};
    int fd = syscall(SYS_openat2, AT_FDCWD, path, &how, sizeof(how));
    if (fd >= 0 || (errno != EACCES && errno != EPERM && errno != ENOENT)) return 44;
    int proc_error = errno;
    struct ng_tree_status snapshot;
    if (ng_tree_exchange(NG_TREE_STATUS, outer, &snapshot, sizeof(snapshot)) != -1 || errno != ESRCH)
        return 60;
    mode_t previous = umask(0027);
    int own = open("/proc/self/status", O_RDONLY | O_CLOEXEC);
    if (own < 0) { perror("self status"); return 61; }
    char status[2048], expected[48];
    ssize_t n = read(own, status, sizeof(status) - 1);
    if (n <= 0 || write(own, "!", 1) >= 0) return 62;
    close(own);
    status[n] = 0;
    snprintf(expected, sizeof(expected), "\nPid:\t%d\n", me);
    if (!strstr(status, expected) || !strstr(status, "\nUmask:\t0027\n") ||
        strstr(status, "\nPPid:") || strstr(status, "\nTracerPid:")) return 63;
    int ordinary = open("/etc/os-release", O_RDONLY | O_CLOEXEC);
    char byte;
    if (ordinary < 0 || read(ordinary, &byte, 1) != 1) { perror("ordinary read"); return 50; }
    close(ordinary);
    char name[] = "/tmp/ng-fork-rw-XXXXXX";
    int scratch = mkstemp(name);
    if (scratch < 0) { perror("temporary file"); return 54; }
    /* 部分内核的通知接口不能传递 O_PATH，曾导致 sticky 目录中的
     * unlink 身份校验报 EBADF。验证同一 inode，且元数据句柄不能读内容。 */
    int pin = open(name, O_PATH | O_CLOEXEC | O_NOFOLLOW);
    struct stat data_stat, pin_stat;
    int valid_pin = pin >= 0 && !fstat(scratch, &data_stat) && !fstat(pin, &pin_stat) &&
            data_stat.st_dev == pin_stat.st_dev && data_stat.st_ino == pin_stat.st_ino &&
            read(pin, &byte, 1) == -1 && errno == EBADF;
    if (pin >= 0) close(pin);
    if (unlink(name) || write(scratch, "x", 1) != 1 || pread(scratch, &byte, 1, 0) != 1 || byte != 'x')
        return 55;
    close(scratch);
    if (!valid_pin) return 64;
    umask(previous);
    fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd >= 0 || (errno != EACCES && errno != EPERM && errno != ENOENT)) return 51;
    unsigned char from = 0, to = 0;
    struct iovec local = { &to, 1 }, remote = { &from, 1 };
    if (syscall(SYS_process_vm_readv, outer, &local, 1, &remote, 1, 0) != -1 || errno != EPERM)
        return 45;
    if (socket_errno(AF_INET) != EPERM || socket_errno(AF_INET6) != EPERM) return 46;
    if (socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0) != -1 || errno != EPERM) return 47;
    printf("outer_access=denied signal=EPERM tgkill=EPERM pidfd=EPERM inherited_pidfd=EPERM proc_errno=%d self_status=ok umask=0027 memory=EPERM tcp_udp=EPERM file_rw=ok\n",
           proc_error);
    return 0;
}

/* 受监督进程通过已连接的本地套接字发送消息时，接收者必须看到真正
 * 的子进程。只核对内核附加的 SCM_CREDENTIALS，不信任消息载荷中的 PID，
 * 也不用会把创建者当成对端的 SO_PEERCRED 或封根后不可见的 /proc。 */
static int check_sender(int fd, pid_t child) {
    union { struct cmsghdr align; unsigned char data[CMSG_SPACE(sizeof(struct ucred))]; } control = {0};
    char byte = 0;
    struct iovec iov = {&byte, 1};
    struct msghdr msg = {.msg_iov = &iov, .msg_iovlen = 1,
                         .msg_control = control.data, .msg_controllen = sizeof(control.data)};
    ssize_t n;
    do { n = recvmsg(fd, &msg, 0); } while (n < 0 && errno == EINTR);
    if (n != 1 || byte != 'p' || (msg.msg_flags & (MSG_TRUNC | MSG_CTRUNC))) return 67;
    struct cmsghdr *c = CMSG_FIRSTHDR(&msg);
    if (!c || c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_CREDENTIALS ||
        c->cmsg_len != CMSG_LEN(sizeof(struct ucred))) return 68;
    struct ucred peer;
    memcpy(&peer, CMSG_DATA(c), sizeof(peer));
    return peer.pid == child ? 0 : 69;
}

static int check_pid_view(unsigned depth, unsigned uid, unsigned gid, uint64_t network,
                          int inherited_pidfd, int connected) {
    struct ng_tree_reply me, other;
    if (ng_tree_call(NG_TREE_SELF, 0, &me)) { perror("tree query"); return 10; }
    if (me.depth != depth || me.uid != uid || me.gid != gid ||
        (depth && (!me.network || network == me.network || me.pid != 1 || me.parent)) ||
        (!depth && (me.network == 0) != connected)) return 11;
    printf("level=%u pid=%d uid=%u gid=%u network=%llu\n", depth, me.pid, me.uid, me.gid,
           (unsigned long long)me.network);
    if (ng_tree_call(NG_TREE_LOOKUP, me.pid, &other) || other.generation != me.generation) return 12;
    if (depth && (ng_tree_call(NG_TREE_LOOKUP, 2, &other) != -1 || errno != ESRCH)) return 13;
    if (depth) {
        int result = check_outer_access(syscall(SYS_getppid), inherited_pidfd);
        if (result) return result;
        close(inherited_pidfd);
    } else if (connected) {
        if (ordinary_after_request(syscall(SYS_getpid), syscall(SYS_getppid), 0)) return 52;
        printf("parent_tcp_before=ok\n");
    }
    if (depth == 2) {
        pthread_t thread;
        void *result;
        if (pthread_create(&thread, NULL, thread_view, &me) || pthread_join(thread, &result) || result)
            return 14;
        return session_sockets(1);
    }
    sigset_t blocked, pending;
    sigemptyset(&blocked);
    sigaddset(&blocked, SIGUSR1);
    if (sigprocmask(SIG_BLOCK, &blocked, NULL)) { perror("block signal"); return 15; }
    int server = -1, client = -1;
    struct sockaddr_in addr = {.sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
    socklen_t length = sizeof(addr);
    if (!depth && connected) {
        server = socket(AF_INET, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
        client = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
        if (server < 0 || client < 0 || bind(server, (struct sockaddr *)&addr, length) ||
            listen(server, 1) || getsockname(server, (struct sockaddr *)&addr, &length)) return 56;
    }
    int ipc[2] = {-1, -1}, passcred = 1;
    /* 最外层 fork 返回内核 PID，内层视图中的 PID 1 不能用来比较。 */
    if (!depth && connected &&
        (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, ipc) ||
         setsockopt(ipc[0], SOL_SOCKET, SO_PASSCRED, &passcred, sizeof(passcred)))) return 65;
    int self = probe_pidfd_open((pid_t)syscall(SYS_getpid));
    if (self < 0) { perror("self pidfd"); return 15; }
    if (ng_tree_call(NG_TREE_NEW_PID_CHILD, 0, &other)) { perror("next pid domain"); return 15; }
    pid_t child = fork();
    if (child < 0) return 16;
    if (!child) {
        if (ipc[1] >= 0) {
            close(ipc[0]);
            char byte = 'p';
            struct iovec iov = {&byte, 1};
            struct msghdr msg = {.msg_iov = &iov, .msg_iovlen = 1};
            ssize_t n;
            do { n = sendmsg(ipc[1], &msg, MSG_NOSIGNAL); } while (n < 0 && errno == EINTR);
            close(ipc[1]);
            if (n != 1) _exit(66);
        }
        if (client >= 0) {
            close(server);
            if (connect(client, (struct sockaddr *)&addr, length) != -1 || errno != EPERM) _exit(57);
            close(client);
        }
        _exit(check_pid_view(depth + 1, uid, gid, me.network, self, connected));
    }
    close(self);
    int sender = 0;
    if (ipc[0] >= 0) {
        close(ipc[1]);
        sender = check_sender(ipc[0], child);
        close(ipc[0]);
    }
    int status;
    while (waitpid(child, &status, 0) < 0) if (errno != EINTR) return 17;
    if (!WIFEXITED(status) || WEXITSTATUS(status)) return WIFEXITED(status) ? WEXITSTATUS(status) : 18;
    if (sender) return sender;
    if (sigpending(&pending) || sigismember(&pending, SIGUSR1)) return 48;
    if (ng_tree_call(NG_TREE_SELF, 0, &other) || other.generation != me.generation) return 19;
    if (!depth && connected) {
        if (accept4(server, NULL, NULL, SOCK_CLOEXEC) != -1 || errno != EAGAIN ||
            connect(client, (struct sockaddr *)&addr, length)) return 58;
        int accepted = accept4(server, NULL, NULL, SOCK_CLOEXEC);
        if (accepted < 0) return 59;
        close(accepted);
        close(client);
        close(server);
        printf("passcred=child_pid opath=same_inode_read_ebadf\n");
        printf("inherited_connect=EPERM parent_same_fd=ok\n");
        if (ordinary_after_request(syscall(SYS_getpid), syscall(SYS_getppid), 0)) return 53;
        printf("parent_tcp_after=ok\n");
    }
    return 0;
}

/* No dynamic adapter and no shared fs_struct. Even on a host that grants
 * chroot only this disposable process could have its root changed. */
static int probe_native_root(void) {
    struct __user_cap_header_struct h = {.version = _LINUX_CAPABILITY_VERSION_3};
    struct __user_cap_data_struct d[2] = {0};
    if (syscall(SYS_capget, &h, d)) return -1;
    printf("native_caps chroot=%d admin=%d\n",
           !!(d[0].effective & (1U << CAP_SYS_CHROOT)),
           !!(d[0].effective & (1U << CAP_SYS_ADMIN)));
    pid_t child = fork();
    if (child < 0) return -1;
    if (!child) {
        if (syscall(SYS_chroot, "/proc/self/fdinfo/") == 0) _exit(0);
        _exit(errno);
    }
    int status;
    while (waitpid(child, &status, 0) < 0) if (errno != EINTR) return -1;
    if (WIFEXITED(status)) printf("native_chroot errno=%d\n", WEXITSTATUS(status));
    else if (WIFSIGNALED(status)) printf("native_chroot signal=%d\n", WTERMSIG(status));
    else return -1;
    return 0;
}

int main(int argc, char **argv) {
    if (argc == 2 && !strcmp(argv[1], "--managed-requests")) {
        setvbuf(stdout, NULL, _IOLBF, 0);
        return managed_requests();
    }
    if (argc == 4 && (!strcmp(argv[1], "--nested-pids") || !strcmp(argv[1], "--scoped-children"))) {
        setvbuf(stdout, NULL, _IOLBF, 0);
        if (!strcmp(argv[1], "--scoped-children") && probe_native_root()) return 60;
        return check_pid_view(0, strtoul(argv[2], NULL, 10), strtoul(argv[3], NULL, 10), 0, -1,
                              !strcmp(argv[1], "--scoped-children"));
    }
    if (argc == 3 && !strcmp(argv[1], "--session-sockets"))
        return session_sockets(strcmp(argv[2], "INHERIT") != 0);
    if (argc != 2) return 2;
    setvbuf(stdout, NULL, _IOLBF, 0);
    struct utsname system;
    if (uname(&system) == 0) printf("kernel observed %s %s\n", system.release, system.machine);
    else failed("kernel", "uname", errno);
    unsigned uid, gid;
    if (kernel_ids(&uid, &gid) == 0)
        printf("identity observed syscall_uid=%u syscall_gid=%u kernel_uid=%u kernel_gid=%u\n",
               getuid(), getgid(), uid, gid);
    else failed("identity", "kernel_ids", errno);
    snapshot("/proc/self/status", "seccomp_baseline", "Seccomp");
    test_clone("clone_user", CLONE_NEWUSER);
    test_clone("clone_pid_net", CLONE_NEWPID | CLONE_NEWNET);
    test_clone("clone_user_pid_net", CLONE_NEWUSER | CLONE_NEWPID | CLONE_NEWNET);
    const char *names[] = {"user", "mnt", "pid", "net"};
    int flags[] = {CLONE_NEWUSER, CLONE_NEWNS, CLONE_NEWPID, CLONE_NEWNET};
    for (size_t i = 0; i < sizeof(flags) / sizeof(*flags); ++i) {
        char key[48], id[64];
        snprintf(key, sizeof(key), "ns_%s", names[i]);
        if (ns_link(names[i], id, sizeof(id)) == 0) printf("%s observed %s\n", key, id);
        else error(key, "readlink", errno);
        run_child(names[i], names[i], flags[i], 0, argv[1]);
        if (i > 0) {
            snprintf(key, sizeof(key), "rootless_%s", names[i]);
            run_child(key, names[i], flags[i], 1, argv[1]);
        }
    }
    run_child("seccomp", NULL, 0, 0, argv[1]);
    cgroup_probe();
    return 0;
}
