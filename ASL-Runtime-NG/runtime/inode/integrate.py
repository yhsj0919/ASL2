# Build only in a disposable copy of the pinned NativeGuest tree.
from pathlib import Path
import re

main = Path("ddnatv-hook.c")
source = main.read_text().replace("#include <fcntl.h>", "#define openat2 glibc_openat2\n#include <fcntl.h>\n#undef openat2")
main.write_text(source.replace('#include "hook/files.c"', '#include "adapter.c"\n#include "hook/files.c"'))

# Internal inspection needs the real process metadata, including the target
# root and the executable mapping used to establish /proc/<pid>/exe.
setup = Path("hook/setup.c")
source = setup.read_text()
proc_open = "int fd = (int)syscall(SYS_openat, AT_FDCWD, path, O_RDONLY | O_CLOEXEC);"
if source.count(proc_open) != 1:
    raise ValueError("NativeGuest proc reader changed")
source = source.replace(proc_open, """int (*real_openat)(int, const char *, int, ...) =
        dlsym(RTLD_NEXT, "openat");
    if (!real_openat) return NULL;
    int fd = real_openat(AT_FDCWD, path, O_RDONLY | O_CLOEXEC);""")
anchor = "__attribute__((constructor(103))) static void init_ddnatv_hook_early"
source = source.replace(anchor, """static char *ng_private_preload;
static char *ng_private_libpath;
#ifdef NG_SCOPED_ABI
static char *ng_guest_library_dirs;
static char *ng_input_directory;
static void ng_release_dynamic_pin(void);
#endif

/* glibc opens locale data internally. Keep a directory reference
 * available without publishing the Android app's filesystem path. */
static void ng_set_locale_path(void) {
    const char *current = getenv("LOCPATH");
    if (current && current[0] && strcmp(current, "/usr/lib/locale")) {
        static const char prefix[] = "/proc/self/fd/";
        if (strncmp(current, prefix, sizeof(prefix) - 1)) return;
        const char *number = current + sizeof(prefix) - 1;
        size_t digits = strspn(number, "0123456789");
        if (!digits || strcmp(number + digits, "/.")) return;
    }
    char directory[PATH_MAX];
    int length = snprintf(directory, sizeof(directory), "%s/usr/lib/locale", g_ddnatv_root);
    if (length < 0 || (size_t)length >= sizeof(directory)) return;
    int (*real_open)(const char *, int, ...) = dlsym(RTLD_NEXT, "open");
    if (!real_open) return;
    int fd = real_open(directory, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (fd < 0) return;
    char location[48];
    snprintf(location, sizeof(location), "/proc/self/fd/%d/.", fd);
    if (setenv("LOCPATH", location, 1) < 0) close(fd);
}

static void ng_take_bootstrap_environment(void) {
#ifdef NG_SCOPED_ABI
    ng_release_dynamic_pin();
#endif
    if (!g_ddnatv_root_len) return;
    const char *preload = getenv("LD_PRELOAD"), *libpath = getenv("LD_LIBRARY_PATH");
    if (preload && (ng_private_preload = strdup(preload))) unsetenv("LD_PRELOAD");
    if (libpath && (ng_private_libpath = strdup(libpath))) unsetenv("LD_LIBRARY_PATH");
#ifdef NG_SCOPED_ABI
    /* A program may set LD_LIBRARY_PATH when launching its helpers. Publish
     * the component's guest aliases so it can preserve the normal Linux
     * search path. The private loader paths stay out of the live environment. */
    const char *guest_dirs = getenv("NG_GUEST_LIBRARY_DIRS");
    if (guest_dirs && *guest_dirs && (ng_guest_library_dirs = strdup(guest_dirs)))
        setenv("LD_LIBRARY_PATH", ng_guest_library_dirs, 1);
    unsetenv("NG_GUEST_LIBRARY_DIRS");
    const char *input = getenv("NG_INPUT_DIRECTORY");
    if (input && *input == '/' && strlen(input) < PATH_MAX)
        ng_input_directory = strdup(input);
    unsetenv("NG_INPUT_DIRECTORY");
#endif
    static const char *const private_keys[] = {
        "DDNATV_ROOT", "DDNATV_EXEC", "DDNATV_REAL_EXE", "DDNATV_BINDS",
        "DDNATV_LIBRARY_PATH", "DDNATV_PRELOAD", "DDNATV_LINK_ROOT", "DDNATV_HOSTNAME",
        "NG_TREE_META",
    };
    for (size_t i = 0; i < sizeof(private_keys) / sizeof(*private_keys); ++i) unsetenv(private_keys[i]);
    static const char *const path_keys[] = {
        "TMPDIR", "TZDIR", "LOCPATH", "GCONV_PATH", "SSL_CERT_FILE", "SSL_CERT_DIR", "CURL_CA_BUNDLE",
    };
    for (size_t i = 0; i < sizeof(path_keys) / sizeof(*path_keys); ++i) {
        const char *key = path_keys[i], *value = getenv(key);
        if (value && is_path_prefix(value, g_ddnatv_root, g_ddnatv_root_len)
                && value[g_ddnatv_root_len] == '/') setenv(key, value + g_ddnatv_root_len, 1);
    }
#ifndef NG_SCOPED_ABI
    ng_set_locale_path();
#endif
}

""" + anchor)
setup.write_text(source.replace("    compact_loader_args(argc, argv);",
    "    compact_loader_args(argc, argv);\n    ng_take_bootstrap_environment();", 1))

env = Path("hook/env.c")
source = env.read_text()
source = source.replace("if (hook) {", """if (!has_preload && ng_private_preload) {
        char *str = NULL;
        if (asprintf(&str, "LD_PRELOAD=%s", ng_private_preload) >= 0) new_env[dst++] = str;
    } else if (hook) {""", 1)
source = source.replace("    new_env[dst] = NULL;\n    return new_env;\n}\n\nstatic void free_modified_env",
    """#ifdef NG_SCOPED_ABI
    if (ng_tree_meta[0]) {
        char *str = NULL;
        if (asprintf(&str, "NG_TREE_META=%s", ng_tree_meta) >= 0) new_env[dst++] = str;
    }
    if (ng_guest_library_dirs) {
        char *str = NULL;
        if (asprintf(&str, "NG_GUEST_LIBRARY_DIRS=%s", ng_guest_library_dirs) >= 0)
            new_env[dst++] = str;
    }
    if (ng_input_directory) {
        char *str = NULL;
        if (asprintf(&str, "NG_INPUT_DIRECTORY=%s", ng_input_directory) >= 0)
            new_env[dst++] = str;
    }
#endif
    if (ng_private_libpath) {
        int present = 0;
        for (int i = 0; i < dst; ++i) if (!strncmp(new_env[i], "LD_LIBRARY_PATH=", 16)) present = 1;
        if (!present) {
            char *str = NULL;
            if (asprintf(&str, "LD_LIBRARY_PATH=%s", ng_private_libpath) >= 0) new_env[dst++] = str;
        }
    }
    new_env[dst] = NULL;
    return new_env;
}

static void free_modified_env""")
env.write_text(source.replace('snprintf(str, PATH_MAX + 16, "TMPDIR=%s/tmp", g_ddnatv_root);',
    'snprintf(str, PATH_MAX + 16, "TMPDIR=/tmp");'))

