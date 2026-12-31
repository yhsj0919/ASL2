/* Restricted Linux guest ABI, built only for SCOPED_CHILDREN.
 * The monitor authenticates the caller, binds a stopped child before it
 * executes and checks native access, even if these wrappers are not used.
 * No native namespace request is retried on rejection. */
#include <sched.h>
#include <signal.h>
#include <sys/resource.h>
#include <sys/wait.h>

static __thread struct ng_tree_reply ng_current;
static __thread pid_t ng_current_owner;
static __thread int ng_in_lookup;
/* Only a negative capability snapshot is reusable. A new user domain
 * invalidates it and a fork cannot match the native PID. */
static __thread pid_t ng_empty_caps_owner;

/* Only the leader publishes a complete mapping. The supervisor disallows
 * identity changes in a multithreaded process. Worker threads can read
 * this snapshot without inspecting a possibly closed control socket. */
static struct ng_tree_reply ng_process_view;
static pid_t ng_process_owner;

static void ng_forget_view(void) {
    ng_empty_caps_owner = 0;
    ng_current_owner = 0;
    __atomic_store_n(&ng_process_owner, 0, __ATOMIC_RELEASE);
}

static pid_t ng_native_pid(void) {
    return call_orig_syscall(SYS_getpid, 0, 0, 0, 0, 0, 0);
}

/* A fork inherits the TLS of its caller. Never inherit a cached PID or
 * identity, including across clone() which does not run atfork handlers. */
static const struct ng_tree_reply *ng_current_view(void) {
    pid_t owner = ng_native_pid();
    if (owner > 0 && owner == ng_current_owner &&
        (!ng_current.user_scope || (ng_current.mapped & NG_IDS_READY) == NG_IDS_READY))
        return &ng_current;
    if (owner > 0 && owner == __atomic_load_n(&ng_process_owner, __ATOMIC_ACQUIRE)) {
        ng_current = ng_process_view;
        ng_current_owner = owner;
        return &ng_current;
    }
    if (ng_in_lookup) { errno = EDEADLK; return NULL; }
    ng_in_lookup = 1;
    struct ng_tree_reply self;
    int result = ng_tree_call(NG_TREE_SELF, 0, &self);
    ng_in_lookup = 0;
    if (result) return NULL;
    ng_current = self;
    ng_current_owner = owner;
    if (owner > 0 && (!self.user_scope || (self.mapped & NG_IDS_READY) == NG_IDS_READY) &&
        owner == call_orig_syscall(SYS_gettid, 0, 0, 0, 0, 0, 0)) {
        ng_process_view = self;
        __atomic_store_n(&ng_process_owner, owner, __ATOMIC_RELEASE);
    }
    return &ng_current;
}

#include "scoped-root.c"
/* The workspace is pinned by the session for the lifetime of this exec.
 * A sandbox may allow a file without permitting a second stat of "/".
 * Store just the workspace boundary, never an open FD or a permission. */
static struct {
    dev_t dev;
    ino_t ino;
    int valid;
} ng_space_boundary;
static int ng_display_session;

