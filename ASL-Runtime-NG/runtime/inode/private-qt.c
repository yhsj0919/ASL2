/* QT-XCB-FT：桌面菜单可能先运行多个脚本，最后才 exec/spawn 私有 Qt
 * 程序。有些主程序用 dlopen 加载 Qt，DT_NEEDED 没有 Qt；它自带的旧
 * FreeType 先占用了 SONAME，导致系统 fontconfig 初始化 xcb 时缺符号。
 * 仅在普通 glibc 的最终 ELF 交接处检查，不改库、不改桌面环境变量。 */
#if defined(__GLIBC__) && !defined(NG_SCOPED_ABI)
enum ng_ft_symbol { NG_FT_UNKNOWN, NG_FT_ABSENT, NG_FT_IMPORT, NG_FT_EXPORT };

/* 与 PrivateQt 一样只看 AArch64 动态符号表。对客体提供的偏移、长度
 * 和对齐先校验，文件损坏、超限或升级中读不完整时沿用原加载顺序。 */
static enum ng_ft_symbol ng_ft_dynsym(const unsigned char *data, size_t len) {
    const Elf64_Ehdr *eh = (const Elf64_Ehdr *)data;
    if (len < sizeof(*eh) || memcmp(eh->e_ident, ELFMAG, SELFMAG) ||
        eh->e_ident[EI_CLASS] != ELFCLASS64 || eh->e_ident[EI_DATA] != ELFDATA2LSB ||
        eh->e_machine != EM_AARCH64 || eh->e_type != ET_DYN ||
        eh->e_shentsize != sizeof(Elf64_Shdr) || eh->e_shoff < sizeof(*eh) ||
        eh->e_shoff > len ||
        eh->e_shnum > (len - eh->e_shoff) / sizeof(Elf64_Shdr)) return NG_FT_UNKNOWN;
    /* 重打包的 ARM64 共享库可能把节表放在 4 字节边界（实测偏移
     * 586076）。ld.so 仍能装载。先验界再按字节复制，避免未对齐解引用，
     * 也不能把读不出的符号表当成缺少目标符号。 */
    const unsigned char *sections = data + eh->e_shoff;
    for (unsigned i = 0; i < eh->e_shnum; ++i) {
        Elf64_Shdr symbols, strings;
        const Elf64_Shdr *s = &symbols, *str = &strings;
        memcpy(&symbols, sections + i * sizeof(symbols), sizeof(symbols));
        if (s->sh_type != SHT_DYNSYM) continue;
        if (s->sh_link >= eh->e_shnum || s->sh_entsize != sizeof(Elf64_Sym) ||
            s->sh_offset > len ||
            !s->sh_size || s->sh_size > len - s->sh_offset ||
            s->sh_size % sizeof(Elf64_Sym)) return NG_FT_UNKNOWN;
        memcpy(&strings, sections + s->sh_link * sizeof(strings), sizeof(strings));
        if (str->sh_type != SHT_STRTAB || !str->sh_size || str->sh_offset > len ||
            str->sh_size > len - str->sh_offset) return NG_FT_UNKNOWN;
        static const char key[] = "FT_Done_MM_Var";
        for (size_t j = 0; j < s->sh_size / sizeof(Elf64_Sym); ++j) {
            Elf64_Sym symbol;
            const Elf64_Sym *sym = &symbol;
            memcpy(&symbol, data + s->sh_offset + j * sizeof(symbol), sizeof(symbol));
            if (sym->st_name >= str->sh_size) return NG_FT_UNKNOWN;
            if (str->sh_size - sym->st_name < sizeof(key) ||
                memcmp(data + str->sh_offset + sym->st_name, key, sizeof(key))) continue;
            int bind = ELF64_ST_BIND(sym->st_info);
            if (sym->st_shndx == SHN_UNDEF) return bind == STB_GLOBAL ? NG_FT_IMPORT : NG_FT_UNKNOWN;
            if ((bind == STB_GLOBAL || bind == STB_WEAK) &&
                ELF64_ST_VISIBILITY(sym->st_other) == STV_DEFAULT) return NG_FT_EXPORT;
            return NG_FT_UNKNOWN;
        }
        return NG_FT_ABSENT;
    }
    return NG_FT_UNKNOWN;
}