probe = Path("hook/exec_probe.c")
source = probe.read_text()
tail = '    append_rootfs_lib_dirs_missing_from(out_buf, out_size, used, used > 0, out_buf);'
assert source.count(tail) == 1
source = source.replace(tail, tail + r"""
#ifdef NG_SCOPED_ABI
    /* ld.so opens dependencies without calling libc open(). In a GUI
     * process the application can resolve a guest library name through
     * its own file broker. Retain that spelling for the read-only driver
     * in addition to the initial loader's private search directories.
     * Never turn arbitrary values from a child environment into host paths. */
    const char *driver = "/opt/ng-graphics/lib";
    if (ng_display_session && ng_guest_library_dirs &&
        lib_dir_list_has(ng_guest_library_dirs, driver, strlen(driver)))
        append_lib_dir(out_buf, out_size, strlen(out_buf), driver, strlen(driver));
#endif
""")
probe.write_text(source.replace('caller_ld = getenv("LD_LIBRARY_PATH");',
    'caller_ld = getenv("LD_LIBRARY_PATH");\n        if (!caller_ld) caller_ld = ng_private_libpath;'))

# Guest-facing readlink must use the same namespace as getcwd. NG callers
# that resolve backing objects use the original syscall instead.
paths = Path("hook/paths.c")
source = paths.read_text()
start = source.index("static int is_proc_fd_link(")
end = source.index("\n}", start) + len("\n}\n")
condition = "g_ddnatv_root_len > 0 && !is_proc_fd_link(linkpath)"
if source.count(condition) != 1:
    raise ValueError("NativeGuest FD readlink condition changed")
paths.write_text((source[:start] + source[end:]).replace(condition, "g_ddnatv_root_len > 0"))

def inject(file, name, body):
    path = Path("hook", file + ".c")
    source = path.read_text()
    match = re.search(r"^(?:int |ssize_t |DIR \*|FILE \*|char \*)" + name + r"\([^)]*\) \{", source, re.M)
    if not match:
        raise ValueError(name)
    path.write_text(source[:match.end()] + "\n    " + body + "\n" + source[match.end():])

# glibc's internal temporary-file creator bypasses the public open hook.
# Use the regular exclusive-create path to preserve guest ownership on rename.
for fn in ("mkstemp", "mkostemp", "mkstemps", "mkostemps"):
    suffix = "suffixlen" if fn.endswith("s") else "0"
    extra = "flags" if fn.startswith("mko") else "0"
    inject("files", fn, f"""char guest_dir[PATH_MAX];
    if (geteuid() && ng_host(AT_FDCWD, template, guest_dir))
        return ng_temp_entry(template, {suffix}, {extra}, 0);""")

# As with mkstemp, glibc's internal mkdir does not go through the public
# API. An untracked 0700 directory would belong to guest root.
inject("files", "mkdtemp", """char guest_dir[PATH_MAX];
    if (template && geteuid() && ng_host(AT_FDCWD, template, guest_dir))
        return ng_temp_entry(template, 0, 0, 1) == 0 ? template : NULL;""")

inject("files", "opendir", """#ifdef NG_SCOPED_ABI
    DIR *task_stream;
    if (!ng_status_origin && ng_task_dir_open(name, &task_stream)) return task_stream;
    if (ng_device_opendir(name, &task_stream)) return task_stream;
#endif
""")
inject("files", "write", """#ifdef NG_SCOPED_ABI
    ssize_t mapped = ng_write_map(fd, buf, count);
    if (mapped != -2) return mapped;
#endif
""")
inject("files", "openat2", """#ifdef NG_SCOPED_ABI
    int ns = ng_ns_type_at(dirfd, pathname);
    if (ns != -2) {
        if (ns < 0) return -1;
        if (!how) { errno = EFAULT; return -1; }
        if (usize != sizeof(*how)) { errno = usize < sizeof(*how) ? EINVAL : E2BIG; return -1; }
        if (how->resolve) { errno = EOPNOTSUPP; return -1; }
        if (how->mode || how->flags > INT_MAX) { errno = EINVAL; return -1; }
        return ng_ns_open(ns, (int)how->flags);
    }
#endif
""")
for name in ["open", "openat"]:
    directory = "dirfd" if name == "openat" else "AT_FDCWD"
    inject("files", name, f"""#ifdef NG_SCOPED_ABI
    int device = ng_device_open(pathname, flags);
    if (device != -2) return device;
#endif
    """ + f"int proc = ng_open_proc_view({directory}, pathname, flags);\n    "
        "if (proc != -2) return proc;\n    " + f"if (ng_search({directory}, pathname, 0)) return -1;\n    " +
        "char guest[32]; if ((flags & O_NOFOLLOW ? ng_reference : ng_follow)(" + directory + """, pathname, guest)) pathname = guest;
    if (ng_path(pathname)) {
        mode_t mode = 0;
        if (flags & O_CREAT) {
            va_list ap;
            va_start(ap, flags);
            mode = va_arg(ap, mode_t);
            va_end(ap);
        }
        return ng_guest_open(pathname, flags, mode);
    }
    if ((geteuid() || (flags & O_CREAT)) && !(flags & O_PATH)) {
        int access_mode = (flags & O_ACCMODE) == O_RDONLY ? R_OK :
                (flags & O_ACCMODE) == O_RDWR ? R_OK | W_OK : W_OK;
        if (flags & O_TRUNC) access_mode |= W_OK;
        if (flags & O_CREAT) {
            char hostbuf[PATH_MAX];
            const char *host = ng_host(""" + directory + """, pathname, hostbuf);
            struct stat existing;
            if (host && ng_host_call(SYS_newfstatat, """ + directory + """, host, &existing, AT_SYMLINK_NOFOLLOW, 0)
                    && errno == ENOENT) {
                va_list args;
                va_start(args, flags);
                mode_t mode = va_arg(args, mode_t);
                va_end(args);
                struct ng_acl acl;
                int n=ng_parent_acl(""" + directory + """,host,&acl);
                if(n<0) return -1;
                if(n || geteuid()) {
                    NG_WRITE();
                    return ng_create_user(""" + directory + """, pathname, flags, mode,&acl,n);
                }
            }
        }
        if (ng_native_access(""" + directory + """, pathname, access_mode)) return -1;
    }""")