__attribute__((constructor(104))) static void ng_acquire_identity(void) {
    const struct ng_tree_reply *self = ng_current_view();
    if (!self) {
        dprintf(STDERR_FILENO, "NG guest identity unavailable at exec: errno=%d\n", errno);
        _exit(125);
    }
    /* Don't retain a runtime-owned directory in a restricted child.
     * A LOCPATH based on the parent's CLOEXEC fd may now refer to
     * something unrelated, so never pass the old number to glibc. */
    int display = ng_fs_op(NG_FS_DISPLAY, 0, 0) == 1;
    ng_display_session = display;
    /* PTRACE_EVENT_EXEC in guest_tree.h clears the executing task's sets. */
    ng_empty_caps_owner = ng_native_pid();
    ng_capture_exec_stack();
    /* An application that presents in its launcher may delegate texture
     * verification to a helper with no GPU. Keep the primary driver choice
     * in the launcher. Descendants prefer the same EGL device but can use
     * Mesa's normal offscreen fallback if device discovery is denied. */
    if (display && self->generation > 1) {
        const char *automatic = getenv("NG_HELPER_GALLIUM_AUTO");
        const char *driver = getenv("GALLIUM_DRIVER");
        if (automatic && driver && !strcmp(driver, automatic))
            unsetenv("GALLIUM_DRIVER");
        unsetenv("NG_HELPER_GALLIUM_AUTO");
    }
    struct stat root;
    if (g_ddnatv_root_len &&
        !call_orig_syscall(SYS_newfstatat, AT_FDCWD, (unsigned long)g_ddnatv_root,
                           (unsigned long)&root, 0, 0, 0) && S_ISDIR(root.st_mode)) {
        ng_space_boundary.dev = root.st_dev;
        ng_space_boundary.ino = root.st_ino;
        ng_space_boundary.valid = 1;
    }
    if (!self->user_scope && !display) ng_set_locale_path();
    else {
        /* exec closes NG's locale and conversion directory fds together. */
        if (ng_libc_directory_ref(getenv("LOCPATH"))) unsetenv("LOCPATH");
        if (ng_libc_directory_ref(getenv("GCONV_PATH"))) unsetenv("GCONV_PATH");
    }
    // 同一 seccomp 过滤链只能有一个通知监听器。带静态辅助进程的桌面包
    // 在首次进入子用户域时由 ng_enter_child/ng_domain_unshare 安装审计，
    // 注册失败仍终止子进程。外层保留静态 ELF 文件访问代理所需的槽位。
    if (!self->user_scope && display && ng_fs_op(NG_FS_CHILD_AUDIT, 0, 0) != 1 && ng_start_audit()) {
        dprintf(2, "NG directory audit unavailable: errno=%d\n", errno);
        _exit(125);
    }
}

pid_t getpid(void) {
    const struct ng_tree_reply *v = ng_current_view();
    return v && v->guest_view ? v->pid : ng_native_pid();
}

pid_t getppid(void) {
    const struct ng_tree_reply *v = ng_current_view();
    if (!v || !v->guest_view) return call_orig_syscall(SYS_getppid, 0, 0, 0, 0, 0, 0);
    /* Parents can leave the tree between two queries. */
    struct ng_tree_reply self;
    return ng_tree_call(NG_TREE_SELF, 0, &self) ? 0 : self.parent;
}

static unsigned ng_mapped_id(int group) {
    const struct ng_tree_reply *v = ng_current_view();
    if (!v) return 65534;
    return group ? v->gid : v->uid;
}

int getresuid(uid_t *r, uid_t *e, uid_t *s) {
    const struct ng_tree_reply *v = ng_current_view();
    if (!v) return -1;
    if (!r || !e || !s) { errno = EFAULT; return -1; }
    *r = *e = *s = v->uid;
    return 0;
}

int getresgid(gid_t *r, gid_t *e, gid_t *s) {
    const struct ng_tree_reply *v = ng_current_view();
    if (!v) return -1;
    if (!r || !e || !s) { errno = EFAULT; return -1; }
    *r = *e = *s = v->gid;
    return 0;
}

static int ng_same_ids(int group, unsigned a, unsigned b, unsigned c) {
    unsigned id = ng_mapped_id(group);
    if ((a == id || a == UINT_MAX) && (b == id || b == UINT_MAX) &&
        (c == id || c == UINT_MAX)) return 0;
    errno = EPERM;
    return -1;
}

static int ng_domain_unshare(int flags) {
    const struct ng_tree_reply *prior = ng_current_view();
    if (!prior) return -1;
    int first = (flags & CLONE_NEWUSER) && !prior->user_scope;
    struct ng_tree_reply after;
    if (ng_tree_call(NG_TREE_GUEST_UNSHARE, flags, &after)) return -1;
    ng_forget_view();
    if (first && ng_start_audit()) {
        /* The domain is committed. Do not resume using the old identity
         * or tell a caller that the transition was rolled back. */
        dprintf(STDERR_FILENO, "NG new user domain audit failed: errno=%d\n", errno);
        _exit(125);
    }
    return 0;
}

/* Use the guest's own proc mount point for directory handles. No directory
 * handle to the host proc root is ever opened or transferred. Recognize
 * dup'd handles by inode so that close/reuse cannot redirect a lookup. */