static long ng_qt_fd_path(int fd, char *path) {
    char pin[64];
    snprintf(pin, sizeof(pin), "/proc/self/fd/%d", fd);
    long n = ng_host_call(SYS_readlinkat, AT_FDCWD, pin, path, PATH_MAX, 0);
    if (n <= 0 || n >= PATH_MAX) return -1;
    path[n] = 0;
    return n;
}

/* 安卓运行时给出的空间根和内核在 /proc/self/fd 中返回的路径可能
 * 各自经过不同的目录别名。用同一个内核视图核对两个已打开的 FD，
 * 再还原到本次启动的根路径，不对包名或安卓用户编号作假设。 */
static int ng_qt_library_path(int fd, char *backing) {
    long n = ng_qt_fd_path(fd, backing);
    if (n < 0 || !g_ddnatv_root_len) return 0;
    if (!get_rootfs_subpath(backing)) {
        int dir = ng_host_call(SYS_openat, AT_FDCWD, g_ddnatv_root,
                               O_PATH | O_DIRECTORY | O_CLOEXEC, 0, 0);
        if (dir < 0) return 0;
        char root[PATH_MAX];
        long len = ng_qt_fd_path(dir, root);
        ng_host_call(SYS_close, dir, 0, 0, 0, 0);
        if (len < 0 || n <= len || backing[len] != '/' || memcmp(backing, root, len) ||
            g_ddnatv_root_len + (n - len) >= PATH_MAX) return 0;
        memmove(backing + g_ddnatv_root_len, backing + len, n - len + 1);
        memcpy(backing, g_ddnatv_root, g_ddnatv_root_len);
    }
    struct stat opened, named;
    return !strpbrk(backing, ": $") &&
           !ng_host_call(SYS_fstat, fd, &opened, 0, 0, 0) &&
           !ng_host_call(SYS_newfstatat, AT_FDCWD, backing, &named, AT_SYMLINK_NOFOLLOW, 0) &&
           S_ISREG(named.st_mode) && named.st_dev == opened.st_dev && named.st_ino == opened.st_ino;
}

static enum ng_ft_symbol ng_ft_check(const char *path, char *backing) {
    int fd = open(path, O_RDONLY | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) return NG_FT_UNKNOWN;
    enum ng_ft_symbol result = NG_FT_UNKNOWN;
    struct stat st;
    if (!fstat(fd, &st) && S_ISREG(st.st_mode) && st.st_size > 0 && st.st_size <= 1024*1024) {
        unsigned char *data = malloc(st.st_size);
        if (data && pread(fd, data, st.st_size, 0) == st.st_size)
            result = ng_ft_dynsym(data, st.st_size);
        free(data);
    }
    if (result == NG_FT_EXPORT && backing) {
        /* ld.so 尚未接入客体路径转换。用已按客体权限打开的同一文件取得
         * 真实库路径，也适用于托管 inode；拒绝空间外路径及预加载分隔符。 */
        if (!ng_qt_library_path(fd, backing)) result = NG_FT_UNKNOWN;
    }
    close(fd);
    return result;
}