for name, args in [("stat", "AT_FDCWD, pathname, 0"), ("lstat", "AT_FDCWD, pathname, AT_SYMLINK_NOFOLLOW"),
                   ("fstatat", "dirfd, pathname, flags"), ("fstat", "fd, NULL, AT_EMPTY_PATH")]:
    inject("files", name, f"int ng_result = ng_stat_target({args}, statbuf); if (ng_result) return ng_result < 0 ? -1 : 0;")
    if name in ("stat", "fstatat", "lstat"):
        inject("files", name, f"""#ifdef NG_SCOPED_ABI
    if (!ng_status_origin) {{
        int proc = ng_proc_task_stat({args}, statbuf);
        if (proc != -2) return proc;
    }}
#endif
""")
# A managed file has no native pathname at its guest name. Ask the kernel
# about the filesystem of the pinned inode, including the arm64 *64 aliases.
for name in ("statfs", "statvfs"):
    inject("fileops", name, f"""char guest[32];
    if (ng_path(path) || ng_follow(AT_FDCWD, path, guest)) {{
        if (ng_search(AT_FDCWD, path, 0)) return -1;
        char pin[64];
        struct stat st;
        int fd = ng_pin_object(ng_path(path) ? path : guest, pin, &st);
        if (fd < 0) return -1;
        return ng_finish(fd, f{name}(fd, buf));
    }}""")
# ARM64 glibc retains the versioned stat entry points. They must see the
# same guest inode as stat/fstat, including O_NOFOLLOW and AT_EMPTY_PATH.
# Delegate unknown ABI versions and non-NG files to the original libc.
fileops = Path("hook/fileops.c")
source = fileops.read_text()
alias = r'".globl stat64\n"'
assert source.count(alias) == 1
fileops.write_text(source.replace(alias,
    r'".globl fstat64\n"     ".set fstat64, fstat\n"' + "\n    " + alias))
for stem, args in (("__fxstatat", "dirfd, pathname, flags"),
                   ("__xstat", "AT_FDCWD, pathname, 0"),
                   ("__lxstat", "AT_FDCWD, pathname, AT_SYMLINK_NOFOLLOW"),
                   ("__fxstat", "fd, NULL, AT_EMPTY_PATH")):
    for suffix in ("", "64"):
        proc = "" if stem == "__fxstat" else f"""
#ifdef NG_SCOPED_ABI
    if (!ng_status_origin && ver == 0) {{
        int proc = ng_proc_task_stat({args}, (struct stat *)statbuf);
        if (proc != -2) return proc;
    }}
#endif
"""
        inject("files", stem + suffix, f"""_Static_assert(sizeof(*statbuf) == sizeof(struct stat), "arm64 stat ABI");
    {proc}
    if (ver == 0) {{
        int result = ng_stat_target({args}, (struct stat *)statbuf);
        if (result) return result < 0 ? -1 : 0;
    }}
""")
inject("files", "statx", """#ifdef NG_SCOPED_ABI
    int ns = ng_ns_statx(dirfd, pathname, flags, mask, statxbuf);
    if (ns != -2) return ns;
#endif
    struct stat st;
    int ng_result = ng_stat_target(dirfd, pathname, flags, &st);
    if (ng_result < 0) return -1;
    if (ng_result > 0) {
        memset(statxbuf, 0, sizeof(*statxbuf));
        statxbuf->stx_mask = STATX_BASIC_STATS;
        statxbuf->stx_mode = st.st_mode;
        statxbuf->stx_uid = st.st_uid;
        statxbuf->stx_gid = st.st_gid;
        statxbuf->stx_ino = st.st_ino;
        statxbuf->stx_size = st.st_size;
        statxbuf->stx_nlink = st.st_nlink;
        statxbuf->stx_blocks = st.st_blocks;
        statxbuf->stx_blksize = st.st_blksize;
        statxbuf->stx_dev_major = major(st.st_dev);
        statxbuf->stx_dev_minor = minor(st.st_dev);
        statxbuf->stx_atime = (struct statx_timestamp){st.st_atim.tv_sec, st.st_atim.tv_nsec};
        statxbuf->stx_mtime = (struct statx_timestamp){st.st_mtim.tv_sec, st.st_mtim.tv_nsec};
        statxbuf->stx_ctime = (struct statx_timestamp){st.st_ctim.tv_sec, st.st_ctim.tv_nsec};
        return 0;
    }""")
inject("fileops", "utimensat", """char guest[32];
    if (pathname && *pathname && !(flags & ~(AT_SYMLINK_NOFOLLOW | AT_EMPTY_PATH)) &&
        (ng_path(pathname) ||
         (flags & AT_SYMLINK_NOFOLLOW ? ng_reference : ng_follow)(dirfd, pathname, guest))) {
        const char *object = ng_path(pathname) ? pathname : guest;
        if (ng_search(dirfd, pathname, 0)) return -1;
        struct stat st;
        char pin[64];
        int fd = ng_pin_object(object, pin, &st);
        if (fd < 0) return -1;
        int now = !times || (times[0].tv_nsec == UTIME_NOW && times[1].tv_nsec == UTIME_NOW);
        int omitted = times && times[0].tv_nsec == UTIME_OMIT && times[1].tv_nsec == UTIME_OMIT;
        if (geteuid() && geteuid() != st.st_uid && !omitted) {
            if (!now) { errno = EPERM; return ng_finish(fd, -1); }
            if (ng_fd_permit(fd, pin, &st, W_OK)) return ng_finish(fd, -1);
        }
        return ng_finish(fd, ng_host_call(SYS_utimensat, fd, "", times, AT_EMPTY_PATH, 0));
    }""")
for name, flags in [("lutimes", "AT_SYMLINK_NOFOLLOW"), ("utimes", "0")]:
    inject("fileops", name, f"""char guest[32];
    if (ng_path(filename) ||
        ({flags} ? ng_reference : ng_follow)(AT_FDCWD, filename, guest)) {{
        if (!times) return utimensat(AT_FDCWD, filename, NULL, {flags});
        struct timespec converted[2];
        for (int i = 0; i < 2; ++i) {{
            if (times[i].tv_usec < 0 || times[i].tv_usec >= 1000000) {{
                errno = EINVAL;
                return -1;
            }}
            converted[i] = (struct timespec){{times[i].tv_sec, times[i].tv_usec * 1000}};
        }}
        return utimensat(AT_FDCWD, filename, converted, {flags});
    }}""")
