# Build only in a disposable copy of the pinned NativeGuest tree.
from pathlib import Path
import re

main = Path("ddnatv-hook.c")
source = main.read_text().replace("#include <fcntl.h>", "#define openat2 glibc_openat2\n#include <fcntl.h>\n#undef openat2")
# Keep the hook's own C11 parsing calls loadable on pre-2.38 glibc.
# This affects only our translation unit, never the guest's headers.
source = """#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <features.h>
#undef __GLIBC_USE_C23_STRTOL
#define __GLIBC_USE_C23_STRTOL 0
""" + source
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
static char *ng_tun_launch;
static char *ng_archive_dir;
static void ng_release_dynamic_pin(void);
#ifdef NG_SCOPED_ABI
static char *ng_guest_library_dirs;
static char *ng_input_directory;
#endif

/* glibc 的内部 open 不经过客体路径钩子。locale 和 iconv 模块均需在
 * exec 后重新绑定，不能把 Android 私有路径写进客体环境，也不能复用
 * 父进程已因 CLOEXEC 关闭的描述符编号。保留应用主动指定的其他路径。 */
static int ng_libc_directory_ref(const char *current) {
    static const char prefix[] = "/proc/self/fd/";
    // 只接管整串由 NG 创建的引用，普通路径或用户自己的搜索列表原样保留。
    while (current && !strncmp(current, prefix, sizeof(prefix) - 1)) {
        const char *number = current + sizeof(prefix) - 1;
        size_t digits = strspn(number, "0123456789");
        if (!digits || strncmp(number + digits, "/.", 2)) return 0;
        current = number + digits + 2;
        if (!*current) return 1;
        if (*current++ != ':') return 0;
    }
    return 0;
}
static void ng_libc_directory(const char *key, const char *const *candidates, const char *archive) {
    // 和启动环境交接一样，Bash 尚未初始化自己的变量表，必须操作 libc 的环境。
    char *(*read_env)(const char *) = getenv;
    int (*write_env)(const char *, const char *, int) = setenv;
    int (*remove_env)(const char *) = unsetenv;
#ifdef __GLIBC__
    read_env = dlsym(RTLD_NEXT, "getenv");
    write_env = dlsym(RTLD_NEXT, "setenv");
    remove_env = dlsym(RTLD_NEXT, "unsetenv");
    if (!read_env || !write_env || !remove_env) return;
#endif
    const char *current = read_env(key);
    if (ng_libc_directory_ref(current)) remove_env(key);
    else if (current && *current) {
        const char *const *p = candidates;
        while (*p && strcmp(current, *p)) ++p;
        if (!*p) return;
    }
    int (*real_open)(const char *, int, ...) = dlsym(RTLD_NEXT, "open");
    if (!real_open) return;
    int fd = -1;
    for (; *candidates; ++candidates) {
        char directory[PATH_MAX];
        int length = snprintf(directory, sizeof(directory), "%s%s", g_ddnatv_root, *candidates);
        if (length < 0 || (size_t)length >= sizeof(directory)) continue;
        fd = real_open(directory, O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
        if (fd >= 0) break;
    }
    // glibc 设置 LOCPATH 后跳过 locale-archive。先查本机目录型条目，
    // 再查 NG 从该空间归档生成的只读目录。两者都在 exec 时重新打开。
    int extra = archive ? real_open(archive, O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW) : -1;
    // Android 同一目录在 Context 和 /proc 中可分别以 /data/user 与
    // /data/data 开头。只用刚打开的目录 FD 核实内核拼写，不按包名或前缀猜测。
    // 保持 O_NOFOLLOW 在路径归一化之前，以免跟随被替换的末级链接。
    if (extra >= 0 && archive == ng_archive_dir) {
        char proc[64], actual[PATH_MAX];
        ssize_t (*raw_link)(const char *, char *, size_t) = dlsym(RTLD_NEXT, "readlink");
        snprintf(proc, sizeof(proc), "/proc/self/fd/%d", extra);
        ssize_t got = raw_link ? raw_link(proc, actual, sizeof(actual)) : -1;
        if (got > 0 && (size_t)got < sizeof(actual) && actual[0] == '/') {
            actual[got] = 0;
            if (strcmp(actual, archive)) {
                char *resolved = strdup(actual);
                if (resolved) { free(ng_archive_dir); ng_archive_dir = resolved; }
            }
        }
    }
    if (fd < 0 && extra < 0) return;
    char location[96];
    if (fd >= 0 && extra >= 0)
        snprintf(location, sizeof(location), "/proc/self/fd/%d/.:/proc/self/fd/%d/.", fd, extra);
    else snprintf(location, sizeof(location), "/proc/self/fd/%d/.", fd >= 0 ? fd : extra);
    if (write_env(key, location, 1) < 0) {
        if (fd >= 0) close(fd);
        if (extra >= 0) close(extra);
    }
}
static void ng_set_locale_path(void) {
    static const char *const locale[] = {"/usr/lib/locale", NULL};
    ng_libc_directory("LOCPATH", locale, ng_archive_dir);
#ifdef __GLIBC__
    static const char *const modules[] = {
        "/usr/lib/aarch64-linux-gnu/gconv", "/usr/lib64/gconv", "/usr/lib/gconv", NULL
    };
    ng_libc_directory("GCONV_PATH", modules, NULL);
#endif
}

/* A desktop file, launcher or its child may select a software GL driver
 * between execs. Mesa still tries Zink if either inherited selector pins
 * it. Drop only defaults supplied by this graphical session, never a
 * different driver selected by the client. Vulkan and decoding are
 * independent of this GL request. Do not interpose libc getenv/setenv. */
static void ng_respect_software_gl(void) {
    const char *fallback = getenv("NG_DEFAULT_GALLIUM");
    if (!fallback || strcmp(fallback, "zink")) return;
    const char *soft = getenv("LIBGL_ALWAYS_SOFTWARE");
    const char *g = getenv("GALLIUM_DRIVER");
    const char *m = getenv("MESA_LOADER_DRIVER_OVERRIDE");
    if ((soft && (!strcmp(soft, "1") || !strcasecmp(soft, "true") ||
                 !strcasecmp(soft, "yes") || !strcasecmp(soft, "on"))) ||
        (g && (!strcmp(g, "llvmpipe") || !strcmp(g, "softpipe"))) ||
        (m && (!strcmp(m, "swrast") || !strcmp(m, "kms_swrast")))) {
        if (g && !strcmp(g, "zink")) unsetenv("GALLIUM_DRIVER");
        if (m && !strcmp(m, "zink")) unsetenv("MESA_LOADER_DRIVER_OVERRIDE");
        unsetenv("NG_DEFAULT_GALLIUM");
        unsetenv("NG_HELPER_GALLIUM_AUTO");
    }
}

static void ng_take_bootstrap_environment(void) {
    ng_respect_software_gl();
    ng_release_dynamic_pin();
    if (!g_ddnatv_root_len) return;
#ifdef __GLIBC__
    /* EXEC-ENVP: 主程序可以导出自己的环境函数（例如部分 shell）。
     * 构造阶段它的变量表尚未建立，此时 unsetenv 可能没有任何效果。
     * 仅交接启动环境时使用 libc 的实现，不拦截程序运行中的环境操作。 */
    char *(*read_env)(const char *) = dlsym(RTLD_NEXT, "getenv");
    int (*write_env)(const char *, const char *, int) = dlsym(RTLD_NEXT, "setenv");
    int (*remove_env)(const char *) = dlsym(RTLD_NEXT, "unsetenv");
    if (!read_env || !write_env || !remove_env) _exit(125);
#define getenv read_env
#define setenv write_env
#define unsetenv remove_env
#endif
    // sudo、env -i 和自行构造 envp 的服务会清空环境，但不会离开
    // 空间网络。与预加载库一起保留原端点，不能因 ENODEV 绕过策略路由。
    const char *tun = getenv("NG_TUN_AUTO");
    if (tun && !strncmp(tun,"ng-tun-",7) && strlen(tun)==79 &&
        !(ng_tun_launch = strdup(tun))) _exit(125);
    // 仅保存启动器的缓存路径。客体环境和后续 exec 均不得追加任意宿主目录。
#ifdef __GLIBC__
    const char *locale_dir = getenv("DDNATV_LOCALE_CACHE");
    if (locale_dir && locale_dir[0] == '/' && strlen(locale_dir) < PATH_MAX)
        ng_archive_dir = strdup(locale_dir);
#endif
    unsetenv("DDNATV_LOCALE_CACHE");
    /* 仅加载器启动阶段传递的默认值。客体 main 和子进程不继承此设置。 */
    if (getenv("DDNATV_ALLOC_BOOT")) {
        const char *conf = getenv("MALLOC_CONF");
        if (conf && !strcmp(conf, "background_thread:false")) unsetenv("MALLOC_CONF");
        unsetenv("DDNATV_ALLOC_BOOT");
    }
    const char *preload = getenv("LD_PRELOAD"), *libpath = getenv("LD_LIBRARY_PATH");
    /* EXEC-PRELOAD: 运行时加载链和程序显式传入的库必须分开保存。
     * 后者在子进程里仍是客体路径，清空环境后不得被私有链再次带入。 */
    const char *client = getenv("DDNATV_CLIENT_PRELOAD");
    if (preload) {
        const char *original = NULL;
#ifdef __GLIBC__
        if (client) {
            char *end = NULL;
            unsigned long skip = strtoul(client, &end, 10);
            if (end != client && *end == ':' && skip < strlen(preload) && preload[skip] == ':') {
                original = end + 1;
                preload += skip + 1;
            }
        }
#endif
        if (!(ng_private_preload = strdup(preload))) _exit(125);
        if (original) {
            if (setenv("LD_PRELOAD", original, 1) < 0) _exit(125);
        } else unsetenv("LD_PRELOAD");
    }
    unsetenv("DDNATV_CLIENT_PRELOAD");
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
        "NG_TREE_META", "NG_EUID", "NG_EGID",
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
#ifdef __GLIBC__
#undef getenv
#undef setenv
#undef unsetenv
#endif
}

""" + anchor)
setup.write_text(source.replace("    compact_loader_args(argc, argv);",
    "    compact_loader_args(argc, argv);\n    ng_take_bootstrap_environment();", 1))

net = Path("hook/net.c")
source = net.read_text()
anchor = "        int fallback = synthesize_fallback_addrinfo(node, service, hints, res);"
assert source.count(anchor) == 1
net.write_text(source.replace(anchor, """        /* 空间改名不修改发行版 hosts。保留 NSS 成功结果和数字查询；
         * 本机名未配置时使用回环地址，避免 sudo 将本机名送往外部 DNS。 */
        if (orig_getaddrinfo && g_hostname[0] && !strcasecmp(node, g_hostname) &&
            (ret == EAI_NONAME || ret == EAI_AGAIN)) {
            const char *local = mod_hints.ai_family == AF_INET6 ? "::1" : "127.0.1.1";
            int rc = orig_getaddrinfo(local, service, &mod_hints, res);
            if (!rc && (mod_hints.ai_flags & AI_CANONNAME) && *res) {
                char *name = strdup(g_hostname);
                if (!name) { freeaddrinfo(*res); *res = NULL; return EAI_MEMORY; }
                free((*res)->ai_canonname);
                (*res)->ai_canonname = name;
            }
            return rc;
        }
""" + anchor))

env = Path("hook/env.c")
source = env.read_text()
# Carry terminal credentials across exec even when the caller clears its
# environment. Children must not select their identity via NG_UID/NG_GID.
anchor = '    char **new_env = calloc(count + 25, sizeof(char *));'
assert source.count(anchor)==1
source = source.replace(anchor, anchor.replace('+ 25', '+ 39'))
anchor = "        if (has_preload && envp[i][0] == 'L'"
assert source.count(anchor)==1
source = source.replace(anchor, """#ifndef NG_SCOPED_ABI
        if (!strncmp(envp[i],"NG_UID=",7) || !strncmp(envp[i],"NG_GID=",7) ||
            !strncmp(envp[i],"NG_EUID=",8) || !strncmp(envp[i],"NG_EGID=",8) ||
            !strncmp(envp[i],"NG_GROUPS=",10)) continue;
#endif
""" + anchor)
# EXEC-PRELOAD: 构建工具等会显式设置 LD_PRELOAD。单独沿用上游的
# has_preload 分支会丢失 NG，导致下一次 exec 的绝对路径落到 Android。
# 客体库排在前面，以便按原本的客体路径检查文件，再通过 RTLD_NEXT
# 进入 NG。仅在调用方提供 LD_PRELOAD 时才需要查文件权限。
limit = "            if (used + mlen + 2 >= cap) break;"
assert source.count(limit) == 1
source = source.replace(limit, """
            /* Never lose the tail of a long guest library chain. */
            if (used + mlen + 2 >= cap) {
                size_t next = (used + mlen + 2) * 2;
                char *larger = realloc(out, next);
                if (!larger) { free(out); return NULL; }
                cap = next;
                out = larger;
            }
""")
before = source.index("        if (has_preload && envp[i][0] == 'L'")
source = source[:before] + """
        if (ng_tun_launch && !strncmp(envp[i], "NG_TUN_AUTO=", sizeof("NG_TUN_AUTO=")-1)) continue;
        if (!strncmp(envp[i], "DDNATV_CLIENT_PRELOAD=", 22) ||
            !strncmp(envp[i], "DDNATV_ALLOC_BOOT=", sizeof("DDNATV_ALLOC_BOOT=")-1) ||
            !strncmp(envp[i], "DDNATV_LOCALE_CACHE=", sizeof("DDNATV_LOCALE_CACHE=") - 1)) continue;
#ifdef __GLIBC__
        if (has_preload && ng_private_preload && !strncmp(envp[i], "LD_PRELOAD=", 11)) {
            if (!preload_value) continue;
            struct stat mode;
            char path[PATH_MAX];
            const char *target = real_exe
                ? guest_path_of_host_dir(real_exe, path, sizeof(path)) : NULL;
            if (!target) target = real_exe;
            /* 自行加载的 ELF 不一定得到内核的 AT_SECURE。身份不同、
             * 提权目标或不能确定目标属性时只允许 NG 自身的加载链。 */
            int allow = target && *preload_value && getuid() == geteuid() &&
                getgid() == getegid() && !stat(target, &mode) &&
                !(mode.st_mode & (S_ISUID | S_ISGID));
            char *mapped = allow ? map_preload_paths(preload_value) : NULL;
            if (allow && !mapped) _exit(125);
            char *line = NULL, *record = NULL;
            if (mapped && *mapped) {
                if (asprintf(&line, "LD_PRELOAD=%s:%s", mapped, ng_private_preload) < 0 ||
                    asprintf(&record, "DDNATV_CLIENT_PRELOAD=%zu:%s", strlen(mapped), preload_value) < 0)
                    _exit(125);
                new_env[dst++] = record;
            } else if (asprintf(&line, "LD_PRELOAD=%s", ng_private_preload) < 0) _exit(125);
            free(mapped);
            new_env[dst++] = line;
            preload_value = NULL;
            continue;
        }
#endif
""" + source[before:]
source = source.replace("if (hook) {", """if (!has_preload && ng_private_preload) {
        char *str = NULL;
        if (asprintf(&str, "LD_PRELOAD=%s", ng_private_preload) >= 0) new_env[dst++] = str;
    } else if (hook) {""", 1)
source = source.replace("    new_env[dst] = NULL;\n    return new_env;\n}\n\nstatic void free_modified_env",
    """    if (ng_tun_launch) {
        char *endpoint = NULL;
        if (asprintf(&endpoint, "NG_TUN_AUTO=%s", ng_tun_launch) < 0) _exit(125);
        new_env[dst++] = endpoint;
    }
#ifdef NG_SCOPED_ABI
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
#ifndef NG_SCOPED_ABI
    if (ng_terminal_groups) {
        char *groups=NULL;
        if (asprintf(&groups,"NG_GROUPS=%s",ng_terminal_groups)<0) _exit(125);
        new_env[dst++]=groups;
    }
    char *ids[4]={NULL,NULL,NULL,NULL};
    if(asprintf(&ids[0],"NG_UID=%u",getuid())<0 ||
       asprintf(&ids[1],"NG_GID=%u",getgid())<0 ||
       asprintf(&ids[2],"NG_EUID=%u",geteuid())<0 ||
       asprintf(&ids[3],"NG_EGID=%u",getegid())<0) _exit(125);
    for(int i=0;i<4;i++) new_env[dst++]=ids[i];
#endif
    if (ng_archive_dir) {
        char *str = NULL;
        if (asprintf(&str, "DDNATV_LOCALE_CACHE=%s", ng_archive_dir) >= 0)
            new_env[dst++] = str;
    }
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
# A guest may execute an ELF without permission to read its contents.
# Keep the private read descriptor inside the loader, never return it from open().
pos = source.index('static void probe_exec_file(')
source = source[:pos] + """
static int ng_probe_program(const char *path) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd >= 0 || errno != EACCES) return fd;
    char guest[PATH_MAX], ref[32], pin[64];
    struct stat st;
    const char *p = guest_path_of_host_dir(path,guest,sizeof(guest));
    if (!p || !ng_follow(AT_FDCWD,p,ref) || ng_search(AT_FDCWD,p,0)) return -1;
    int obj = ng_pin_object(ref,pin,&st);
    if (obj < 0) return -1;
    if (ng_fd_permit(obj,pin,&st,X_OK)) return ng_finish(obj,-1);
    fd = ng_host_call(SYS_openat,AT_FDCWD,pin,O_RDONLY|O_CLOEXEC,0,0);
    ng_finish(obj,fd);
    if (fd < 0) return -1;
    unsigned char magic[4];
    if (pread(fd,magic,4,0)!=4 || memcmp(magic,"\\177ELF",4)) {
        close(fd); errno=EACCES; return -1;
    }
    return fd;
}
""" + source[pos:].replace("int fd = open(path, O_RDONLY | O_CLOEXEC);", "int fd = ng_probe_program(path);", 1)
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
# NG-ELF：没有 RUNPATH 的程序仍可通过调用者的 LD_LIBRARY_PATH 解析
# DT_NEEDED。仅在调用者请求名字表时解析，保持原函数 0/1/2 的返回语义，
# 也不让常规 exec 的 runpath 探测多读一次字符串表。
no_dirs = "if (!has_strtab || (!has_runpath && !has_rpath)) return 0;"
read_dirs = "ssize_t len = pread(fd, out, outsz - 1, (off_t)(strtab_off + str_index));"
if source.count(no_dirs) != 1 or source.count(read_dirs) != 1:
    raise ValueError("NativeGuest ELF dependency parser changed")
source = source.replace(no_dirs, "if (!has_strtab || (!has_runpath && !has_rpath && !needed)) return 0;")
source = source.replace(read_dirs, "if (!has_runpath && !has_rpath) return 0;\n    " + read_dirs)
# GLIBC-ALLOC-BOOT：分配器在依赖库构造前就可能创建工作线程，早于
# NG 的线程 ABI 准备。只识别可执行文件实际声明的 jemalloc 依赖。
# 复用动态表扫描，最多读取一段字符串表，不为每个依赖重复发起 I/O。
if source.count("int *needed_count)") != 2 or source.count("p->runpath_is_rpath = 0;") != 1:
    raise ValueError("NativeGuest dynamic probe changed")
source = source.replace("int runpath_is_rpath;", "int jemalloc; int runpath_is_rpath;")
source = source.replace("p->runpath_is_rpath = 0;", "p->jemalloc = 0; p->runpath_is_rpath = 0;")
source = source.replace("int *needed_count)", "int *needed_count, int *jemalloc, int *has_soname)")
source = source.replace("needed, sizeof(needed), &count)", "needed, sizeof(needed), &count, NULL, NULL)")
tag = "if (tag == 5 /* DT_STRTAB */)"
assert source.count(tag) == 1
source = source.replace(tag, "if (tag == 14 /* DT_SONAME */ && has_soname) *has_soname = 1;\n            " + tag)
source = source.replace("size_t outsz) {\n    return elf_read_dynamic(",
                        "size_t outsz, int *jemalloc) {\n    return elf_read_dynamic(")
source = source.replace("out, outsz, NULL, 0, NULL);", "out, outsz, NULL, 0, NULL, jemalloc, NULL);")
source = source.replace("p->runpath, sizeof(p->runpath)) == 2;",
                        "p->runpath, sizeof(p->runpath), &p->jemalloc) == 2;")
source = source.replace("&& needed && nneeded <", "&& (needed || jemalloc) && nneeded <")
source = source.replace("!has_rpath && !needed)", "!has_rpath && !needed && !jemalloc)")
at = "    if (needed && needed_count && needed_size > 0) {"
assert source.count(at) == 1
source = source.replace(at, r"""
#if defined(__GLIBC__) && !defined(NG_SCOPED_ABI) && defined(__aarch64__)
    if (jemalloc && nneeded && strtab_off <= (1ULL << 32)) {
        static const char soname[] = "libjemalloc.so.2";
        uint64_t start = needed_at[0], last = start;
        for (int i=1; i<nneeded; i++) {
            if (start > needed_at[i]) start = needed_at[i];
            if (last < needed_at[i]) last = needed_at[i];
        }
        if (last <= (1ULL << 32) && last - start <= 4096 - sizeof(soname)) {
            char names[4096];
            size_t len = (size_t)(last - start) + sizeof(soname);
            if (pread(fd, names, len, (off_t)(strtab_off + start)) == (ssize_t)len)
                for (int i=0; i<nneeded; i++)
                    if (!memcmp(names+(needed_at[i]-start), soname, sizeof(soname))) {
                        *jemalloc = 1;
                        break;
                    }
        }
    }
#endif
""" + at)
probe.write_text(source.replace('caller_ld = getenv("LD_LIBRARY_PATH");',
    'caller_ld = getenv("LD_LIBRARY_PATH");\n        if (!caller_ld) caller_ld = ng_private_libpath;'))

# Guest-facing readlink must use the same namespace as getcwd. NG callers
# that resolve backing objects use the original syscall instead.
paths = Path("hook/paths.c")
source = paths.read_text()
root_map = "static const char *rewrite_path_in_root(const char *path, char *buffer, size_t bufsize) {"
assert source.count(root_map) == 1
source = source.replace(root_map, '#ifndef NG_SCOPED_ABI\n#include "../session-ipc.h"\n#endif\n' + root_map)
inside = "    // Already inside The native userland rootfs"
assert source.count(inside) == 1
source = source.replace(inside, """#ifndef NG_SCOPED_ABI
    if (ng_pipe_session.service[0] && ng_pipe_lock(&ng_pipe_session, path, g_ddnatv_root, buffer, bufsize))
        return buffer;
#endif
""" + inside)
# A split /usr has distinct PATH entries. A synthetic stat success in
# /usr/bin suppresses shell lookup of the real executable in /bin.
merge = "static int usrmerge_alt_path(const char *sub, char *alt, size_t altsz) {"
assert source.count(merge)==1
source = source.replace(merge, "static long call_orig_syscall(long,unsigned long,unsigned long,unsigned long,unsigned long,unsigned long,unsigned long);\n" + merge + """
    if (g_ddnatv_root_len) {
        const char *suffix = !strncmp(sub,"/usr/",5) ? sub+4 : sub;
        const char *dir = !strncmp(suffix,"/sbin/",6) ? "/sbin" : "/bin";
        char path[PATH_MAX];
        struct stat node;
        if (snprintf(path,sizeof(path),"%s%s",g_ddnatv_root,dir)<(int)sizeof(path)
            && !call_orig_syscall(SYS_newfstatat,AT_FDCWD,(long)path,(long)&node,AT_SYMLINK_NOFOLLOW,0,0)
            && S_ISDIR(node.st_mode)) return 0;
    }
""")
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

# NG-DL：ld.so 内部的 open 不经过 NG。解压或编译出来的插件、AOT 快照等
# 可能是托管 inode；仅在显式路径命中托管记录时解析。按名字搜索的库和
# 原版系统库沿用上游流程，不改变应用的加载参数，也不改动客体库文件。
# 放在翻译单元最后，区分 NG 自身的加载器定位与客体调用。
main.write_text(main.read_text() + '\n#include "dladdr-view.c"\n')
files = Path("hook/files.c")
source = files.read_text()
decl = "static int dlopen_preload_deps("
if source.count(decl) != 1:
    raise ValueError("NativeGuest dlopen preload declaration changed")
source = source.replace(decl, r"""
/* -2 表示上游负责，-1 表示已命中但无权读取或记录无效。动态加载只需
 * 文件可读，目录需要搜索权；普通 .so 不要求有可执行位。禁止在失败时
 * 退回重新打开原路径，以免绕过客体权限。 */
static int ng_loader_target_mode(const char *path, char resolved[PATH_MAX], int mode) {
    if (!path || !strchr(path, '/') || !g_ddnatv_root_len) return -2;
    const char *guest = get_rootfs_subpath(path);
    if (!guest) guest = path;
    char ref[32], pin[64];
    if (!ng_follow(AT_FDCWD, guest, ref)) return -2;
    if (ng_search(AT_FDCWD, guest, 0)) return -1;
    struct stat st;
    int fd = ng_pin_object(ref, pin, &st);
    if (fd < 0) return -1;
    if (ng_fd_permit(fd, pin, &st, mode)) return ng_finish(fd, -1);
    if ((mode & X_OK) && (st.st_mode & (S_ISUID | S_ISGID))) {
        errno = EACCES;
        return ng_finish(fd, -1);
    }

    /* 加载器按路径缓存已加载的库。直接传 /proc/self/fd/N 会在 N 被
     * 复用时得到上一次的句柄。使用不可随客体改名变化的对象 ID，并在
     * 加载返回时释放 O_PATH，避免长时间运行的应用不断积累描述符。 */
    static const char prefix[] = "/var/lib/ng-inode/objects/";
    long n = ng_host_call(SYS_readlinkat, AT_FDCWD, pin, resolved, PATH_MAX, 0);
    if (n < 0) return ng_finish(fd, -1);
    if (n >= PATH_MAX) { errno = ENAMETOOLONG; return ng_finish(fd, -1); }
    resolved[n] = 0;
    long start = n - 16 - (long)(sizeof(prefix) - 1);
    if (start < 0 || memcmp(resolved + start, prefix, sizeof(prefix) - 1) ||
        strspn(resolved + n - 16, "0123456789abcdef") != 16) {
        errno = ESTALE;
        return ng_finish(fd, -1);
    }
    return fd;
}
static int ng_loader_target(const char *path, char resolved[PATH_MAX]) {
    return ng_loader_target_mode(path, resolved, R_OK);
}
/* dlopen("libfoo.so") 不包含斜线。先保留加载器自身的命中，失败时
 * 只恢复 exec 时明确传入的客体目录，包括 ./lib。不能擅自把当前
 * 目录或宿主搜索路径加到列表，也不在身份切换时补查调用方目录。 */
static int ng_loader_bare(const char *name, char source[PATH_MAX], char dest[PATH_MAX]) {
    if (!ng_private_libpath || !name || !*name || strchr(name, '/') ||
        getuid()!=geteuid() || getgid()!=getegid()) return -2;
    for (const char *p=ng_private_libpath; *p;) {
        size_t len=strcspn(p, ":");
        const char *dir=p;
        p+=len;
        if (*p) p++;
        if (!len || len>=PATH_MAX || memchr(dir,'$',len))continue;
        if (snprintf(source,PATH_MAX,"%.*s/%s",(int)len,dir,name)>=PATH_MAX)continue;
        int fd=ng_loader_target(source,dest);
        if (fd!=-2) return fd;
    }
    return -2;
}
""" + decl)
source = source.replace(decl, "static void *ng_dlopen_named(const char *,const char *,int,void *(*)(const char *,int));\n" + decl, 1)
for rewrite in ("rewrite_path_follow", "rewrite_path"):
    line = f"const char *target = {rewrite}(filename, buf, sizeof(buf));"
    if source.count(line) != 1:
        raise ValueError("NativeGuest changed loader path handling")
    source = source.replace(line, f"""int pin = ng_loader_target(filename, buf);
    if (pin == -1) return NULL;
    const char *target = pin >= 0 ? buf : {rewrite}(filename, buf, sizeof(buf));""")
end = "return orig_dlmopen ? orig_dlmopen(lmid, target, flags) : NULL;"
retry = "if (dlopen_preload_deps(target, orig_dlopen, 0) > 0)"
if source.count(end) != 1 or source.count(retry) != 1:
    raise ValueError("NativeGuest changed dlopen return handling")
source = source.replace(end, "void *handle = orig_dlmopen ? orig_dlmopen(lmid, target, flags) : NULL;\n    return handle;")
for name in ("dlopen", "dlmopen"):
    start = source.index("void *" + name + "(")
    initial = source.index("    void *handle = ", start, source.index("\n}",start))
    after = source.index("\n", initial)
    call = "orig_dlopen(target, flags)" if name == "dlopen" else "orig_dlmopen(lmid, target, flags)"
    source = source[:after] + f"""
    char bare[PATH_MAX];
    if (!handle && pin == -2 && orig_{name} && !(flags & RTLD_NOLOAD) && !strchr(filename, '/')) {{
        pin=ng_loader_bare(filename,bare,buf);
        if (pin>=0) {{
            filename=bare;
            target=buf;
            handle={call};
        }}
    }}""" + source[after:]
    pos = source.index("    return handle;", start, source.index("\n}", start))
    source = source[:pos] + "    if (pin >= 0) ng_finish(pin, 0);\n" + source[pos:]

# 仅在加载失败后的上游依赖重试中，保留原目录作为 $ORIGIN。依赖本身
# 也可能是托管文件，按同样的规则确认权限和生命周期。
signature = "dlopen_preload_deps(const char *path, void *(*orig_dlopen)"
extended = "dlopen_preload_deps(const char *path, const char *origin, int object_fd, void *(*orig_dlopen)"
deps = probe.read_text()
read_elf = "int fd = (int)syscall(SYS_openat, AT_FDCWD, path, O_RDONLY | O_CLOEXEC);"
calls = """int probe_fd = (int)syscall(SYS_openat, AT_FDCWD, candidate, O_PATH | O_CLOEXEC);
                if (probe_fd >= 0) {
                    syscall(SYS_close, probe_fd);
                    dlopen_preload_deps(candidate, orig_dlopen, depth + 1);
                    if (orig_dlopen(candidate, RTLD_LAZY | RTLD_LOCAL)) loaded++;"""
if (source.count(signature) != 1 or deps.count(signature) != 1
        or deps.count(calls) != 1 or deps.count(read_elf) != 1
        or deps.count("0, runpath, path);") != 1):
    raise ValueError("NativeGuest changed dlopen dependency handling")
files.write_text(source.replace(signature, extended).replace(retry, r"""char location[PATH_MAX];
        const char *origin = pin < 0 ? target : rewrite_path_follow(filename, location, sizeof(location));
        if (pin >= 0 && filename[0] != '/') {
            long n = ng_host_call(SYS_readlinkat, AT_FDCWD, "/proc/self/cwd", location, sizeof(location), 0);
            origin = filename;
            if (n > 0 && (size_t)n + 1 + strlen(filename) < sizeof(location)) {
                location[n] = '/';
                strcpy(location + n + 1, filename);
                origin = location;
            }
        }
        if (dlopen_preload_deps(target, origin, pin, orig_dlopen, 0) > 0)"""))
deps = deps.replace(signature, extended).replace("0, runpath, path);", "0, runpath, origin);")
# 插件经路径打开并不代表它的间接依赖也带路径。只有原加载器失败、
# 当前对象已通过托管权限检查后，才按启动时的库目录重试裸文件名。
# RPATH 仍优先，缺省目录不加入当前目录，未命中则沿用 RUNPATH。
stop = "if (!kind || count == 0) return 0;"
loop = "        for (const char *p = dirs; *p;) {"
assert deps.count(stop)==1 and deps.count(loop)==1
deps = deps.replace(stop, """int search_env = object_fd >= 0 && kind != 2 && ng_private_libpath && *ng_private_libpath;
    if ((!kind && !search_env) || count == 0) return 0;""")
deps = deps.replace("if (used == 0) return 0;\n    int loaded = 0;",
                    "if (used == 0 && !search_env) return 0;\n    int loaded = 0;")
deps = deps.replace(loop, """        if (search_env) {
            char candidate[PATH_MAX], backing[PATH_MAX];
            int ref=ng_loader_bare(name,candidate,backing);
            if (ref == -1) continue;
            if (ref >= 0) {
                void *lib=ng_dlopen_named(name,backing,ref,orig_dlopen);
                if (!lib && dlopen_preload_deps(backing,candidate,ref,orig_dlopen,depth+1)>0)
                    lib=ng_dlopen_named(name,backing,ref,orig_dlopen);
                ng_finish(ref,0);
                if (lib) loaded++;
                continue;
            }
        }
""" + loop)
deps = deps.replace(read_elf, """/* 仅托管文件已通过搜索权和读取权检查，不能再把私有对象目录
     * 当成普通客体路径搜索。其他文件按上游的 syscall 规则读取。 */
    int fd;
    if (object_fd >= 0) {
        char link[64];
        snprintf(link, sizeof(link), "/proc/self/fd/%d", object_fd);
        fd = ng_host_call(SYS_openat, AT_FDCWD, link, O_RDONLY | O_CLOEXEC, 0, 0);
    } else fd = (int)syscall(SYS_openat, AT_FDCWD, path, O_RDONLY | O_CLOEXEC);""")
probe.write_text(deps.replace(calls, """char backing[PATH_MAX];
                int pin = ng_loader_target(candidate, backing);
                if (pin == -1) break;
                int probe_fd = pin >= 0 ? pin : (int)syscall(SYS_openat, AT_FDCWD, candidate, O_PATH | O_CLOEXEC);
                if (probe_fd >= 0) {
                    if (pin < 0) syscall(SYS_close, probe_fd);
                    const char *target = pin >= 0 ? backing : candidate;
                    dlopen_preload_deps(target, candidate, pin, orig_dlopen, depth + 1);
                    if (orig_dlopen(target, RTLD_LAZY | RTLD_LOCAL)) loaded++;
                    if (pin >= 0) ng_finish(pin, 0);"""))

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
    if (how && usize >= sizeof(*how) && (how->flags & O_TMPFILE) == O_TMPFILE &&
        (ng_search(dirfd, pathname, 0) || ng_tmpfile_check(dirfd, pathname, (int)how->flags)))
        return -1;
""")
for name in ["open", "openat"]:
    directory = "dirfd" if name == "openat" else "AT_FDCWD"
    inject("files", name, f"""#ifdef NG_SCOPED_ABI
    int device = ng_device_open(pathname, flags);
    if (device != -2) return device;
#endif
    """ + f"int proc = ng_open_proc_view({directory}, pathname, flags);\n    "
        "if (proc != -2) return proc;\n    " + f"if (ng_search({directory}, pathname, 0)) return -1;\n" +
        "#ifndef NG_SCOPED_ABI\n" +
        f"    if (flags & O_PATH) {{ int socket_fd=ng_socket_pathfd({directory},pathname,flags); if(socket_fd!=-2)return socket_fd; }}\n" +
        "#endif\n    " +
        f"if ((flags & O_TMPFILE) == O_TMPFILE && ng_tmpfile_check({directory}, pathname, flags)) return -1;\n    " +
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
# 老式解包工具仍调用秒级 utime，目录 FD 调用方也可能用 futimesat。
# 托管文件名在宿主上只是引用，直接传给 libc 会报 ENOENT。统一走上面的
# utimensat 校验属主并固定实际 inode，保留 NULL 表示当前时间的原语义。
inject("fileops", "utime", """char guest[32];
    if (ng_path(filename) || ng_follow(AT_FDCWD, filename, guest)) {
        if (!times) return utimensat(AT_FDCWD, filename, NULL, 0);
        struct timespec converted[2] = {{times->actime, 0}, {times->modtime, 0}};
        return utimensat(AT_FDCWD, filename, converted, 0);
    }""")
for name, flags in [("lutimes", "AT_SYMLINK_NOFOLLOW"), ("utimes", "0"), ("futimesat", "0")]:
    directory, path = ("dirfd", "pathname") if name == "futimesat" else ("AT_FDCWD", "filename")
    # Linux futimesat(fd, NULL, ...) 允许直接修改 fd，继续交给原处理路径。
    guard = "pathname && " if name == "futimesat" else ""
    inject("fileops", name, f"""char guest[32];
    if ({guard}(ng_path({path}) ||
        ({flags} ? ng_reference : ng_follow)({directory}, {path}, guest))) {{
        if (!times) return utimensat({directory}, {path}, NULL, {flags});
        struct timespec converted[2];
        for (int i = 0; i < 2; ++i) {{
            if (times[i].tv_usec < 0 || times[i].tv_usec >= 1000000) {{
                errno = EINVAL;
                return -1;
            }}
            converted[i] = (struct timespec){{times[i].tv_sec, times[i].tv_usec * 1000}};
        }}
        return utimensat({directory}, {path}, converted, {flags});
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
        if (ng_host(olddirfd, oldpath, from) && ng_host(newdirfd, newpath, to)) {
            /* dpkg 从终端升级时也会先把旧文件链接到同目录的 .dpkg-tmp。
             * ld.so 在 preload 之前不能解析托管引用。只有未托管的普通文件
             * 备份才沿用包事务原生路径，不改变 ln 和已有托管 inode 的行为。 */
            size_t length = strlen(from);
            struct stat old;
            int package_backup = !geteuid() && !strncmp(from, to, length) && !strcmp(to + length, ".dpkg-tmp") &&
                !ng_host_call(SYS_newfstatat, olddirfd, from, &old, AT_SYMLINK_NOFOLLOW, 0) &&
                S_ISREG(old.st_mode) && (old.st_mode & S_IRUSR);
            if (!package_backup && (geteuid() || !getenv("NG_NATIVE_PACKAGE_LINKS") ||
                ng_reference(olddirfd, oldpath, guest)))
                return ng_root_link(olddirfd, oldpath, newdirfd, newpath);
        }
    }""")
# INODE-LINK: 保留软件包原生硬链接的成功路径。宿主拒绝后，上游的
# 复制回退会打开源文件读数据，对没有读位的旧文件不可行。仅在空间内
# 的普通单链接文件上转交给托管 inode，真实符号链接和其他标志沿用上游。
source = fileops.read_text()
copy_link = "ret = ddnatv_emulate_hardlinkat(olddirfd, rold, newdirfd, rnew);"
assert source.count(copy_link) == 1
fileops.write_text(source.replace(copy_link, """int link_error = errno;
        struct stat src;
        if (!flags && !geteuid() && getenv("NG_NATIVE_PACKAGE_LINKS") &&
            !ng_host_call(SYS_newfstatat, olddirfd, rold, &src, AT_SYMLINK_NOFOLLOW, 0) &&
            S_ISREG(src.st_mode) && src.st_nlink == 1 && !(src.st_mode & S_IRUSR))
            return ng_root_link(olddirfd, oldpath, newdirfd, newpath);
        errno = link_error;
        """ + copy_link))
# 2026-12：上游 access 已委托 faccessat。两个入口都注入父目录搜索和 ACL
# 会使 GTK 启动时对上千个资源目录重复做同一遍检查。统一在 faccessat 处理，
# access 只保留命名空间观察。若上游改写委托，先停止生成，避免漏掉访问检查。
if fileops.read_text().count("return faccessat(AT_FDCWD, pathname, mode, 0);") != 1:
    raise ValueError("NativeGuest access delegation changed")
for name in ["chmod", "fchmodat", "faccessat"]:
    directory = "AT_FDCWD" if name == "chmod" else "dirfd"
    socket_flags = "flags" if name == "fchmodat" else "0"
    # GNU tar 在恢复权限时会对归档中的软链接请求 NOFOLLOW，链接目标
    # 甚至可能尚未解包。普通链接不能跟到目标改权限，也不能按非属主
    # 返回 EPERM。末级 .ng-ref 是普通文件的内部表示，仍须解析其元数据。
    lookup = "(flags & AT_SYMLINK_NOFOLLOW ? ng_reference : ng_follow)" if name == "fchmodat" else "ng_follow"
    nofollow = "flags & AT_SYMLINK_NOFOLLOW" if name == "fchmodat" else "0"
    check = ("int result=ng_native_access_result(dirfd, pathname, mode, !flags);\n    if (result) return result < 0 ? -1 : 0;" if name == "faccessat"
             else """struct stat ds={0};
    int dfd=ng_directory(""" + directory + """,pathname,""" + nofollow + """,&ds);
    if (dfd==-1) return -1;
    if ((""" + nofollow + """) && S_ISLNK(ds.st_mode)) { errno=EOPNOTSUPP; return -1; }
    if (dfd>=0) {
        if (geteuid() && geteuid()!=ds.st_uid) { errno=EPERM; return ng_finish(dfd,-1); }
        return ng_finish(dfd,fsetxattr(dfd,mode_key,&mode,sizeof(mode),0));
    }
#ifndef NG_SCOPED_ABI
    if (!ds.st_mode && errno==ENOENT && !ng_status_origin &&
        ng_dynamic_socket(""" + directory + """,pathname,NG_SOCK_STAT,&ds)<0) return -1;
    if (S_ISSOCK(ds.st_mode)) {
        if (""" + socket_flags + """ & ~AT_SYMLINK_NOFOLLOW) { errno=EINVAL; return -1; }
        int socket_result=ng_socket_mode(""" + directory + """,pathname,mode);
        if (socket_result<=0) return socket_result;
    }
#endif
    if (geteuid()) {
        struct stat current;
        if (fstatat(""" + directory + """, pathname, &current, """ + nofollow + """)) return -1;
        if ((""" + nofollow + """) && S_ISLNK(current.st_mode)) { errno=EOPNOTSUPP; return -1; }
        if ((current.st_mode & 07777) == mode) return 0;
        errno = EPERM; return -1;
    }""")
    resource = """#ifdef NG_SCOPED_ABI
    int resource_result = ng_resource_access(dirfd, pathname, mode, flags);
    if (resource_result) return resource_result < 0 ? -1 : 0;
#endif
""" if name == "faccessat" else ""
    inject("fileops", name, f"""if (ng_search({directory}, pathname, 0)) return -1;
    {resource}
    char guest[32];
    if ({lookup}({directory}, pathname, guest)) pathname = guest;
    if (ng_path(pathname)) return """ + ("ng_guest_access(pathname, mode);" if name == "faccessat" else "ng_guest_mode(pathname, mode);") + "\n    " + check)
inject("fileops", "faccessat", """#ifdef NG_SCOPED_ABI
    if (!ng_status_origin) {
        char device_path[PATH_MAX];
        const char *node;
        int lease = ng_device_lookup(pathname, device_path, &node);
        if (lease == -1) return -1;
        if (!lease) return call_orig_syscall(SYS_faccessat2, AT_FDCWD, (unsigned long)node,
                                             mode, flags, 0, 0);
        int proc = ng_ns_access(dirfd, pathname, mode, flags);
        if (proc != -2) return proc;
        proc = ng_map_access(pathname, mode);
        if (proc != -2) return proc;
    }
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
#ifndef NG_SCOPED_ABI
    int moved = ng_socket_move(tx.root, {src}, oldpath, {dst}, newpath, {flags});
    if (moved <= 0) return moved;
#endif
    int replaced = ng_replace({src}, oldpath, {dst}, newpath, {flags});
    if (replaced <= 0) return replaced;""")
for name in ["readlink", "readlinkat"]:
    directory = "dirfd" if name == "readlinkat" else "AT_FDCWD"
    # NG-INIT：jemalloc 等在分配器初始化锁内调用 readlink。此时不能先
    # 解析 inode、命名空间或调用 dlsym，否则会递归分配并永远等待同一把锁。
    # 在上游 early-readlink 的无分配路径之后挂入 NG，保留它的启动期语义。
    fileops = Path("hook/fileops.c")
    source = fileops.read_text()
    guard = f"    if (!g_initialized) return early_readlinkat({directory}, pathname, buf, bufsiz);"
    if source.count(guard) != 1:
        raise ValueError("early readlink guard missing: " + name)
    fileops.write_text(source.replace(guard, guard + f"""
#ifdef NG_SCOPED_ABI
    ssize_t ns = ng_ns_readlink({directory}, pathname, buf, bufsiz);
    if (ns != -2) return ns;
#endif
    char guest[32];
    if (ng_reference({directory}, pathname, guest)) {{ errno = EINVAL; return -1; }}
    ssize_t root_length = ng_proc_root_link(pathname, buf, bufsiz);
    if (root_length != -2) return root_length;"""))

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
# NSS-METADATA: 账号数据库可能因非默认属组、链接或原子替换转为托管
# inode。只拼宿主路径再调用原始 open 会把 .ng-ref 当作失效软链接，
# 也不会核对客体访问权限。NSS 回退与普通程序共用 NG 的只读打开逻辑，
# 不把 shadow 解包到临时文件，不改变 PAM 认证策略。
for database, variable in (("passwd", "pwd_path"), ("group", "grp_path"), ("shadow", "path")):
    old = f"""    char path_buf[PATH_MAX];
    const char *{variable} = rewrite_path("/etc/{database}", path_buf, sizeof(path_buf));
    static int (*orig_open)(const char *, int, ...) = NULL;
    if (!orig_open) orig_open = (int (*)(const char *, int, ...))dlsym(RTLD_NEXT, "open");
    int fd = (orig_open && {variable}) ? orig_open({variable}, O_RDONLY | O_CLOEXEC) : -1;"""
    if source.count(old) != 1:
        raise ValueError(f"NativeGuest {database} lookup changed")
    source = source.replace(old, f'    int fd = open("/etc/{database}", O_RDONLY | O_CLOEXEC);')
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
uid_t getuid(void) { return ng_user.real; }
uid_t geteuid(void) { return ng_user.effective; }
gid_t getgid(void) { return ng_group.real; }
gid_t getegid(void) { return ng_group.effective; }
int setuid(uid_t id) { return ng_change_all(&ng_user,id); }
int setgid(gid_t id) { return ng_change_all(&ng_group,id); }
int seteuid(uid_t id) { if (id==UINT_MAX) {errno=EINVAL;return -1;} return ng_change_ids(&ng_user,-1,id,-1); }
int setegid(gid_t id) { if (id==UINT_MAX) {errno=EINVAL;return -1;} return ng_change_ids(&ng_group,-1,id,-1); }
int setreuid(uid_t r, uid_t e) { return ng_change_pair(&ng_user,r,e); }
int setregid(gid_t r, gid_t e) { return ng_change_pair(&ng_group,r,e); }
int setresuid(uid_t r, uid_t e, uid_t s) { return ng_change_ids(&ng_user,r,e,s); }
int setresgid(gid_t r, gid_t e, gid_t s) { return ng_change_ids(&ng_group,r,e,s); }
__attribute__((constructor(101))) static void ng_read_launch_identity(int argc, char **argv, char **envp) {
    (void)argc; (void)argv;
    int saved = errno;
    for (char **p = envp; p && *p; ++p) {
        if (!strncmp(*p,"NG_GROUPS=",10)) {
            if (!ng_terminal_groups && !(ng_terminal_groups=strdup(*p+10))) _exit(125);
            continue;
        }
        int eff = !strncmp(*p,"NG_EUID=",8) || !strncmp(*p,"NG_EGID=",8);
        if (!eff && strncmp(*p, "NG_UID=", 7) && strncmp(*p, "NG_GID=", 7)) continue;
        const char *v = *p + 7 + eff;
        char *end;
        errno = 0;
        unsigned long id = strtoul(v, &end, 10);
        if (errno || end == v || *end || id >= UINT32_MAX) id = 65534;
        struct ng_ids *ids = (*p)[3+eff]=='U'?&ng_user:&ng_group;
        if (eff) ids->effective=ids->saved=id;
        else *ids=(struct ng_ids){id,id,id};
    }
    errno = saved;
}
__attribute__((constructor(110))) static void ng_guest_exec_identity(void) {
    if (!ng_user.real || !g_ddnatv_root_len) return;
    const char *base=strrchr(g_real_exe,'/');
    if (!base || strncmp(base+1,"sudo",4)) return;
    int saved=errno;
    struct stat file;
    if (!stat("/usr/bin/sudo",&file) && S_ISREG(file.st_mode) &&
        file.st_uid==0 && (file.st_mode&S_ISUID) && !(file.st_mode&0022) &&
        ng_main_inode(&file)) ng_user.effective=ng_user.saved=file.st_uid;
    errno=saved;
}
// Bash 5.3 uses the libc entry points rather than getuid() or syscall().
// Preserve kernel errors, then supply the same identity as the other hooks.
int getresuid(uid_t *r, uid_t *e, uid_t *s) {
    int ret = call_orig_syscall(SYS_getresuid, (long)r, (long)e, (long)s, 0, 0, 0);
    if (!ret) {*r=getuid(); *e=geteuid(); *s=ng_user.saved;}
    return ret;
}
int getresgid(gid_t *r, gid_t *e, gid_t *s) {
    int ret = call_orig_syscall(SYS_getresgid, (long)r, (long)e, (long)s, 0, 0, 0);
    if (!ret) {*r=getgid(); *e=getegid(); *s=ng_group.saved;}
    return ret;
}
#endif
""" + source[end:]
for name in ('setgroups', 'initgroups'):
    index = source.index('{', source.index('int ' + name + '(')) + 1
    source = source[:index] + '\n#ifdef NG_SCOPED_ABI\n    errno = EPERM; return -1;\n#endif\n' + source[index:]
identity.write_text(source)

# GLIBC-ARM64: ld.so 的早期线程初始化和安装 hook 以后的新线程应得到
# 一致的错误码。signals.c 对非模拟成功的调用返回 -ENOSYS，rseq 和
# clone3 已走此路径。这里仅调整被系统拒绝的注册，不改可用的系统调用、
# musl 或应用自己安装的信号处理器，也不伪造已注册 robust list。
syscalls = Path("hook/syscalls.c")
source = syscalls.read_text()
robust = "    if (sys_nr == __NR_set_robust_list) return 1;"
handled = "static int is_handled_sigsys_syscall(int sys_nr) {"
if source.count(robust) != 1 or source.count(handled) != 1:
    raise ValueError("NativeGuest robust-list signal handling changed")
source = source.replace(robust, """#if !defined(__GLIBC__) || !defined(__aarch64__)
""" + robust + """
#endif""")
syscalls.write_text(source.replace(handled, handled + """
#if defined(__GLIBC__) && defined(__aarch64__) && defined(__NR_set_robust_list)
    if (sys_nr == __NR_set_robust_list) return 1;
#endif"""))

# glibc 在 fork 子进程和 pthread 启动阶段会临时屏蔽所有信号。此时
# SIGSYS 无法递送，必须在启动单线程阶段先选定实际不可用的内核接口。
signals = Path("hook/signals.c")
source = signals.read_text()
actions = {
    "static struct sigaction g_app_sigsys;":
        '#include "../glibc-start.c"\nstatic struct sigaction g_app_sigsys;',
    "    int sys_nr = info->si_syscall;": """    int sys_nr = info->si_syscall;
#if defined(__aarch64__) && defined(__GLIBC__)
    if (info->si_errno == 0 && ng_glibc_probe_nr == sys_nr && sys_nr > 0)
        ng_glibc_probe_nr = -sys_nr;
#endif""",
    "    real_sig(SIGSYS, &sa, NULL);": """    if (real_sig(SIGSYS, &sa, NULL) == 0) {
#if defined(__aarch64__) && defined(__GLIBC__)
        ng_glibc_start();
#endif
    }""",
}
for before, after in actions.items():
    if source.count(before) != 1:
        raise ValueError("NativeGuest SIGSYS startup changed: " + before)
    source = source.replace(before, after)
# GLIBC-EARLY-THREAD: DT_NEEDED 中的库可以在 LD_PRELOAD 构造器之前创建
# 工作线程。此时只有启动器的早期信号处理，子线程又临时阻塞了 SIGSYS。
# 在首次 pthread_create 与正常构造器中共用同一次准备，先准备 ABI 再创建
# 线程。不可隔着线程修改其信号掩码，也不按程序名或发行版选择路径。
constructor = "__attribute__((constructor(101))) static void install_sigsys_handler(void) {"
if source.count(constructor) != 1:
    raise ValueError("NativeGuest signal constructor changed")
source = source.replace(constructor, """#if defined(__aarch64__) && defined(__GLIBC__)
static void ng_install_signal_abi(void);
static pthread_once_t ng_signal_once = PTHREAD_ONCE_INIT;
static int (*ng_thread_start)(pthread_t *, const pthread_attr_t *, void *(*)(void *), void *);

__attribute__((constructor(101))) static void install_sigsys_handler(void) {
    pthread_once(&ng_signal_once, ng_install_signal_abi);
}
int pthread_create(pthread_t *thread, const pthread_attr_t *attr,
                   void *(*start)(void *), void *arg) {
    int saved = errno;
    pthread_once(&ng_signal_once, ng_install_signal_abi);
    errno = saved;
    return ng_thread_start ? ng_thread_start(thread, attr, start, arg) : ENOSYS;
}
static void ng_install_signal_abi(void) {
    ng_thread_start = dlsym(RTLD_NEXT, "pthread_create");
#else
""" + constructor + """
#endif""")
signals.write_text(source)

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
        *real = group ? getgid() : getuid();
        *effective = group ? getegid() : geteuid();
#ifdef NG_SCOPED_ABI
        *saved = *effective;
#else
        *saved = group ? ng_group.saved : ng_user.saved;
#endif
    }""")
for name, args in (("setuid", "arg1"), ("setgid", "arg1"), ("setreuid", "arg1, arg2"),
                   ("setregid", "arg1, arg2"), ("setresuid", "arg1, arg2, arg3"),
                   ("setresgid", "arg1, arg2, arg3"), ("setgroups", "arg1, (const gid_t *)arg2")):
    for suffix in ("", "32"):
        old = f"if (number == __NR_{name}{suffix}) return 0;"
        assert source.count(old) == 1
        source = source.replace(old, f"if (number == __NR_{name}{suffix}) return {name}({args});")
privileged.write_text(source)

inject("fileops", "chdir", """#ifdef NG_SCOPED_ABI
    if (path && path[0] == '/' && !path[1] && ng_fs_op(NG_FS_STATE, 0, 0) > 0)
        return ng_fs_op(NG_FS_CHDIR_ROOT, 0, 0);
#endif
""")
# NG-CWD：getcwd 的缓冲区大小由客体路径决定。宿主前缀可能比用户提供的
# 缓冲区还长。先获取完整路径，再按根目录和外部挂载的边界转换，最后检查
# 长度。只处理当前空间，避免把其他目录碰巧相同的前缀裁掉。
cwd_hook = Path("hook/fileops.c")
source = cwd_hook.read_text()
start = source.index("    char *res = orig_getcwd ? orig_getcwd(buf, size) : NULL;")
end = source.index("\n}", start)
cwd_hook.write_text(source[:start] + r"""
    if (!orig_getcwd) { errno = ENOSYS; return NULL; }
    if (buf && !size) { errno = EINVAL; return NULL; }
    if (!g_ddnatv_root_len) return orig_getcwd(buf, size);
    char raw[PATH_MAX];
    char *dir = orig_getcwd(raw, sizeof(raw));
    if (!dir && errno == ERANGE) dir = orig_getcwd(NULL, 0);
    if (!dir) return NULL;
    const char *view = get_rootfs_subpath(dir);
    if (!view) {
        size_t capacity = dir == raw ? sizeof(raw) : strlen(dir) + 1;
        guest_path_of_mount_source(dir, strlen(dir), capacity, NULL);
        view = dir;
    }
    if (!*view) view = "/";
    size_t required = strlen(view) + 1;
    char *out = buf;
    if (size && required > size) {
        errno = ERANGE;
        out = NULL;
    } else {
        if (!out) out = malloc(size ? size : required);
        if (out) memcpy(out, view, required);
    }
    if (dir != raw) free(dir);
    return out;""" + source[end:])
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
            ((getsid(0) == sid && getsid(cred->pid) == sid) ||
             (sid <= INT_MAX && ng_unix_daemon_peer((pid_t)sid, cred->pid)))) {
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
# scandir 的过滤器与比较器含内嵌括号，不能套用 inject 的简单签名匹配。
source = fileops.read_text()
begin = source.index("int scandir(const char *dirp,")
body = source.index("{", begin) + 1
end = source.index("\n}", body)
if "orig_scandir(target, namelist, filter, compar)" not in source[body:end]:
    raise ValueError("NativeGuest scandir delegation changed")
fileops.write_text(source[:body] + "\n    return ng_scan_dir(dirp, namelist, filter, compar);" + source[end:])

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
        /* 复制工具按源文件权限对新 FD 执行 fchmod。存储对象的私有模式
         * 与客体模式独立，不能要求二者相等。仅处理本人持有的托管普通文件，
         * 原参数交内核检查，拒绝时绝不重试，也不能更新客体权限。
         * 成功后恢复私有存储模式，避免客体只读文件使存储层无法维护元数据。 */
        struct stat physical;
        if (!S_ISREG(st.st_mode) || st.st_uid != geteuid() || (mode & 07000)) {
            errno = EPERM;
            return -1;
        }
        if (call_orig_syscall(SYS_fstat, fd, (long)&physical, 0, 0, 0, 0)) return -1;
        if (physical.st_ino != st.st_ino || physical.st_dev != st.st_dev ||
                (physical.st_mode & 07000)) { errno = EPERM; return -1; }
        if (call_orig_syscall(SYS_fchmod, fd, mode, 0, 0, 0, 0)) return -1;
        mode &= 0777;
        if (mode != (physical.st_mode & 0777) &&
                call_orig_syscall(SYS_fchmod, fd, physical.st_mode & 0777, 0, 0, 0, 0)) return -1;
        if (mode == (st.st_mode & 07777)) return 0;
        return fsetxattr(fd, mode_key, &mode, sizeof(mode), XATTR_REPLACE);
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
#ifndef NG_SCOPED_ABI
    // FD-OWNER: root 的普通临时文件按需托管。sed -i 先对临时 FD 复制
    // 属主，再 rename 替换原文件。空操作返回成功会让用户配置变成 root 所有。
    if (!object) {
        if (ng_host_call(SYS_fstat,fd,&st,0,0,0)) return -1;
        if (S_ISREG(st.st_mode)) {
            long fl = ng_host_call(SYS_fcntl,fd,F_GETFL,0,0,0);
            if (fl < 0 || (fl & O_PATH)) { errno = EBADF; return -1; }
            present_owner_as_root(&st.st_uid, &st.st_gid);
            if ((owner == (uid_t)-1 || owner == st.st_uid) &&
                (group == (gid_t)-1 || group == st.st_gid)) return 0;
            NG_WRITE();
            char proc[64], full[PATH_MAX], guest[32];
            snprintf(proc, sizeof(proc), "/proc/self/fd/%d", fd);
            long n = ng_host_call(SYS_readlinkat, AT_FDCWD, proc, full, sizeof(full), 0);
            if (n < 0) return -1;
            if (n == sizeof(full)) { errno = ENAMETOOLONG; return -1; }
            if (!g_ddnatv_root_len || (size_t)n <= g_ddnatv_root_len ||
                    memcmp(full, g_ddnatv_root, g_ddnatv_root_len) || full[g_ddnatv_root_len] != '/') {
                errno = EXDEV;
                return -1;
            }
            full[n] = 0;
            int moved = ng_promote_checked(AT_FDCWD, full + g_ddnatv_root_len, guest, &st);
            if (moved < 0) return -1;
            if (!moved) { errno = EOPNOTSUPP; return -1; }
            // 更新调用者持有的原 FD，不再通过可能已变动的文件名写入。
            struct ng_owner ids = {owner == (uid_t)-1 ? st.st_uid : owner,
                                   group == (gid_t)-1 ? st.st_gid : group};
            return fsetxattr(fd, owner_key, &ids, sizeof(ids), XATTR_REPLACE);
        }
    }
#endif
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
# GLIBC-ARM64: ld.so 自身没有 PT_INTERP。直接执行加载器和 posix_spawn
# 原先都会误入静态 ELF 原地改写逻辑，连同 xattr 一起污染发行版文件。
# 只让 NG 启动器处理 ARM64 glibc，保留其他静态程序原有的执行路径。
# select_exec_target 对指向加载器的符号链接可能返回原名，须同时看解析名。
# SPAWN-ACCESS: 客体托管文件在宿主目录里只有引用。启动前先按客体路径
# 检查父目录搜索权限和 inode 的执行位、ACL。否则无执行位的文件可能
# 被原生 spawn 当成悬空链接报 ENOENT，脚本还可能直接交给解释器。
# posix_spawn 直接返回错误号，不能像 execve 一样返回 -1。
spawn_probe = "        elf_target = select_exec_target(target, resolved_target, sizeof(resolved_target), &probe);"
assert source.count(spawn_probe) == 1
source = source.replace(spawn_probe, """        char ng_spawn_ref[32];
        if (ng_follow(AT_FDCWD, target, ng_spawn_ref) &&
            (ng_search(AT_FDCWD, target, 0) || ng_guest_access(ng_spawn_ref, X_OK)))
            return errno;
""" + spawn_probe)
# SPAWN-OBJECT：JVM 等运行时会用 posix_spawn 执行随包安装的辅助 ELF。
# 托管文件的目录项只保存引用，ld.so 无法自行解析。主程序和 execve
# 一样只检查执行权，不能误拒 0111，动态库仍要求可读。保留客体 argv、
# 工作目录、文件动作、属性和环境。
# 不额外传递 fd，避免和调用者的 close、dup2 或 closefrom 动作冲突。
spawn_mode = "        ensure_exec_bit(elf_target, probe.mode);\n        prepare_static_program_ex(elf_target, 1);"
spawn_args = "build_ldso_argv(ld_so, hook_so, ld_lib_path, elf_target, prog_name, argv)"
if source.count(spawn_mode) != 1 or source.count(spawn_args) != 1:
    raise ValueError("NativeGuest spawn object path changed")
source = source.replace(spawn_mode, """        char ng_spawn_object[PATH_MAX];
        int ng_object_fd = in_root && probe.e_machine == EM_AARCH64 && !probe.android_interp
            ? ng_loader_target_mode(elf_target, ng_spawn_object, X_OK) : -2;
        if (ng_object_fd == -1) {
            int error = errno;
            free_modified_env(new_envp, orig_ep);
            return error;
        }
        if (ng_object_fd < 0) ensure_exec_bit(elf_target, probe.mode);
        if (ng_object_fd < 0) prepare_static_program_ex(elf_target, 1);""")
source = source.replace(spawn_args, spawn_args.replace("elf_target",
    "ng_object_fd >= 0 ? ng_spawn_object : elf_target") + """;
        if (!probe.android_interp && probe.e_machine == EM_AARCH64)
            new_argv = ng_qt_argv(new_argv, elf_target, ld_lib_path, orig_ep, probe.mode);
        if (ng_object_fd >= 0) ng_finish(ng_object_fd, 0)""")
direct_loader = "                prepare_static_program(static_elf); // ld.so is a static program itself"
spawn_static = "        if (in_root && probe.is_elf && !probe.is_dynamic) prepare_static_program(elf_target);"
retry_chmod = "EACCES && chmod(ld_so, 0755) == 0"
if (source.count(direct_loader) != 1 or source.count(spawn_static) != 1 or
        source.count(retry_chmod) != 2):
    raise ValueError("NativeGuest dynamic loader execution changed")
source = source.replace(direct_loader, "                if (!ng_arm64) prepare_static_program(static_elf);")
source = source.replace(spawn_static, """        if (in_root && probe.is_elf && !probe.is_dynamic &&
            (probe.e_machine != EM_AARCH64 ||
             (!is_ld_linux(elf_target) && !is_ld_linux(resolved_target))))
            prepare_static_program(elf_target);""")
# EACCES 可能来自真实的权限限制。未经许可不能替客体把加载器改成 0755。
source = source.replace(retry_chmod, """EACCES && (probe.e_machine != EM_AARCH64 || !is_ld_linux(ld_so)) &&
                    chmod(ld_so, 0755) == 0""")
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
source = source.replace(go_exec, '#include "../private-qt.c"\n#include "../go-guest.c"\n' + exec_root + go_exec)
for call, guard in (
    ("char **new_env = ensure_hook_in_envp(envp, elf_target, ld_lib_path);", "new_env"),
    ("                              : clean_env_for_system(orig_ep);", "new_envp")
):
    if source.count(call) != 1:
        raise ValueError("NativeGuest exec environment changed: " + call)
    prefix = "via_ld_so && in_root && " if guard == "new_envp" else ""
    source = source.replace(call, call + "\n        if (" + prefix + "probe.jemalloc) ng_allocator_boot(" + guard + ", probe.mode);")
# EXEC-SHEBANG: 与 posix_spawn 一样，递归解析客体脚本时保留原始 envp。
# 此时还没有最终 ELF，提前做权限过滤会丢掉客户指定的库，下一层还会
# 把 NG 自身的库当作客户端 LD_PRELOAD 发布。只在最终解释器交接时
# 处理一次环境和提权限制。宿主解释器仍走原来的 clean_env_for_system。
script_env = """                char **ddnatv_env = prepare_ddnatv_env(envp, NULL, NULL);
                ret = ddnatv_execve(rewritten_interp, new_argv, ddnatv_env, depth + 1);
                int saved_errno = errno;
                free_modified_env(ddnatv_env, envp);
                errno = saved_errno;"""
assert source.count(script_env) == 1
source = source.replace(script_env,
    "                ret = ddnatv_execve(rewritten_interp, new_argv, envp, depth + 1);")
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
linker = "find_dynamic_linker_for_machine(g_ddnatv_root, probe.e_machine, ld_so, sizeof(ld_so))"
branch = "if (" + linker + " && strcmp(elf_target, ld_so) != 0)"
assert source.count(branch)==1
source=source.replace(branch, """
            int musl = 0;
            int ng_runtime = probe.e_machine==EM_AARCH64 && !probe.android_interp &&
                             ng_direct_runtime(elf_target,0,&musl);
            if (musl) {
                if (snprintf(ld_so,sizeof(ld_so),"%s%s",g_ddnatv_root,NG_MUSL_INTERP)>=(int)sizeof(ld_so)) {
                    errno=ENAMETOOLONG; return -1;
                }
                if (access(NG_MUSL_INTERP,X_OK)) return -1;
            }
            if ((musl || """ + linker + """) && strcmp(elf_target, ld_so) != 0)""")
source=source.replace(exec_mode, """
                int ng_linux = !probe.android_interp && probe.e_machine==EM_AARCH64;
                /* MUSL-04: match the existing NG guest set-id policy.
                 * The in-process module independently verifies the mapped executable. */
                if (musl && ((probe.mode & (S_ISUID|S_ISGID)) || !(probe.mode & 0111))) {
#ifndef NG_SCOPED_ABI
                    struct stat st;
                    if (!strncmp(elf_target,g_ddnatv_root,g_ddnatv_root_len) &&
                        !strcmp(elf_target+g_ddnatv_root_len,"/usr/bin/sudo") &&
                        !lstat("/usr/bin/sudo",&st) && S_ISREG(st.st_mode) && !st.st_uid &&
                        (st.st_mode & (S_ISUID|S_ISGID|0022))==S_ISUID &&
                        !faccessat(AT_FDCWD,"/usr/bin/sudo",X_OK,AT_EACCESS))
                        return ng_musl_inprocess(orig_execve,ld_so,elf_target,argv,envp);
#endif
                    errno=EACCES; return -1;
                }
                int ng_go = ng_linux && ng_runtime;
                /* probe.mode comes from the private object (0600). It must
                 * never cause chmod of the guest's executable. */
                char ng_pin[64];
                struct stat ng_meta;
                int ng_program = ng_linux && !ng_go ?
                        ng_pin_dynamic_program(elf_target,ng_pin,&ng_meta) : -2;
                if (ng_program==-1) return -1;
                if (ng_program==-2)
""" + exec_mode)
source=source.replace(go_launch, """
                if (ng_program>=0)
                    return ng_exec_dynamic_pin(orig_execve,ld_so,hook_so,ld_lib_path,elf_target,
                                               exec_prog_name(target),argv,envp,ng_program,ng_pin,&ng_meta,
                                               probe.runpath[0]!=0,probe.jemalloc);
                if (ng_go)
                    return ng_go_exec(orig_execve, ld_so, elf_target, ld_lib_path, argv, envp);
""" + go_launch + """
                if (ng_linux)
                    new_argv = ng_qt_argv(new_argv, elf_target, ld_lib_path, envp, probe.mode);""")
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
        const char *leaf = strrchr(static_elf, '/');
        leaf = leaf ? leaf + 1 : static_elf;
        int supervise = ng_direct_runtime(static_elf,1,NULL) || !strcmp(leaf, "ld-musl-aarch64.so.1");
        if (ng_static_start(executable,copy,supervise?static_elf:NULL)) {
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