static __thread struct stat ng_proc_base;
static int ng_proc_root(int flags) {
    init_ddnatv_hook();
    if (!g_ddnatv_root_len || (flags & (O_ACCMODE | O_CREAT | O_TRUNC))) {
        errno = EACCES;
        return -1;
    }
    char base[PATH_MAX];
    if (snprintf(base, sizeof(base), "%s/proc", g_ddnatv_root) >= (int)sizeof(base)) {
        errno = ENAMETOOLONG;
        return -1;
    }
    int fd = call_orig_syscall(SYS_openat, AT_FDCWD, (unsigned long)base,
                               flags | O_DIRECTORY | O_NOFOLLOW, 0, 0, 0);
    if (fd >= 0 && call_orig_syscall(SYS_fstat, fd, (unsigned long)&ng_proc_base, 0, 0, 0, 0)) {
        int error = errno;
        close(fd);
        errno = error;
        return -1;
    }
    return fd;
}

static int ng_is_proc_root(int dir) {
    if (dir < 0 || !ng_proc_base.st_ino) return 0;
    struct stat st;
    return !call_orig_syscall(SYS_fstat, dir, (unsigned long)&st, 0, 0, 0, 0) &&
           st.st_dev == ng_proc_base.st_dev && st.st_ino == ng_proc_base.st_ino;
}

#include "session-device.c"
#include "namespace-fd.c"

static int ng_proc_task_stat(int dir, const char *path, int flags, struct stat *out) {
    if (!path) return -2;
    int ns = ng_ns_stat(dir, path, flags, out);
    if (ns != -2) return ns;
    if (dir >= 0 && flags == 0 && *path >= '0' && *path <= '9') {
        char *end;
        long fd = strtol(path, &end, 10);
        if (!*end && fd >= 0 && fd <= INT_MAX && ng_fs_op(NG_FS_IS_FD_LIST, dir, fd) == 1)
            return call_orig_syscall(SYS_fstat, fd, (unsigned long)out, 0, 0, 0, 0);
    }
    if (!strcmp(path, "/proc/self/task") || !strcmp(path, "/proc/self/task/") ||
        ((!strcmp(path, "self/task") || !strcmp(path, "self/task/")) && ng_is_proc_root(dir))) {
        /* Preserve the running kernel's actual thread count, even when
         * called from a process which has just forked or created a thread. */
        int ret = call_orig_syscall(SYS_newfstatat, AT_FDCWD, (unsigned long)"/proc/self/task",
                                    (unsigned long)out, flags, 0, 0);
        if (ret < 0 && dir >= 0 && path[0] != '/' && ng_fs_op(NG_FS_STATE, 0, 0) > 0) {
            int fd = call_orig_syscall(SYS_prctl, NG_SELF_DIRECTORY, NG_TASK_METADATA, dir, 0, 0, 0);
            if (fd < 0) return -1;
            ret = ng_finish(fd, call_orig_syscall(SYS_fstat, fd, (unsigned long)out, 0, 0, 0, 0));
        }
        if (!ret) { out->st_uid = getuid(); out->st_gid = getgid(); }
        return ret;
    }
    return -2;
}

static pid_t ng_child_result(pid_t host) {
    if (host <= 0) return host;
    const struct ng_tree_reply *v = ng_current_view();
    if (!v) return -1;
    if (!v->guest_view) return host;
    struct ng_tree_reply child;
    if (ng_tree_call(NG_TREE_CHILD_NUMBER, host, &child)) return -1;
    return child.pid;
}

struct ng_child_start {
    int first_user;
    int (*entry)(void *);
    void *argument;
    int flags;
    sigset_t mask;
};

static int ng_enter_child(void *opaque) {
    struct ng_child_start *start = opaque;
    const struct ng_tree_reply *v = ng_current_view();
    if (!v || ((start->flags & CLONE_NEWUSER) && !v->user_scope) ||
        ((start->flags & CLONE_NEWPID) && (!v->guest_view || v->pid != 1 || v->parent)) ||
        ((start->flags & CLONE_NEWNET) && !v->network) ||
        sigprocmask(SIG_SETMASK, &start->mask, NULL)) return 125;
    if (start->first_user && ng_start_audit()) return 125;
    return start->entry(start->argument);
}