for name in ["chown", "lchown", "fchownat"]:
    directory = "dirfd" if name == "fchownat" else "AT_FDCWD"
    inject("privileged", name, f"""if (ng_path(pathname)) return ng_guest_owner(pathname, owner, group);
    char guest[32];
    if (geteuid()) {{ errno = EPERM; return -1; }}
    NG_WRITE();
    struct stat dst;
    int dfd=ng_directory({directory},pathname,AT_SYMLINK_NOFOLLOW,&dst);
    if (dfd==-1) return -1;
    if (dfd>=0) {{
        struct ng_owner ids={{owner==(uid_t)-1?dst.st_uid:owner,group==(gid_t)-1?dst.st_gid:group}};
        return ng_finish(dfd,fsetxattr(dfd,owner_key,&ids,sizeof(ids),0));
    }}
    if ((owner == 0 || owner == (uid_t)-1) && (group == 0 || group == (gid_t)-1) &&
        !ng_reference({directory}, pathname, guest)) {{
        char physical[PATH_MAX];
        const char *host = ng_host({directory}, pathname, physical);
        if (host && !ng_host_call(SYS_newfstatat, {directory}, host, &dst, AT_SYMLINK_NOFOLLOW, 0) &&
            S_ISREG(dst.st_mode)) return 0;
    }}
    int promoted = ng_promote({directory}, pathname, guest);
    if (promoted < 0) return -1;
    if (promoted) return ng_guest_owner(guest, owner, group);""")
# A hash is not an entitlement to unlink a second name. When the original
# is absent, remove a verified socket instead and return its own result.
source = fileops.read_text()
blind_unlink = "unlink_mapped_unix_socket(target);"
assert source.count(blind_unlink) == 2
fileops.write_text(source.replace(blind_unlink, ""))
for name in ["unlink", "unlinkat"]:
    directory = "dirfd" if name == "unlinkat" else "AT_FDCWD"
    remove_file = "!flags" if name == "unlinkat" else "1"
    inject("fileops", name, f"""if (ng_path(pathname)) return ng_guest_remove(pathname);
    char guest[32];
    NG_WRITE();
    if (ng_search({directory}, pathname, 1)) return -1;
    if (ng_reference({directory}, pathname, guest)) return ng_root_unlink({directory}, pathname, guest);
    if ({remove_file}) {{
        int socket_result = ng_dynamic_socket({directory}, pathname, NG_SOCK_UNLINK, NULL);
        if (socket_result) return socket_result < 0 ? -1 : 0;
    }}""")
inject("fileops", "linkat", """if (ng_path(oldpath) || ng_path(newpath)) return ng_guest_link(oldpath, newpath);
    NG_WRITE();
    if (ng_parent_write(newdirfd, newpath)) return -1;
    /* AT_SYMLINK_FOLLOW applies to guest symlinks. A private NG
     * reference already denotes a regular file, never follow it as a
     * host-relative symlink. Leave other flags and real links intact. */
    if (flags == AT_SYMLINK_FOLLOW) {
        char reference[32];
        if (ng_reference(olddirfd, oldpath, reference))
            return ng_root_link(olddirfd, oldpath, newdirfd, newpath);
    }
    if (!flags) {
        char from[PATH_MAX], to[PATH_MAX], guest[32];
        if (ng_host(olddirfd, oldpath, from) && ng_host(newdirfd, newpath, to) &&
            (geteuid() || !getenv("NG_NATIVE_PACKAGE_LINKS") ||
             ng_reference(olddirfd, oldpath, guest)))
            return ng_root_link(olddirfd, oldpath, newdirfd, newpath);
    }""")
for name in ["chmod", "fchmodat", "faccessat"]:
    directory = "AT_FDCWD" if name == "chmod" else "dirfd"
    check = ("if (ng_native_access(dirfd, pathname, mode)) return -1;" if name == "faccessat"
             else """struct stat ds;
    int dfd=ng_directory(""" + directory + """,pathname,0,&ds);
    if (dfd==-1) return -1;
    if (dfd>=0) {
        if (geteuid() && geteuid()!=ds.st_uid) { errno=EPERM; return ng_finish(dfd,-1); }
        return ng_finish(dfd,fsetxattr(dfd,mode_key,&mode,sizeof(mode),0));
    }
    if (geteuid()) {
        struct stat current;
        if (!fstatat(""" + directory + """, pathname, &current, 0) && (current.st_mode & 07777) == mode) return 0;
        errno = EPERM; return -1;
    }""")
    inject("fileops", name, f"""if (ng_search({directory}, pathname, 0)) return -1;
    char guest[32];
    if (ng_follow({directory}, pathname, guest)) pathname = guest;
    if (ng_path(pathname)) return """ + ("access(pathname, mode);" if name == "faccessat" else "ng_guest_mode(pathname, mode);") + "\n    " + check)
inject("fileops", "access", """if (ng_search(AT_FDCWD, pathname, 0)) return -1;
    char guest[32];
    if (ng_follow(AT_FDCWD, pathname, guest)) pathname = guest;
    if (ng_path(pathname)) return ng_guest_access(pathname, mode);
    if (ng_native_access(AT_FDCWD, pathname, mode)) return -1;""")

