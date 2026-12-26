/* Optional decoder endpoint for a scoped graphical lease. This is a Linux
 * userspace device, not a host kernel node. Only the launch owner can open
 * it. A child may use an instance explicitly passed by its application, but
 * gets no connection to the host service from the compatibility layer. */
#include <sys/mman.h>

static struct {
    pid_t opener;
    const char *name;
    int (*open)(const char *, int);
    int (*ioctl)(int, unsigned long, unsigned long);
    int (*map_fd)(int, off_t, size_t, int, int);
} ng_session_device;

__attribute__((constructor(107))) static void ng_register_device(void) {
    const char *enabled = getenv("NG_VIDEO_QUEUE");
    if (!ng_display_session || !enabled || strcmp(enabled, "1")) return;
    int saved = errno;
    const struct ng_tree_reply *self = ng_current_view();
    if (!self || self->user_scope || self->guest_view || ng_fs_hidden()) return;
    int owner = self->generation == 1;
    void *driver = dlopen("libng-devices.so.1", RTLD_NOW | RTLD_LOCAL);
    if (driver) {
        ng_session_device.ioctl = dlsym(driver, "ng_device_ioctl_v1");
        ng_session_device.map_fd = dlsym(driver, "ng_device_map_fd_v1");
        if (owner && ng_session_device.ioctl) {
            const char *name = dlsym(driver, "ng_device_name_v1");
            ng_session_device.open = dlsym(driver, "ng_device_open_v1");
            if (ng_session_device.open && name && *name && *name != '.' &&
                strlen(name) <= NAME_MAX && !strchr(name, '/')) {
                ng_session_device.name = name;
                ng_session_device.opener = ng_native_pid();
            }
        }
    }
    errno = saved;
}

/* A device provider may translate its own nonzero mmap cookie to a
 * short-lived file descriptor. The kernel still validates the mapping.
 * -2 means "unrelated", -1 is an error. No fd table survives a close. */
void *ng_session_mmap(void *, size_t, int, int, int, off_t) __asm__("mmap");
void *ng_session_mmap(void *address, size_t size, int prot, int flags, int fd, off_t offset) {
    int mapped = -2;
    if (fd >= 0 && offset > 0 && !(flags & MAP_ANONYMOUS) &&
        ng_session_device.map_fd && !ng_status_origin) {
        mapped = ng_session_device.map_fd(fd, offset, size, prot, flags);
        if (mapped == -1) return MAP_FAILED;
    }
    void *result = (void *)call_orig_syscall(SYS_mmap, (unsigned long)address, size, prot, flags,
                                            mapped >= 0 ? mapped : fd, mapped >= 0 ? 0 : offset);
    if (mapped >= 0) {
        int saved = errno;
        call_orig_syscall(SYS_close, mapped, 0, 0, 0, 0, 0);
        errno = saved;
    }
    return result;
}
/* NG currently supports Linux AArch64 with 64-bit off_t. */
_Static_assert(sizeof(off_t) == sizeof(off64_t), "mmap ABI");
void *ng_session_mmap64(void *, size_t, int, int, int, off64_t) __asm__("mmap64");
void *ng_session_mmap64(void *address, size_t size, int prot, int flags, int fd, off64_t offset) {
    return ng_session_mmap(address, size, prot, flags, fd, offset);
}

static int ng_device_owned(const char *path) {
    if (!ng_session_device.opener || !path || strncmp(path, "/dev", 4) ||
        (path[4] && path[4] != '/') || ng_status_origin ||
        ng_session_device.opener != ng_native_pid()) return -2;
    if (path[4] && path[5] && strcmp(path + 5, ng_session_device.name)) return -2;
    if (ng_fs_hidden()) return -1;
    const struct ng_tree_reply *self = ng_current_view();
    if (!self || self->user_scope || self->guest_view) { errno = EACCES; return -1; }
    return 0;
}

/* The entry in the directory, metadata and open all refer to the same
 * lease. In particular lstat reports the real socket, never a generated
 * character device, and disappears with the server. */
static int ng_device_lookup(const char *path, char storage[PATH_MAX], const char **host) {
    int state = ng_device_owned(path);
    if (state) return state;
    char name[NAME_MAX + 32];
    snprintf(name, sizeof(name), "/run/ng-display/v4l2%s", path + 4);
    const char *target = rewrite_path(name, storage, PATH_MAX);
    if (!target || target == name || !strcmp(target, name)) { errno = ENODEV; return -1; }
    *host = target;
    return 0;
}

static int ng_device_stat(const char *path, int flags, struct stat *out) {
    char storage[PATH_MAX];
    const char *host;
    int ret = ng_device_lookup(path, storage, &host);
    if (ret) return ret;
    return call_orig_syscall(SYS_newfstatat, AT_FDCWD, (unsigned long)host, (unsigned long)out,
                             flags | AT_SYMLINK_NOFOLLOW, 0, 0);
}

static int ng_device_open(const char *path, int flags) {
    int state = ng_device_owned(path);
    if (state) return state;
    if (path[4] && path[5]) return ng_session_device.open(path + 5, flags);
    if ((flags & O_ACCMODE) != O_RDONLY || flags & (O_TRUNC | O_CREAT)) {
        errno = EISDIR;
        return -1;
    }
    /* Never enumerate the host's /dev. The lease directory contains only
     * the bound, live stream endpoints of this graphical session. */
    char storage[PATH_MAX];
    const char *dir = rewrite_path("/run/ng-display/v4l2", storage, sizeof(storage));
    if (!dir || !strcmp(dir, "/run/ng-display/v4l2")) { errno = ENODEV; return -1; }
    return call_orig_syscall(SYS_openat, AT_FDCWD, (unsigned long)dir,
                             flags | O_DIRECTORY | O_NOFOLLOW, 0, 0, 0);
}

static int ng_device_opendir(const char *path, DIR **out) {
    if (!path || (strcmp(path, "/dev") && strcmp(path, "/dev/"))) return 0;
    int fd = ng_device_open(path, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (fd == -2) return 0;
    *out = fd < 0 ? NULL : fdopendir(fd);
    if (!*out && fd >= 0) { int e = errno; close(fd); errno = e; }
    return 1;
}