/* Domain changes require a separate address space and a waitable child.
 * A vfork with shared FS and private TLS must run the caller's callback
 * directly. It cannot use the parent's TLS or a stack-local trampoline. */
int clone(int (*fn)(void *), void *stack, int flags, void *arg, ...) {
    if (!fn || !stack) { errno = EINVAL; return -1; }
    const int supported = CLONE_NEWUSER | CLONE_NEWPID | CLONE_NEWNET;
    int (*create)(int (*)(void *), void *, int, void *, ...) = dlsym(RTLD_NEXT, "clone");
    if (!create) { errno = ENOSYS; return -1; }
    if (flags == (CLONE_FS | SIGCHLD))
        return ng_child_result(create(fn, stack, flags, arg));
    if (flags == (CLONE_VM | CLONE_VFORK | CLONE_SETTLS | CLONE_FS | SIGCHLD)) {
        va_list ap;
        va_start(ap, arg);
        (void)va_arg(ap, void *);
        void *tls = va_arg(ap, void *);
        va_end(ap);
        if (!tls) { errno = EINVAL; return -1; }
        return ng_child_result(create(fn, stack, flags, arg, NULL, tls, NULL));
    }
    if ((flags & ~supported) != SIGCHLD) { errno = EOPNOTSUPP; return -1; }
    struct ng_child_start start = {.entry = fn, .argument = arg, .flags = flags & supported};
    if (flags & CLONE_NEWUSER) {
        const struct ng_tree_reply *prior = ng_current_view();
        if (!prior) return -1;
        start.first_user = !prior->user_scope;
    }
    sigset_t block;
    sigfillset(&block);
    if (sigprocmask(SIG_SETMASK, &block, &start.mask)) return -1;
    struct ng_tree_reply reply;
    pid_t result = -1;
    if (start.flags && ng_tree_call(NG_TREE_GUEST_CLONE, start.flags, &reply)) {
        int error = errno;
        /* A lost response may have left a reservation on this thread. */
        if (error == EAGAIN || error == EINTR || error == EPROTO || error == ETIMEDOUT)
            ng_tree_call(NG_TREE_CANCEL_CLONE, 0, &reply);
        errno = error;
    } else {
        result = create(ng_enter_child, stack, SIGCHLD, &start);
        if (result < 0 && start.flags) {
            int saved = errno;
            ng_tree_call(NG_TREE_CANCEL_CLONE, 0, &reply);
            errno = saved;
        }
        result = ng_child_result(result);
    }
    int saved = errno;
    sigprocmask(SIG_SETMASK, &start.mask, NULL);
    errno = saved;
    return result;
}

pid_t wait4(pid_t id, int *status, int options, struct rusage *usage) {
    const struct ng_tree_reply *v = ng_current_view();
    if (!v) return -1;
    struct ng_tree_reply child;
    if (v->guest_view && id != -1) {
        if (id <= 0) { errno = EOPNOTSUPP; return -1; }
        if (ng_tree_call(NG_TREE_CHILD_TARGET, id, &child)) return -1;
        id = child.native;
    }
    int temp;
    if (!status) status = &temp;
    pid_t got = call_orig_syscall(SYS_wait4, id, (unsigned long)status, options,
                                  (unsigned long)usage, 0, 0);
    if (got <= 0 || !v->guest_view) return got;
    int done = WIFEXITED(*status) || WIFSIGNALED(*status);
    if (ng_tree_call(done ? NG_TREE_CHILD_REAP : NG_TREE_CHILD_NUMBER, got, &child)) return -1;
    return child.pid;
}

pid_t waitpid(pid_t id, int *status, int options) { return wait4(id, status, options, NULL); }
pid_t wait(int *status) { return wait4(-1, status, 0, NULL); }

int kill(pid_t id, int sig) {
    const struct ng_tree_reply *v = ng_current_view();
    if (!v) return -1;
    if (v->guest_view) {
        struct ng_tree_reply target;
        if (id <= 0) { errno = EPERM; return -1; }
        if (ng_tree_call(NG_TREE_GUEST_TARGET, id, &target)) return -1;
        id = target.native;
    }
    return call_orig_syscall(SYS_kill, id, sig, 0, 0, 0, 0);
}

