#pragma once

#include <errno.h>
#include <fcntl.h>
#include <linux/audit.h>
#include <linux/capability.h>
#include <linux/close_range.h>
#include <linux/filter.h>
#include <linux/landlock.h>
#include <linux/seccomp.h>
#include <sched.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mount.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

/* Only the single-threaded NG supervisor runs this code. It is outside the
 * guest loader, and its caller's credentials and namespaces are unchanged. */
static int write_mapping(const char *path, const char *value) {
    int fd = open(path, O_WRONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    size_t length = strlen(value);
    ssize_t n;
    do { n = write(fd, value, length); } while (n < 0 && errno == EINTR);
    int error = n < 0 ? errno : EIO;
    close(fd);
    if (n == (ssize_t)length) return 0;
    errno = error;
    return -1;
}

static int map_identity(const char *path, const char *id, unsigned outside, unsigned *inside) {
    if (!id || *id < '0' || *id > '9') { errno = EINVAL; return -1; }
    char *end;
    unsigned long value = strtoul(id, &end, 10);
    if (*end || value >= UINT32_MAX) { errno = EINVAL; return -1; }
    *inside = (unsigned)value;
    char line[48];
    snprintf(line, sizeof(line), "%lu %u 1\n", value, outside);
    return write_mapping(path, line);
}

/* Only expected kernel refusals at an isolation operation are capability
 * results. Missing executables, I/O errors and invalid input are failures. */
static int isolation_error(int *unavailable) {
    *unavailable = errno == ENOSYS || errno == EPERM || errno == EACCES ||
                   errno == EOPNOTSUPP || errno == EINVAL;
    return -1;
}

enum namespace_index { NS_USER, NS_PID, NS_NET, NS_MNT, NS_COUNT };
static const char *const namespace_files[NS_COUNT] = {
    "/proc/self/ns/user", "/proc/self/ns/pid", "/proc/self/ns/net", "/proc/self/ns/mnt"
};
struct namespace_state {
    struct stat original[NS_COUNT];
    unsigned uid, gid;
};

static int verify_namespace(const struct namespace_state *state, enum namespace_index index) {
    struct stat now;
    if (stat(namespace_files[index], &now) < 0) return -1;
    const struct stat *old = &state->original[index];
    if (old->st_dev != now.st_dev || old->st_ino != now.st_ino) return 0;
    errno = EPROTO;
    return -1;
}

/* PID membership changes on the next fork. The supervisor remains outside
 * the PID namespace so it can stop PID 1 and observe the actual exit status. */
static int prepare_namespaces(struct namespace_state *state, int *unavailable) {
    uid_t uid = getuid();
    gid_t gid = getgid();
    int missing = 0;
    for (int i = 0; i < NS_COUNT; i++)
        if (stat(namespace_files[i], &state->original[i]) < 0 && !missing) missing = errno;
    if (unshare(CLONE_NEWUSER) < 0) return isolation_error(unavailable);
    if (missing) { errno = missing; return -1; }
    if (verify_namespace(state, NS_USER) < 0) return -1;
    if (write_mapping("/proc/self/setgroups", "deny\n") < 0 ||
        map_identity("/proc/self/uid_map", getenv("NG_UID"), uid, &state->uid) < 0 ||
        map_identity("/proc/self/gid_map", getenv("NG_GID"), gid, &state->gid) < 0) return -1;
    if (getuid() != state->uid || getgid() != state->gid) { errno = EPROTO; return -1; }
    if (unshare(CLONE_NEWPID | CLONE_NEWNET) < 0) return isolation_error(unavailable);
    return verify_namespace(state, NS_NET);
}

static int enter_namespaces(const struct namespace_state *state, int *unavailable) {
    if (getpid() != 1 || geteuid() != state->uid || getegid() != state->gid) {
        errno = EPROTO;
        return -1;
    }
    if (verify_namespace(state, NS_PID) < 0) return -1;
    if (unshare(CLONE_NEWNS) < 0) return isolation_error(unavailable);
    if (verify_namespace(state, NS_MNT) < 0) return -1;
    if (mount(NULL, "/", NULL, MS_REC | MS_PRIVATE, NULL) < 0 ||
        mount("proc", "/proc", "proc", MS_NOSUID | MS_NODEV | MS_NOEXEC, NULL) < 0)
        return isolation_error(unavailable);
    struct __user_cap_header_struct header = { .version = _LINUX_CAPABILITY_VERSION_3 };
    struct __user_cap_data_struct empty[2] = {0};
    return syscall(SYS_capset, &header, empty);
}

static int allow_path(int rules, const char *path, uint64_t rights) {
    if (!path || path[0] != '/') { errno = EINVAL; return -1; }
    int fd = open(path, O_PATH | O_CLOEXEC);
    if (fd < 0) return -1;
    struct landlock_path_beneath_attr rule = { .parent_fd = fd, .allowed_access = rights };
    int status = syscall(SYS_landlock_add_rule, rules, LANDLOCK_RULE_PATH_BENEATH, &rule, 0);
    int error = errno;
    close(fd);
    errno = error;
    return status;
}

/* An APK-supplied ICD can sit outside the leased Mesa tree. Bind only
 * the selected regular file, never its siblings or the containing directory. */
static int allow_driver_file(int rules, const char *path, uint64_t access, mode_t type) {
    if (!path || path[0] != '/' || strstr(path, "..") ||
        (type == S_IFCHR && strncmp(path, "/dev/", 5))) { errno = EINVAL; return -1; }
    int fd = open(path, O_PATH | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return -1;
    struct stat st;
    int rc = fstat(fd, &st);
    if (!rc && (st.st_mode & S_IFMT) != type) { errno = ENODEV; rc = -1; }
    if (!rc) {
        struct landlock_path_beneath_attr rule = { .parent_fd = fd, .allowed_access = access };
        rc = syscall(SYS_landlock_add_rule, rules, LANDLOCK_RULE_PATH_BENEATH, &rule, 0);
    }
    int saved = errno;
    close(fd);
    errno = saved;
    return rc;
}

/* Only the launcher can supply these paths. Never grant access based on a
 * guest-supplied bind list or library search path. */
static int allow_display_session(int rules, uint64_t read, uint64_t runtime) {
    const char *display = getenv("NG_SESSION_DISPLAY");
    if (!display) return 0;
    const char *driver = getenv("NG_SESSION_DRIVER");
    const char *icd = getenv("NG_SESSION_ICD");
    const char *gbm = getenv("NG_SESSION_GBM");
    const char *codec = getenv("NG_SESSION_CODEC");
    const char *pixbuf = getenv("NG_SESSION_PIXBUF");
    uint64_t libraries = runtime | LANDLOCK_ACCESS_FS_READ_DIR;
    /* Wayland clients may create a private proxy socket in their per-window
     * XDG_RUNTIME_DIR. No write, removal or rename of existing entries. */
    if (allow_path(rules, display, read | LANDLOCK_ACCESS_FS_READ_DIR | LANDLOCK_ACCESS_FS_MAKE_SOCK) ||
        allow_path(rules, driver, libraries)) return -1;
    const char *render = getenv("NG_SESSION_RENDER_NODE");
    const char *heap = getenv("NG_SESSION_DMA_HEAP");
    if (icd && allow_driver_file(rules, icd, read, S_IFREG)) return -1;
    if (gbm && allow_driver_file(rules, gbm, read, S_IFREG)) return -1;
    if (render && allow_driver_file(rules, render, read | LANDLOCK_ACCESS_FS_WRITE_FILE, S_IFCHR)) return -1;
    if (heap && allow_driver_file(rules, heap, read, S_IFCHR)) return -1;
    if (codec && allow_path(rules, codec, libraries)) return -1;
    return pixbuf ? allow_path(rules, pixbuf, libraries) : 0;
}

/* All descendants inherit the initial process's Landlock domain. */
static int local_domain(const char *loader, int *unavailable, int tree, int connected) {
    const uint64_t read = LANDLOCK_ACCESS_FS_READ_FILE;
    const uint64_t runtime = read | LANDLOCK_ACCESS_FS_EXECUTE;
    const uint64_t device = read | LANDLOCK_ACCESS_FS_WRITE_FILE;
    struct landlock_ruleset_attr policy = {
        .handled_access_fs = runtime | LANDLOCK_ACCESS_FS_READ_DIR | LANDLOCK_ACCESS_FS_WRITE_FILE |
            LANDLOCK_ACCESS_FS_TRUNCATE | LANDLOCK_ACCESS_FS_REFER | LANDLOCK_ACCESS_FS_REMOVE_DIR |
            LANDLOCK_ACCESS_FS_REMOVE_FILE | LANDLOCK_ACCESS_FS_MAKE_REG | LANDLOCK_ACCESS_FS_MAKE_DIR |
            LANDLOCK_ACCESS_FS_MAKE_SOCK | LANDLOCK_ACCESS_FS_MAKE_SYM | LANDLOCK_ACCESS_FS_MAKE_FIFO |
            LANDLOCK_ACCESS_FS_MAKE_CHAR | LANDLOCK_ACCESS_FS_MAKE_BLOCK,
        .handled_access_net = connected ? 0 : LANDLOCK_ACCESS_NET_BIND_TCP | LANDLOCK_ACCESS_NET_CONNECT_TCP,
        .scoped = LANDLOCK_SCOPE_SIGNAL | LANDLOCK_SCOPE_ABSTRACT_UNIX_SOCKET,
    };
    int rules = syscall(SYS_landlock_create_ruleset, &policy, sizeof(policy), 0);
    if (rules < 0) return isolation_error(unavailable);
    int status = -1;
    if (allow_path(rules, getenv("DDNATV_ROOT"), policy.handled_access_fs) == 0 &&
        allow_path(rules, loader, runtime) == 0 &&
        allow_path(rules, getenv("NG_SESSION_LD_PRELOAD"), runtime) == 0 &&
        (!connected || allow_display_session(rules, read, runtime) == 0) &&
        allow_path(rules, "/dev/null", device) == 0 &&
        allow_path(rules, "/dev/zero", device) == 0 &&
        allow_path(rules, "/dev/urandom", read) == 0 &&
        /* In a tree this rule would give every descendant read access to
         * the original launcher's process files, even across PID domains. */
        (tree || allow_path(rules, "/proc/self", read | LANDLOCK_ACCESS_FS_READ_DIR) == 0))
        status = syscall(SYS_landlock_restrict_self, rules, 0);
    int error = errno;
    close(rules);
    errno = error;
    return status;
}

#define NG_NETWORK_EVENT 0x4e54
static int restrict_command_syscalls(int connected) {
    const uint32_t deny = SECCOMP_RET_ERRNO | EPERM;
    const uint32_t network = connected ? SECCOMP_RET_TRACE | NG_NETWORK_EVENT : deny;
#define DENY_SYSCALL(name) \
    BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_##name, 0, 1), \
    BPF_STMT(BPF_RET | BPF_K, deny)
    struct sock_filter filters[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AUDIT_ARCH_AARCH64, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_KILL_PROCESS),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
        DENY_SYSCALL(io_uring_setup),
        /* Cross-process memory and FD access must stay unavailable even
         * when two Android processes share a kernel UID. */
        DENY_SYSCALL(ptrace),
        /* The static ELF broker must exchange syscall arguments with its
         * own child. Landlock mediates process_vm_* against the target
         * domain. Supervised commands also check the target generation. */
        DENY_SYSCALL(pidfd_getfd),
        DENY_SYSCALL(setns),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_socket, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, network),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_bind, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, network),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_connect, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, network),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_socketpair, 0, 3),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AF_UNIX, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, deny),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
    };
#undef DENY_SYSCALL
    struct sock_fprog program = { .len = sizeof(filters) / sizeof(filters[0]), .filter = filters };
    return prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &program, 0, 0);
}

static int restrict_command(const struct namespace_state *state, const char *loader, int *unavailable,
                            int tree, int connected, int mediated) {
    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) < 0) return -1;
    // Only the caller's pipes may cross exec. Keep the error pipe open until then.
    for (int fd = 0; fd <= 2; ++fd) {
        struct stat info;
        if (fstat(fd, &info) < 0) return -1;
        if (!S_ISFIFO(info.st_mode)) { errno = EINVAL; return -1; }
    }
    if (syscall(SYS_close_range, 3, ~0U, CLOSE_RANGE_CLOEXEC) < 0) return -1;
    if (state && enter_namespaces(state, unavailable) < 0) return -1;
    /* The alternative gate is installed before exec by prepare_tree.
     * No unsupervised, offline or private-namespaces launch can select it. */
    if (mediated && (!tree || !connected || state)) { errno = EINVAL; return -1; }
    if (!mediated && local_domain(loader, unavailable, tree, connected) < 0) return -1;
    return restrict_command_syscalls(connected);
}