static int ng_qt_freetype(const char *target, const char *libs, char *const envp[], char *out) {
    int display = 0;
    for (size_t i = 0; envp && envp[i]; ++i) {
        if (!strncmp(envp[i], "LD_PRELOAD=", 11)) return 0; /* 显式空值也优先 */
        if (!strncmp(envp[i], "DISPLAY=", 8) && envp[i][8]) display = 1;
        /* KDE 会把 wayland 传给所有子进程；只有 xcb 插件的私有 Qt
         * 仍可能选择 xcb。保留原平台值，离屏、嵌入式等后端不参与。 */
        if (!strncmp(envp[i], "QT_QPA_PLATFORM=", 16) && envp[i][16]) {
            const char *qpa = envp[i]+16;
            size_t n = strcspn(qpa, ":;");
            if (!(n == 3 && !memcmp(qpa, "xcb", 3)) &&
                !(n == 7 && !memcmp(qpa, "wayland", 7))) return 0;
        }
    }
    const char *guest = get_rootfs_subpath(target);
    struct stat st;
    if (!display || getuid() != geteuid() || getgid() != getegid() ||
        stat(guest, &st) || !S_ISREG(st.st_mode) || (st.st_mode & (S_ISUID | S_ISGID))) return 0;
    int dirlen = (int)(strrchr(target, '/') - target);
    char path[PATH_MAX];
    for (int nested = 1; nested >= 0; --nested) {
        int n = snprintf(path, sizeof(path), "%.*s%s", dirlen, target, nested ? "/qt" : "");
        if (n < 0 || n > PATH_MAX - 64) return 0;
        /* 组件安装目录还可能含独立的命令行工具。仅匹配搜索本目录或
         * 私有库目录的进程，不因相邻有 Qt 文件而改动所有 ELF。 */
        strcpy(path+n, "/lib");
        if (!lib_dir_list_has(libs, target, dirlen) && !lib_dir_list_has(libs, path, n+4)) continue;
        const char *local = path + g_ddnatv_root_len;
        strcpy(path+n, "/plugins/platforms/libqxcb.so");
        if (stat(local, &st) || !S_ISREG(st.st_mode)) continue;
        static const char *const suffixes[] = {"", "-generic", "-egl", "-xcomposite-egl", "-xcomposite-glx"};
        for (size_t i = 0; i < sizeof(suffixes)/sizeof(*suffixes); ++i) {
            snprintf(path+n, sizeof(path)-n, "/plugins/platforms/libqwayland%s.so", suffixes[i]);
            if (!stat(local, &st) || errno != ENOENT) return 0;
        }
        strcpy(path+n, "/lib/libfontconfig.so.1");
        if (!stat(local, &st) || errno != ENOENT) return 0;
        strcpy(path+n, "/lib/libfreetype.so.6");
        if (ng_ft_check(local, NULL) != NG_FT_ABSENT) return 0;
        static const char *const dirs[] = {"/usr/lib/aarch64-linux-gnu", "/usr/lib64", "/usr/lib"};
        for (size_t i = 0; i < sizeof(dirs)/sizeof(*dirs); ++i) {
            snprintf(path, sizeof(path), "%s/libfontconfig.so.1", dirs[i]);
            if (ng_ft_check(path, NULL) != NG_FT_IMPORT) continue;
            snprintf(path, sizeof(path), "%s/libfreetype.so.6", dirs[i]);
            return ng_ft_check(path, out) == NG_FT_EXPORT;
        }
        return 0;
    }
    return 0;
}
#endif

/* 只扩展这次 ld.so --preload 的参数，绝不追加到可继承的 LD_PRELOAD。
 * 新字符串与 argv 共用一次分配，exec 失败和 spawn 返回时由原路径释放。 */
static char **ng_qt_argv(char **args, const char *target, const char *libs, char *const envp[], mode_t mode) {
#if defined(__GLIBC__) && !defined(NG_SCOPED_ABI)
    const char *guest = get_rootfs_subpath(target);
    if (!args || !guest || (mode & (S_ISUID | S_ISGID)) ||
        (strncmp(guest, "/opt/", 5) && strncmp(guest, "/usr/local/", 11)) ||
        !args[0] || !is_ld_linux(args[0]) || !args[1] || strcmp(args[1], "--preload") ||
        !args[2]) return args;
    int saved = errno;
    char ft[PATH_MAX];
    if (ng_qt_freetype(target, libs, envp, ft)) {
        size_t count = 0;
        while (args[count]) ++count;
        size_t size = strlen(ft) + strlen(args[2]) + 2;
        char **next = realloc(args, (count+1)*sizeof(*args) + size);
        if (next) {
            args = next;
            char *chain = (char *)(args + count + 1);
            snprintf(chain, size, "%s:%s", ft, args[2]);
            args[2] = chain;
        }
    }
    errno = saved;
#endif
    return args;
}
