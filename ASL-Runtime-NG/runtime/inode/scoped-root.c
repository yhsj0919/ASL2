/* Dynamic ABI for the supervisor-owned restricted proc root. These
 * operations never grant or change a capability in Android. */
#include <linux/capability.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <stddef.h>

static long ng_fs_op(unsigned op, unsigned a, unsigned b);

/* Display trees audit their FDs before entering the user namespace.
 * Unrelated command trees keep their listener slot for the static broker. */
static int ng_start_audit(void) {
    long active = ng_fs_op(NG_FS_AUDIT, 0, 0);
    if (active) return active < 0 ? -1 : 0;
    struct sock_filter filter[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_prctl, 0, 3),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, NG_SELF_DIRECTORY, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_USER_NOTIF),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW)
    };
    struct sock_fprog prog = {.len = sizeof(filter) / sizeof(filter[0]), .filter = filter};
    int fd = call_orig_syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, SECCOMP_FILTER_FLAG_NEW_LISTENER,
                               (unsigned long)&prog, 0, 0, 0);
    if (fd < 0) return -1;
    struct ng_tree_reply ack;
    int ret = ng_tree_exchange_fd(NG_TREE_FS_LISTENER, 0, &ack, sizeof(ack), fd, NULL);
    int saved = errno;
    close(fd);
    errno = saved;
    return ret;
}

static long ng_fs_op(unsigned op, unsigned a, unsigned b) {
    /* A sealed, single-threaded process can publish the irreversible cwd
     * state to the threads it creates later. Never cache an unlocked state
     * or use the cache to authorize an operation. Separate PIDs may share
     * an address space without sharing an fs_struct. */
    static pid_t sealed_owner;
    if (op == NG_FS_STATE &&
        __atomic_load_n(&sealed_owner, __ATOMIC_ACQUIRE) == ng_native_pid()) return 2;
    long result = call_orig_syscall(SYS_prctl, NG_FS_CONTROL, op, a, b, 0, 0);
    if (op == NG_FS_STATE && result == 2)
        __atomic_store_n(&sealed_owner, ng_native_pid(), __ATOMIC_RELEASE);
    return result;
}

#include <pthread.h>

/* Snapshot the initial thread's own mapping at exec. A later application
 * filter can deny even a query to the NG supervisor. */
static struct {
    pid_t owner;
    pthread_t initial;
    long top, space;
} ng_exec_stack;

/* A fork from the initial thread copies its stack mapping. Rebind only
 * that copy, not an arbitrary clone stack or a fork from a worker. */
static void ng_stack_after_fork(void) {
    uintptr_t sp = (uintptr_t)&sp;
    long top = ng_exec_stack.top;
    if (!ng_exec_stack.owner || !pthread_equal(ng_exec_stack.initial, pthread_self()) ||
        sp >= (uintptr_t)top || sp < (uintptr_t)(top - ng_exec_stack.space)) {
        ng_exec_stack.owner = 0;
        return;
    }
    ng_exec_stack.owner = ng_native_pid();
}

static void ng_capture_exec_stack(void) {
    long top = ng_fs_op(NG_FS_STACK_TOP, 0, 0);
    if (top <= 0) return;
    long space = ng_fs_op(NG_FS_STACK_LIMIT, 0, 0);
    if (space <= 0 || space > top) return;
    ng_exec_stack.top = top;
    ng_exec_stack.space = space;
    ng_exec_stack.initial = pthread_self();
    ng_exec_stack.owner = ng_native_pid();
    pthread_atfork(NULL, NULL, ng_stack_after_fork);
}

/* glibc opens maps internally without going through a public fopen hook.
 * Recover only the calling initial thread on procfs access failures. */