for name in ("access", "faccessat"):
    directory, flags = ("AT_FDCWD", "0") if name == "access" else ("dirfd", "flags")
    inject("fileops", name, f"""#ifdef NG_SCOPED_ABI
    if (!ng_status_origin) {{
        char device_path[PATH_MAX];
        const char *node;
        int lease = ng_device_lookup(pathname, device_path, &node);
        if (lease == -1) return -1;
        if (!lease) return call_orig_syscall(SYS_faccessat2, AT_FDCWD, (unsigned long)node,
                                             mode, {flags}, 0, 0);
        int proc = ng_ns_access({directory}, pathname, mode, {flags});
        if (proc != -2) return proc;
        proc = ng_map_access(pathname, mode);
        if (proc != -2) return proc;
    }}
#endif
""")
# Record the actual result returned by the scoped descriptor lookup.
inject("fileops", "access", """#ifdef NG_SCOPED_ABI
    if (pathname && !strncmp(pathname, "/proc/self/ns/", 14)) {
        int found = faccessat(AT_FDCWD, pathname, mode, 0);
        int saved = errno;
        int type = !strcmp(pathname + 14, "user") ? CLONE_NEWUSER :
                   !strcmp(pathname + 14, "pid") ? CLONE_NEWPID :
                   !strcmp(pathname + 14, "net") ? CLONE_NEWNET : 0;
        struct ng_tree_reply log;
        errno = found ? saved : 0;
        ng_tree_call(NG_TREE_NS_OBSERVED, type, &log);
        errno = saved;
        return found;
    }
#endif
""")
inject("fileops", "realpath", """init_ddnatv_hook();
    if (ng_search(AT_FDCWD, path, 0)) return NULL;
    char guest[32];
    if (ng_reference(AT_FDCWD, path, guest)) {
        struct stat metadata;
        if (ng_guest_stat(guest, &metadata)) return NULL;
        char parent[PATH_MAX];
        const char *name = strrchr(path, '/');
        if (!name) {
            strcpy(parent, ".");
            name = path;
        } else {
            size_t length = name == path ? 1 : (size_t)(name - path);
            if (length >= sizeof(parent)) { errno = ENAMETOOLONG; return NULL; }
            memcpy(parent, path, length);
            parent[length] = 0;
            name++;
        }
        char canonical[PATH_MAX];
        char *directory = canonicalize_file_name(parent);
        if (!directory) return NULL;
        int written = snprintf(canonical, sizeof(canonical), "%s%s%s", directory,
                               strcmp(directory, "/") == 0 ? "" : "/", name);
        free(directory);
        if (written < 0 || (size_t)written >= sizeof(canonical)) {
            errno = ENAMETOOLONG;
            return NULL;
        }
        if (!resolved_path) return strdup(canonical);
        return strcpy(resolved_path, canonical);
    }""")

for name in ["rename", "renameat", "renameat2"]:
    src, dst = ("AT_FDCWD", "AT_FDCWD") if name == "rename" else ("olddirfd", "newdirfd")
    flags = "flags" if name == "renameat2" else "0"
    inject("fileops", name, f"""NG_WRITE();
    if (ng_search({src}, oldpath, 1) || ng_search({dst}, newpath, 1)) return -1;
    int replaced = ng_replace({src}, oldpath, {dst}, newpath, {flags});
    if (replaced <= 0) return replaced;""")
for name in ["readlink", "readlinkat"]:
    directory = "dirfd" if name == "readlinkat" else "AT_FDCWD"
    inject("fileops", name, f"""#ifdef NG_SCOPED_ABI
    ssize_t ns = ng_ns_readlink({directory}, pathname, buf, bufsiz);
    if (ns != -2) return ns;
#endif
    char guest[32];
    if (ng_reference({directory}, pathname, guest)) {{ errno = EINVAL; return -1; }}
    ssize_t root_length = ng_proc_root_link(pathname, buf, bufsiz);
    if (root_length != -2) return root_length;""")

fileops = Path("hook/fileops.c")
source = fileops.read_text()
link_result = "return copy_readlink_result(buf, bufsiz, out, postprocess_readlink(pathname, out, ret, outsiz));"
if source.count(link_result) != 2:
    raise ValueError("NativeGuest readlink return changed")
fileops.write_text(source.replace(link_result, """ret = postprocess_readlink(pathname, out, ret, outsiz);
    ret = ng_display_inode_name(out, ret, outsiz);
    return copy_readlink_result(buf, bufsiz, out, ret);"""))

identity = Path("hook/identity.c")
source = identity.read_text()
for name in ["getuid", "geteuid", "getgid", "getegid"]:
    key = "ng_initial_uid" if "uid" in name else "ng_initial_gid"
    source = source.replace(name + "(void) { return 0; }",
        name + '(void) { return ' + key + '; }')
source = re.sub(r'int getgroups\(int size, gid_t list\[\]\) \{.*?\n\}',
                'int getgroups(int size, gid_t list[]) { return ng_groups(size, list, 0, 0); }', source, flags=re.S)
source = source.replace('(void)size; (void)list; return 0;', 'return ng_setgroups(size, list);')
start = source.index('uid_t getuid(void)')
end = source.index('int getgroups(', start)
source = source[:start] + """#ifdef NG_SCOPED_ABI
uid_t getuid(void) { return ng_mapped_id(0); }
uid_t geteuid(void) { return ng_mapped_id(0); }
gid_t getgid(void) { return ng_mapped_id(1); }
gid_t getegid(void) { return ng_mapped_id(1); }
int setuid(uid_t id) { return ng_same_ids(0, id, id, id); }
int seteuid(uid_t id) { return setuid(id); }
int setgid(gid_t id) { return ng_same_ids(1, id, id, id); }
int setegid(gid_t id) { return setgid(id); }
int setreuid(uid_t r, uid_t e) { return ng_same_ids(0, r, e, -1); }
int setregid(gid_t r, gid_t e) { return ng_same_ids(1, r, e, -1); }
int setresuid(uid_t r, uid_t e, uid_t s) { return ng_same_ids(0, r, e, s); }
int setresgid(gid_t r, gid_t e, gid_t s) { return ng_same_ids(1, r, e, s); }
#else
// Bash supplies its own getenv(), which has no shell variables yet when
// it initializes the current user. Read the launch identity before main.
static uid_t ng_initial_uid;
static gid_t ng_initial_gid;
__attribute__((constructor(101))) static void ng_read_launch_identity(int argc, char **argv, char **envp) {
    (void)argc; (void)argv;
    int saved = errno;
    for (char **p = envp; p && *p; ++p) {
        if (strncmp(*p, "NG_UID=", 7) && strncmp(*p, "NG_GID=", 7)) continue;
        const char *v = *p + 7;
        char *end;
        errno = 0;
        unsigned long id = strtoul(v, &end, 10);
        if (errno || end == v || *end || id >= UINT32_MAX) id = 65534;
        if ((*p)[3] == 'U') ng_initial_uid = id;
        else ng_initial_gid = id;
    }
    errno = saved;
}
// Bash 5.3 uses the libc entry points rather than getuid() or syscall().
// Preserve kernel errors, then supply the same identity as the other hooks.
int getresuid(uid_t *r, uid_t *e, uid_t *s) {
    int ret = call_orig_syscall(SYS_getresuid, (long)r, (long)e, (long)s, 0, 0, 0);
    if (!ret) *r = *e = *s = getuid();
    return ret;
}
int getresgid(gid_t *r, gid_t *e, gid_t *s) {
    int ret = call_orig_syscall(SYS_getresgid, (long)r, (long)e, (long)s, 0, 0, 0);
    if (!ret) *r = *e = *s = getgid();
    return ret;
}
""" + source[start:end] + "#endif\n" + source[end:]
for name in ('setgroups', 'initgroups'):
    index = source.index('{', source.index('int ' + name + '(')) + 1
    source = source[:index] + '\n#ifdef NG_SCOPED_ABI\n    errno = EPERM; return -1;\n#endif\n' + source[index:]