/* A mapping editor is a sealed, empty descriptor. All changes are validated
 * and committed by the monitor. Unhandled writes fail in the kernel. */
struct ng_map_editor {
    int fd;
    ino_t ino;
    dev_t dev;
    uint64_t scope;
    pid_t opener;
};
static __thread struct ng_map_editor ng_editors[3];

static int ng_map_index(const char *path) {
    if (path && !strcmp(path, "/proc/self/uid_map")) return 0;
    if (path && !strcmp(path, "/proc/self/gid_map")) return 1;
    if (path && !strcmp(path, "/proc/self/setgroups")) return 2;
    return -1;
}

static int ng_map_access(const char *path, int mode) {
    int index = ng_map_index(path);
    if (index < 0) return -2;
    if (ng_fs_hidden()) return -1;
    const struct ng_tree_reply *v = ng_current_view();
    if (!v || (!v->user_scope && index != 2)) { errno = ENOENT; return -1; }
    if (mode & ~(R_OK | W_OK | X_OK)) { errno = EINVAL; return -1; }
    if ((mode & X_OK) || ((mode & W_OK) &&
        (!v->user_scope || (v->mapped & (index == 0 ? NG_MAPPED_UID : NG_MAPPED_GID))))) {
        errno = EACCES;
        return -1;
    }
    return 0;
}

static int ng_open_map(const char *path, int flags) {
    if (!path || (flags & O_ACCMODE) != O_WRONLY || (flags & (O_PATH | O_DIRECTORY))) return -2;
    int index = ng_map_index(path);
    if (index < 0) return -2;
    const struct ng_tree_reply *v = ng_current_view();
    if (!v || !v->user_scope) { errno = EPERM; return -1; }
    int fd = call_orig_syscall(SYS_memfd_create, (unsigned long)"ng-id-map",
                               MFD_ALLOW_SEALING | MFD_CLOEXEC, 0, 0, 0, 0);
    if (fd < 0) return -1;
    struct stat st;
    if (fcntl(fd, F_ADD_SEALS, F_SEAL_SEAL | F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_WRITE) ||
        call_orig_syscall(SYS_fstat, fd, (unsigned long)&st, 0, 0, 0, 0)) {
        int saved = errno;
        close(fd);
        errno = saved;
        return -1;
    }
    ng_editors[index] = (struct ng_map_editor){fd, st.st_ino, st.st_dev, v->user_scope, ng_native_pid()};
    return fd;
}

static int ng_parse_map(char *s, unsigned *id) {
    unsigned long values[3];
    for (int i = 0; i < 3; ++i) {
        while (*s == ' ' || *s == '\t') ++s;
        if (*s < '0' || *s > '9') return -1;
        values[i] = strtoul(s, &s, 10);
        if (values[i] >= UINT_MAX || (i < 2 && *s != ' ' && *s != '\t')) return -1;
    }
    if (*s || values[2] != 1 || values[0] != values[1]) return -1;
    *id = values[0];
    return 0;
}

static ssize_t ng_write_map(int fd, const void *buf, size_t count) {
    for (int index = 0; index < 3; ++index) {
        struct ng_map_editor *entry = &ng_editors[index];
        if (!entry->scope || entry->fd != fd) continue;
        struct stat st;
        if (call_orig_syscall(SYS_fstat, fd, (unsigned long)&st, 0, 0, 0, 0) ||
            st.st_dev != entry->dev || st.st_ino != entry->ino) {
            entry->scope = 0;
            continue;
        }
        const struct ng_tree_reply *v = ng_current_view();
        if (!v || v->user_scope != entry->scope || entry->opener != ng_native_pid()) {
            errno = EPERM;
            return -1;
        }
        char text[96];
        if (!count || count >= sizeof(text) || memchr(buf, 0, count)) { errno = EINVAL; return -1; }
        memcpy(text, buf, count);
        text[count - (text[count - 1] == '\n')] = 0;
        unsigned id = 0;
        if (index == 2 ? strcmp(text, "deny") : ng_parse_map(text, &id)) { errno = EINVAL; return -1; }
        enum ng_tree_op ops[] = {NG_TREE_MAP_UID, NG_TREE_MAP_GID, NG_TREE_DENY_GROUPS};
        struct ng_tree_reply reply;
        if (ng_tree_call(ops[index], (pid_t)id, &reply)) return -1;
        ng_forget_view();
        entry->scope = 0;
        return count;
    }
    return -2;
}