int pthread_getattr_np(pthread_t thread, pthread_attr_t *attr) {
    int (*native)(pthread_t, pthread_attr_t *) = dlsym(RTLD_NEXT, "pthread_getattr_np");
    if (!native) return ENOSYS;
    int rc = native(thread, attr);
    if ((rc != EACCES && rc != ENOENT && rc != EPERM) ||
        !pthread_equal(thread, pthread_self()) ||
        ng_exec_stack.owner <= 0 || ng_exec_stack.owner != ng_native_pid() ||
        ng_exec_stack.owner != call_orig_syscall(SYS_gettid, 0, 0, 0, 0, 0, 0)) return rc;
    long top = ng_exec_stack.top;
    struct rlimit limit;
    if (getrlimit(RLIMIT_STACK, &limit)) return rc;
    size_t size = (size_t)ng_exec_stack.space;
    if (limit.rlim_cur < size) size = limit.rlim_cur;
    uintptr_t base = (uintptr_t)top - size;
    if ((uintptr_t)&base < base || (uintptr_t)&base >= (uintptr_t)top) return rc;
    int policy;
    struct sched_param sched;
    cpu_set_t mask;
    int err = pthread_getschedparam(thread, &policy, &sched);
    if (!err) err = pthread_getaffinity_np(thread, sizeof(mask), &mask);
    if (!err) err = pthread_attr_init(attr);
    if (err) return err;
    if (!(err = pthread_attr_setstack(attr, (void *)base, size)) &&
        !(err = pthread_attr_setguardsize(attr, 0)) &&
        !(err = pthread_attr_setschedpolicy(attr, policy)) &&
        !(err = pthread_attr_setschedparam(attr, &sched)))
        err = pthread_attr_setaffinity_np(attr, sizeof(mask), &mask);
    if (err) pthread_attr_destroy(attr);
    return err;
}

static int ng_fs_hidden(void) {
    if (!ng_fs_op(NG_FS_STATE, 0, 0)) return 0;
    errno = EACCES;
    return 1;
}

static int ng_proc_chroot(const char *path) {
    if (!path) { errno = EFAULT; return -1; }
    const char *base = "/proc/self/";
    size_t n = strlen(base);
    if (strncmp(path, base, n)) { errno = EPERM; return -1; }
    path += n;
    size_t end = strcspn(path, "/");
    unsigned op = end == 6 && !memcmp(path, "fdinfo", 6) ? NG_FS_SEAL_FDINFO :
                  end == 2 && !memcmp(path, "fd", 2) ? NG_FS_SEAL_FD : 0;
    path += end;
    while (*path == '/' || (*path == '.' && (!path[1] || path[1] == '/'))) path++;
    if (*path || !op) { errno = EPERM; return -1; }
    return ng_fs_op(op, 0, 0);
}

static int ng_caps(void *header, void *data, int set) {
    struct __user_cap_header_struct *h = header;
    struct __user_cap_data_struct *d = data;
    if (!h) { errno = EFAULT; return -1; }
    if (h->version != _LINUX_CAPABILITY_VERSION_3 && h->version != _LINUX_CAPABILITY_VERSION_2) {
        h->version = _LINUX_CAPABILITY_VERSION_3;
        errno = EINVAL;
        return -1;
    }
    if (h->pid && h->pid != getpid()) { errno = EPERM; return -1; }
    if (!d) { errno = EFAULT; return -1; }
    if (set) {
        if (d[1].effective || d[1].permitted || d[1].inheritable || d[0].inheritable) {
            errno = EPERM;
            return -1;
        }
        /* Drop the native thread's sets as well. Do not attempt to
         * translate a guest-only permission into a host grant. */
        struct __user_cap_header_struct self = {.version = _LINUX_CAPABILITY_VERSION_3};
        struct __user_cap_data_struct empty[2] = {0};
        if (call_orig_syscall(SYS_capset, (unsigned long)&self, (unsigned long)empty, 0, 0, 0, 0))
            return -1;
        int rc = ng_fs_op(NG_FS_DROP_CAPS, d[0].permitted, d[0].effective);
        if (!rc) ng_empty_caps_owner = d[0].permitted ? 0 : ng_native_pid();
        return rc;
    }
    /* A guest process can restrict its own syscall set after dropping all
     * capabilities. Honor the kernel check (including any denial) before
     * consulting the guest domain. Never issue an unrelated private prctl
     * just to re-read a known empty set. No snapshot grants authority. */
    struct __user_cap_header_struct self = {.version = h->version};
    struct __user_cap_data_struct native[2] = {0};
    if (call_orig_syscall(SYS_capget, (unsigned long)&self, (unsigned long)native, 0, 0, 0, 0))
        return -1;
    pid_t owner = ng_native_pid();
    if (owner > 0 && (owner == ng_empty_caps_owner ||
        (owner == ng_current_owner && !ng_current.user_scope) ||
        (owner == __atomic_load_n(&ng_process_owner, __ATOMIC_ACQUIRE) && !ng_process_view.user_scope))) {
        memset(d, 0, sizeof(*d) * 2);
        return 0;
    }
    long value = ng_fs_op(NG_FS_GET_CAPS, 0, 0);
    if (value < 0) return -1;
    if (!value && owner > 0) ng_empty_caps_owner = owner;
    memset(d, 0, sizeof(*d) * 2);
    d[0].permitted = (uint64_t)value >> 32;
    d[0].effective = (unsigned)value;
    return 0;
}