identity.write_text(source)

# Keep the syscall wrapper consistent with the libc guest identity wrappers.
privileged = Path("hook/privileged.c")
source = privileged.read_text()
# The package installer has emulated privilege APIs. Never report a
# successful capability change or chroot from those in a restricted tree.
start = source.index("int capget(void *hdrp, void *datap) {")
end = source.index("int prctl(int option, ...) {", start)
source = source[:start] + """#ifdef NG_SCOPED_ABI
int capget(void *h, void *d) { return ng_caps(h, d, 0); }
int capset(void *h, const void *d) { return ng_caps(h, (void *)d, 1); }
#else
""" + source[start:end] + "#endif\n" + source[end:]
source = source.replace("int chroot(const char *path) { (void)path; return 0; }",
    """#ifdef NG_SCOPED_ABI
int chroot(const char *path) { return ng_proc_chroot(path); }
#else
int chroot(const char *path) { (void)path; return 0; }
#endif""")
# A guest can add restrictions to its own process. Never report a successful
# restriction (or an absence of existing filters) without asking the kernel.
start = source.index("    // PR_SET_NO_NEW_PRIVS = 38")
end = source.index("    // PR_SET_SPECULATION_CTRL", start)
source = source[:start] + """    if (option == PR_SET_NO_NEW_PRIVS || option == PR_GET_NO_NEW_PRIVS ||
        option == PR_SET_SECCOMP || option == PR_GET_SECCOMP)
        return (int)ng_host_call(SYS_prctl, option, arg2, arg3, arg4, arg5);

""" + source[end:]

# Both the libc wrappers and syscall() enter these functions. Holding a
# reference does not grant authority to join the referenced domain.
start = source.index("int seccomp(unsigned int operation, unsigned int flags, void *args) {")
end = source.index("int setns(int fd, int nstype) {", start)
source = source[:start] + """int seccomp(unsigned int operation, unsigned int flags, void *args) {
    return (int)ng_host_call(SYS_seccomp, operation, flags, args, 0, 0);
}

int unshare(int flags) {
#ifdef NG_SCOPED_ABI
    return ng_domain_unshare(flags);
#else
    const int namespaces = CLONE_NEWUSER | CLONE_NEWNS | CLONE_NEWPID | CLONE_NEWNET;
    if (!flags || (flags & ~namespaces)) {
        errno = ENOSYS;
        return -1;
    }
    return (int)ng_host_call(SYS_unshare, flags, 0, 0, 0, 0);
#endif
}

""" + source[end:]
anchor = "int setns(int fd, int nstype) {"
assert source.count(anchor) == 1
source = source.replace(anchor, anchor + """
#ifdef NG_SCOPED_ABI
    errno = EPERM;
    return -1;
#endif""")
anchor = "    if (number == __NR_readlinkat) {"
assert source.count(anchor) == 1
source = source.replace(anchor, """#ifdef NG_SCOPED_ABI
    if (number == SYS_capget || number == SYS_capset)
        return ng_caps((void *)arg1, (void *)arg2, number == SYS_capset);
    if (number == SYS_ioctl) {
        int result = ng_guest_ioctl((int)arg1, arg2, arg3);
        if (result != -2) return result;
    }
#endif
""" + anchor)

for name in ("getuid", "geteuid", "getgid", "getegid"):
    for suffix in ("", "32"):
        old = f"if (number == __NR_{name}{suffix}) return 0;"
        if source.count(old) != 1:
            raise ValueError(f"NativeGuest identity syscall changed: {name}{suffix}")
        source = source.replace(old, f"if (number == __NR_{name}{suffix}) return {name}();")
source = source.replace("if (rc == 0) *real = *effective = *saved = 0;",
    """if (rc == 0) {
        int group = number == __NR_getresgid;
#if defined(__NR_getresgid32)
        group |= number == __NR_getresgid32;
#endif
        *real = *effective = *saved = group ? getgid() : getuid();
    }""")
for name, args in (("setuid", "arg1"), ("setgid", "arg1"), ("setreuid", "arg1, arg2"),
                   ("setregid", "arg1, arg2"), ("setresuid", "arg1, arg2, arg3"),
                   ("setresgid", "arg1, arg2, arg3"), ("setgroups", "arg1, (const gid_t *)arg2")):
    for suffix in ("", "32"):
        old = f"if (number == __NR_{name}{suffix}) return 0;"
        assert source.count(old) == 1
        source = source.replace(old, f"""#ifdef NG_SCOPED_ABI
    if (number == __NR_{name}{suffix}) return {name}({args});
#else
    {old}
#endif""")
privileged.write_text(source)

inject("fileops", "chdir", """#ifdef NG_SCOPED_ABI
    if (path && path[0] == '/' && !path[1] && ng_fs_op(NG_FS_STATE, 0, 0) > 0)
        return ng_fs_op(NG_FS_CHDIR_ROOT, 0, 0);
#endif
""")
inject("fileops", "getcwd", """#ifdef NG_SCOPED_ABI
    if (ng_fs_op(NG_FS_STATE, 0, 0) == 2) {
        if (!size && buf) { errno = EINVAL; return NULL; }
        if (size && size < 2) { errno = ERANGE; return NULL; }
        if (!buf) buf = malloc(size ? size : 2);
        if (buf) memcpy(buf, "/", 2);
        return buf;
    }
#endif
""")