/* A directory stream backed by the supervisor's bounded snapshot, never a
 * host /proc handle. A real libc stream on the existing guest proc anchor
 * owns the local descriptor. Its fd cannot represent a thread directory. */
struct ng_task_stream {
    DIR *dir;
    pid_t owner;
    unsigned position;
    struct dirent current;
    struct ng_tree_tasks list;
};

enum { NG_TASK_STREAMS = 64 };
static struct ng_task_stream *ng_streams[NG_TASK_STREAMS];
static pthread_mutex_t ng_stream_lock = PTHREAD_MUTEX_INITIALIZER;
static unsigned ng_stream_count;

static struct ng_task_stream *ng_find_stream(DIR *dir, int remove) {
    if (!__atomic_load_n(&ng_stream_count, __ATOMIC_ACQUIRE)) return NULL;
    struct ng_task_stream *found = NULL;
    pthread_mutex_lock(&ng_stream_lock);
    for (unsigned i = 0; i < NG_TASK_STREAMS; ++i) {
        if (ng_streams[i] && ng_streams[i]->dir == dir) {
            found = ng_streams[i];
            if (remove) {
                ng_streams[i] = NULL;
                __atomic_sub_fetch(&ng_stream_count, 1, __ATOMIC_RELEASE);
            }
            break;
        }
    }
    pthread_mutex_unlock(&ng_stream_lock);
    return found;
}

static void ng_stream_prepare(void) { pthread_mutex_lock(&ng_stream_lock); }
static void ng_stream_resume(void) { pthread_mutex_unlock(&ng_stream_lock); }
__attribute__((constructor(106))) static void ng_stream_init(void) {
    pthread_atfork(ng_stream_prepare, ng_stream_resume, ng_stream_resume);
}

static int ng_task_dir_open(const char *name, DIR **out) {
    if (!name || strncmp(name, "/proc/", 6)) return 0;
    char *end;
    long pid = 0;
    if (!strncmp(name + 6, "self/", 5)) end = (char *)name + 10;
    else {
        if (name[6] < '1' || name[6] > '9') return 0;
        pid = strtol(name + 6, &end, 10);
        if (pid <= 0 || pid > INT_MAX) return 0;
    }
    if (strcmp(end, "/task") && strcmp(end, "/task/")) return 0;
    *out = NULL;
    if (ng_fs_hidden()) return 1;
    struct ng_task_stream *s = calloc(1, sizeof(*s));
    if (!s) return 1;
    s->owner = ng_native_pid();
    if (ng_tree_exchange(NG_TREE_TASK_LIST, pid, &s->list, sizeof(s->list))) {
        if (errno == ESRCH) errno = ENOENT;
        free(s);
        return 1;
    }
    if (s->list.count > NG_TASK_LIMIT) { free(s); errno = EPROTO; return 1; }
    int fd = ng_proc_root(O_CLOEXEC | O_DIRECTORY | O_RDONLY);
    if (fd < 0 || !(s->dir = fdopendir(fd))) {
        if (fd >= 0) { int error = errno; close(fd); errno = error; }
        free(s);
        return 1;
    }
    pthread_mutex_lock(&ng_stream_lock);
    for (unsigned i = 0; i < NG_TASK_STREAMS; i++) if (!ng_streams[i]) {
        ng_streams[i] = s;
        __atomic_add_fetch(&ng_stream_count, 1, __ATOMIC_RELEASE);
        *out = s->dir;
        break;
    }
    pthread_mutex_unlock(&ng_stream_lock);
    if (!*out) { closedir(s->dir); free(s); errno = EMFILE; }
    return 1;
}

static struct dirent *ng_next_task(struct ng_task_stream *s) {
    if (s->owner != ng_native_pid()) { errno = EACCES; return NULL; }
    if (s->position >= s->list.count) return NULL;
    unsigned index = s->position++;
    struct dirent *d = &s->current;
    d->d_ino = s->list.entries[index].inode;
    d->d_type = DT_DIR;
    d->d_off = s->position;
    int n = snprintf(d->d_name, sizeof(d->d_name), "%d", s->list.entries[index].tid);
    d->d_reclen = (offsetof(struct dirent, d_name) + n + 8u) & ~7u;
    return d;
}

int closedir(DIR *dir) {
    struct ng_task_stream *s = ng_find_stream(dir, 1);
    free(s);
    int (*next)(DIR *) = dlsym(RTLD_NEXT, "closedir");
    return next(dir);
}

int dirfd(DIR *dir) {
    if (ng_find_stream(dir, 0)) { errno = ENOTSUP; return -1; }
    int (*next)(DIR *) = dlsym(RTLD_NEXT, "dirfd");
    return next(dir);
}

void rewinddir(DIR *dir) {
    struct ng_task_stream *s = ng_find_stream(dir, 0);
    if (s) { s->position = 0; return; }
    void (*next)(DIR *) = dlsym(RTLD_NEXT, "rewinddir");
    next(dir);
}

long telldir(DIR *dir) {
    struct ng_task_stream *s = ng_find_stream(dir, 0);
    if (s) return s->position;
    long (*next)(DIR *) = dlsym(RTLD_NEXT, "telldir");
    return next(dir);
}

void seekdir(DIR *dir, long offset) {
    struct ng_task_stream *s = ng_find_stream(dir, 0);
    if (s) {
        if (offset >= 0 && (unsigned long)offset <= s->list.count) s->position = offset;
        else errno = EINVAL;
        return;
    }
    void (*next)(DIR *, long) = dlsym(RTLD_NEXT, "seekdir");
    next(dir, offset);
}

/* Only expose the actual immutable 1:1 mapping and the supervisor's
 * filtered live snapshot. Do not open host procfs on a lookup error. */
static int ng_scoped_proc(const char *path, struct ng_tree_status *out) {
    if (strncmp(path, "/proc/", 6)) return -2;
    const char *field = path + 6;
    long pid = 0;
    if (!strncmp(field, "self/", 5)) field += 5;
    else if (!strncmp(field, "thread-self/", 12)) field += 12;
    else {
        if (*field < '1' || *field > '9') return -2;
        char *end;
        pid = strtol(field, &end, 10);
        if (*end != '/' || pid <= 0 || pid > INT_MAX) return -2;
        field = end + 1;
    }
    enum ng_tree_op query = 0;
    long tid = 0;
    if (!strcmp(field, "status")) query = NG_TREE_GUEST_STATUS;
    else if (!strcmp(field, "statm")) query = NG_TREE_STATM;
    // stat 的进程快照只接受固定的 self 路径。不能借数字 PID 或线程别名查询。
    else if (!strcmp(path, "/proc/self/stat")) query = NG_TREE_SELF_STAT;
    else if (!strncmp(field, "task/", 5) && field[5] >= '1' && field[5] <= '9') {
        char *end;
        tid = strtol(field+5, &end, 10);
        if (tid > 0 && tid <= INT_MAX && !strcmp(end, "/comm")) query = NG_TREE_TASK_COMM;
    }
    if (query) {
        if (ng_tree_exchange_request(query, pid, out, sizeof(*out), -1, NULL, tid)) {
            if (errno == ESRCH) errno = ENOENT;
            return -1;
        }
        if (out->length > sizeof(out->text)) { errno = EPROTO; return -1; }
        return 0;
    }
    int group = !strcmp(field, "gid_map");
    int groups = !strcmp(field, "setgroups");
    if (!group && !groups && strcmp(field, "uid_map")) return -2;
    const struct ng_tree_reply *v = ng_current_view();
    if (!v || (!v->user_scope && !groups) || (pid && pid != getpid())) { errno = EACCES; return -1; }
    if (groups) {
        out->length = snprintf(out->text, sizeof(out->text), "%s\n",
                               (!v->user_scope || (v->mapped & NG_DENIED_GROUPS)) ? "deny" : "allow");
        return 0;
    }
    if (!(v->mapped & (group ? NG_MAPPED_GID : NG_MAPPED_UID))) {
        out->length = 0;
        return 0;
    }
    unsigned id = group ? v->gid : v->uid;
    out->length = snprintf(out->text, sizeof(out->text), "%u %u 1\n", id, id);
    return 0;
}