sockets = Path("hook/sockets.c")
source = sockets.read_text()
bind_unix = "return orig_bind ? orig_bind(sockfd, (struct sockaddr *)&mod_sun, sizeof(mod_sun)) : -1;"
assert source.count(bind_unix) == 1
source = source.replace(bind_unix, "return ng_socket_bind(orig_bind, sockfd, guest, &mod_sun);")
rewrite = "            rewrite_unix_socket_path(path, mod_sun.sun_path, sizeof(mod_sun.sun_path));"
assert source.count(rewrite) == 1
source = source.replace(rewrite, """            if (path[0]=='/' &&
                ng_dynamic_socket(AT_FDCWD, path, NG_SOCK_CONNECT, NULL)<0) return -1;
""" + rewrite)
peer_start = source.index("static void present_peer_as_root(struct ucred *cred) {")
peer_body = source.index("{", peer_start) + 1
source = source[:peer_body] + """
#ifndef NG_SCOPED_ABI
    // In an unscoped single-account session the Android uid is shared
    // across spaces. Only translate peers in this private kernel session.
    const char *anchor = getenv("NG_UNIX_SESSION");
    if (anchor || getuid() != 0) {
        int saved = errno;
        char *end = NULL;
        long sid = anchor ? strtol(anchor, &end, 10) : -1;
        if (sid > 1 && !*end && cred->pid > 0 &&
            cred->uid == (uid_t)call_orig_syscall(DDNATV_NR_REAL_GETUID, 0, 0, 0, 0, 0, 0) &&
            cred->gid == (gid_t)call_orig_syscall(DDNATV_NR_REAL_GETGID, 0, 0, 0, 0, 0, 0) &&
            getsid(0) == sid && getsid(cred->pid) == sid) {
            cred->uid = getuid();
            cred->gid = getgid();
        }
        errno = saved;
        return;
    }
#endif
""" + source[peer_body:]
assert source.count("cred.pid = getpid();") == 1
sockets.write_text(source.replace("cred.pid = getpid();", """#ifdef NG_SCOPED_ABI
        cred.pid = ng_native_pid();
#else
        cred.pid = getpid();
#endif"""))

inject("files", "fopen", """char guest[32];
    if (pathname && mode[0] == 'r' && !strchr(mode, '+')) {
        int proc = ng_open_proc_view(AT_FDCWD, pathname, O_RDONLY | (strchr(mode, 'e') ? O_CLOEXEC : 0));
        if (proc == -1) return NULL;
        if (proc >= 0) {
            FILE *stream = fdopen(proc, mode);
            if (!stream) ng_finish(proc, -1);
            return stream;
        }
    }
    if (geteuid() || ng_path(pathname) || ng_follow(AT_FDCWD, pathname, guest)) {
        int flags = ng_stdio_flags(mode);
        if (flags < 0) return NULL;
        int fd = open(pathname, flags, 0666);
        if (fd < 0) return NULL;
        FILE *stream = fdopen(fd, mode);
        if (!stream) ng_finish(fd, -1);
        return stream;
    }""")
inject("files", "freopen", """char guest[32];
    if (pathname && (geteuid() || ng_path(pathname) || ng_follow(AT_FDCWD, pathname, guest))) {
        int flags = ng_stdio_flags(mode);
        if (flags < 0) return NULL;
        int fd = open(pathname, flags, 0666);
        if (fd < 0) return NULL;
        char proc[64];
        snprintf(proc, sizeof(proc), "/proc/self/fd/%d", fd);
        FILE *(*next)(const char *, const char *, FILE *) = dlsym(RTLD_NEXT, "freopen");
        FILE *result = next(proc, mode, stream);
        ng_finish(fd, 0);
        return result;
    }""")
inject("fileops", "fchmod", """struct stat st;
#ifdef NG_SCOPED_ABI
    /* Never retry with stripped mode bits or suppress kernel errors in
     * supervised programs. The package installer uses a separate ABI. */
    if (fd < 0) return call_orig_syscall(SYS_fchmod, fd, mode, 0, 0, 0, 0);
#endif
    int object = ng_fd_stat(fd, &st);
    if (object < 0) return -1;
    if (object) {
#ifdef NG_SCOPED_ABI
        /* A copy may reapply the exact permissions of the new file.
         * Only delegate unchanged, unprivileged modes to the kernel.
         * Never synthesize success or write metadata around a filter. */
        struct stat physical;
        if (S_ISREG(st.st_mode) && st.st_uid == geteuid() &&
                !(mode & 07000) && !((mode ^ st.st_mode) & 07777)) {
            if (call_orig_syscall(SYS_fstat, fd, (long)&physical, 0, 0, 0, 0)) return -1;
            if (physical.st_ino == st.st_ino && physical.st_dev == st.st_dev &&
                    !((mode ^ physical.st_mode) & 07777))
                return call_orig_syscall(SYS_fchmod, fd, mode, 0, 0, 0, 0);
        }
        errno = EPERM;
        return -1;
#endif
        if (geteuid() && geteuid() != st.st_uid) { errno = EPERM; return -1; }
        mode &= 07777;
        return fsetxattr(fd, mode_key, &mode, sizeof(mode), 0);
    }
#ifdef NG_SCOPED_ABI
    return call_orig_syscall(SYS_fchmod, fd, mode, 0, 0, 0, 0);
#endif
""")
inject("privileged", "fchown", """if (geteuid()) { errno = EPERM; return -1; }
    struct stat st;
    int object = ng_fd_stat(fd, &st);
    if (object < 0) return -1;
    if (object) {
        struct ng_owner ids = {owner == (uid_t)-1 ? st.st_uid : owner,
                               group == (gid_t)-1 ? st.st_gid : group};
        return fsetxattr(fd, owner_key, &ids, sizeof(ids), 0);
    }""")

for prefix in ["","l","f"]:
    for op, action in enumerate(["get","set","remove"]):
        target = "ng_acl_op(fd" if prefix=="f" else "ng_acl_path(path"
        args = ["value,size,0","(void*)value,size,flags","NULL,0,0"][op]
        inject("fileops",prefix+action+"xattr",f'if (!strcmp(name,"system.posix_acl_access")) return {target},0,{op},{args}); if (!strcmp(name,"system.posix_acl_default")) return {target},1,{op},{args});')

for name, directory in [("mkdir","AT_FDCWD"),("mkdirat","dirfd")]:
    inject("fileops",name,f"int inherited=ng_mkdir_inherit({directory},pathname,mode); if(inherited<=0) return inherited;")

# Keep internal host fstat separate from guest libc syscall(SYS_fstat).
priv = Path("hook/privileged.c")
source = priv.read_text()
anchor = "    if (g_initialized) {\n#ifdef __NR_openat"
assert source.count(anchor) == 1
priv.write_text(source.replace(anchor, """    if (g_initialized) {
#ifdef __NR_fstat
        if (number == __NR_fstat && arg2) return fstat((int)arg1,(struct stat *)arg2);
#endif
#ifdef __NR_newfstatat
        if (number == __NR_newfstatat && arg3)
            return fstatat((int)arg1,(const char *)arg2,(struct stat *)arg3,(int)arg4);
#endif
#ifdef __NR_openat"""))

exec_file = Path("hook/exec.c")
exec_root = r"""
/* A framework can pass an absolute path based on Android's application
 * directory even after the guest root was canonicalized by realpath.
 * Only fold the owner-user alias of this exact root, before ELF probing. */
static const char *ng_exec_path(const char *path, char *buf, size_t size) {
    const char *p = rewrite_path(path, buf, size);
    static const char app[] = "/data/user/0/";
    static const char canonical[] = "/data/data/";
    const size_t a = sizeof(app)-1, c = sizeof(canonical)-1;
    if (!p || strncmp(p,app,a) || g_ddnatv_root_len <= c ||
        strncmp(g_ddnatv_root,canonical,c)) return p;
    size_t n = g_ddnatv_root_len-c;
    char alias[PATH_MAX];
    if (a+n >= sizeof(alias) || strncmp(p+a,g_ddnatv_root+c,n) ||
        p[a+n] != '/' || strstr(p+a+n,"/..")) return p;
    memcpy(alias,p,a+n);
    alias[a+n]=0;
    struct stat x,y;
    if (ng_host_call(SYS_newfstatat,AT_FDCWD,alias,&x,0,0) ||
        ng_host_call(SYS_newfstatat,AT_FDCWD,g_ddnatv_root,&y,0,0) ||
        !S_ISDIR(x.st_mode) || x.st_dev!=y.st_dev || x.st_ino!=y.st_ino) return p;
    size_t bytes = strlen(p+a)+1;
    if (c+bytes > size) return p;
    memmove(buf+c,p+a,bytes);
    memcpy(buf,canonical,c);
    return buf;
}
"""
source = exec_file.read_text().replace("const char *static_elf = NULL;", "const char *static_elf = NULL; int ng_arm64=0;").replace(
    "if (probe.is_elf && !probe.is_dynamic) static_elf = elf_target;",
    "if (probe.is_elf && !probe.is_dynamic) { static_elf = elf_target; ng_arm64=probe.e_machine==EM_AARCH64; }")
# The archived launcher treated this package trigger as a successful no-op.
# Qt needs the distribution's generated globs and MIME inheritance data.
for name in ("f_base", "prog_name"):
    skipped = f'        strcmp({name}, "update-mime-database") == 0 ||\n'
    assert source.count(skipped) == 1
    source = source.replace(skipped, "")
anchor = "    if (static_elf) prepare_static_program(static_elf);"
# Use a private listener for Linux Go ELFs. Keep the upstream Android
# interpreter handling separate and never instrument Linux Go files in place.
go_exec = "static int ddnatv_execve(const char *filename, char *const argv[], char *const envp[], int depth) {"
assert source.count(go_exec) == 1
source = source.replace(go_exec, '#include "../go-guest.c"\n' + exec_root + go_exec)
for arg in ("filename", "path"):
    target = f"const char *target = rewrite_path({arg}, buf, sizeof(buf));"
    assert source.count(target) == 1
    source = source.replace(target, target.replace("rewrite_path", "ng_exec_path"))
go_prepare = "if (probe.is_dynamic) prepare_static_program_ex(elf_target, 1);"
assert source.count(go_prepare) == 1
source = source.replace(go_prepare, "if (probe.is_dynamic && probe.android_interp) prepare_static_program_ex(elf_target, 1);")
go_launch = "                char **new_argv = build_ldso_argv(ld_so, hook_so, ld_lib_path, elf_target, exec_prog_name(target), argv);"
assert source.count(go_launch)==1
exec_mode = "                ensure_exec_bit(elf_target, probe.mode);"
assert source.count(exec_mode)==1
source=source.replace(exec_mode, """#ifdef NG_SCOPED_ABI
                int ng_linux = !probe.android_interp && probe.e_machine==EM_AARCH64;
                int ng_go = ng_linux && ng_dynamic_go(elf_target);
                /* probe.mode comes from the private object (0600). It must
                 * never cause chmod of the guest's executable. */
                char ng_pin[64];
                struct stat ng_meta;
                int ng_program = ng_linux && !ng_go ?
                        ng_pin_dynamic_program(elf_target,ng_pin,&ng_meta) : -2;
                if (ng_program==-1) return -1;
                if (ng_program==-2)
#endif
""" + exec_mode)
source=source.replace(go_launch, """#ifdef NG_SCOPED_ABI
                if (ng_program>=0)
                    return ng_exec_dynamic_pin(orig_execve,ld_so,hook_so,ld_lib_path,elf_target,
                                               exec_prog_name(target),argv,envp,ng_program,ng_pin,&ng_meta);
                if (ng_go)
#else
                if (!probe.android_interp && probe.e_machine==EM_AARCH64 && (ng_dynamic_go(elf_target) || ng_managed_elf(elf_target)))
#endif
                    return ng_go_exec(orig_execve, ld_so, elf_target, ld_lib_path, argv, envp);
""" + go_launch)
source = source.replace("        prepare_static_program_ex(elf_target, 1); // a Go program",
                        "        if (probe.android_interp) prepare_static_program_ex(elf_target, 1); // a Go program")
index = source.index("    return pid;", source.index("pid_t pid = orig_fork();"))
source = source[:index] + "#ifdef NG_SCOPED_ABI\n    return ng_child_result(pid);\n#endif\n" + source[index:]
assert source.count(anchor)==1
exec_file.write_text('#include "../static-ng.c"\n'+source.replace(anchor, """    if (static_elf && !ng_arm64) prepare_static_program(static_elf);
    if (static_elf && ng_arm64 && !in_exec_rehearsal() && !is_ld_linux(static_elf)) {
        int error;
        int managed=ng_managed_elf(static_elf);
        int copy=ng_static_loader_copy(static_elf,managed);
        if(managed && copy<0) { if(!errno) errno=EACCES;return -1; }
        char copy_path[64];
        const char *executable=target;
        if (copy>=0) {
            snprintf(copy_path,sizeof(copy_path),"/proc/%ld/fd/%d",(long)getpid(),copy);
            executable=copy_path;
        }
        char **via=loader_argv(executable,argv,&error);
        if (error) { if(copy>=0) close(copy); errno=error; return -1; }
        char **env=prepare_ddnatv_env(envp,target,NULL);
        if (ng_static_start(executable,copy,ng_dynamic_go(static_elf)?static_elf:NULL)) {
            int saved=errno;
            if(copy>=0) close(copy);
            free(via);
            free_modified_env(env,envp);
            errno=saved;
            return -1;
        }
        if (env) {
            size_t output=0;
            for (size_t i=0; env[i]; ++i) {
                if (strncmp(env[i],"DDNATV_",7) && strncmp(env[i],"LD_PRELOAD=",11)
                        && strncmp(env[i],"LD_LIBRARY_PATH=",16)) env[output++]=env[i];
            }
            env[output]=NULL;
        }
        orig_execve(via?g_exec_loader:executable,via?via:argv,env);
        _exit(errno==ENOENT?127:126);
    }"""))
