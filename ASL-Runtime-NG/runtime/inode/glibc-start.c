/* GLIBC-ARM64: 仅在 NG 动态加载的 glibc 客体内使用。fork 后的子进程和
 * pthread 入口会在临时屏蔽所有信号期间注册 robust list / rseq。若宿主
 * 此时发 SIGSYS，内核会直接结束进程，普通信号处理器没有执行机会。
 * 原版文件、符号、校验和以及软件包数据库均不动。 */
#if defined(__aarch64__) && defined(__GLIBC__)
#include <link.h>
#include <sys/auxv.h>
#include <sys/mman.h>

static volatile sig_atomic_t ng_glibc_probe_nr;

/* 空指针和零长度不会创建进程、注册或撤销 TLS。只认本进程构造期间
 * 实际收到的宿主 SIGSYS，内核正常返回（包括 ENOSYS）不做任何替换。 */
static int ng_glibc_traps(int nr) {
    register long x0 __asm__("x0") = 0;
    register long x1 __asm__("x1") = 0;
    register long x2 __asm__("x2") = 0;
    register long x3 __asm__("x3") = 0;
    register long x8 __asm__("x8") = nr;
    ng_glibc_probe_nr = nr;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x1), "r"(x2), "r"(x3), "r"(x8) : "memory", "cc");
    int trapped = ng_glibc_probe_nr == -nr && x0 == -ENOSYS;
    ng_glibc_probe_nr = 0;
    return trapped;
}

enum { NG_ROBUST = 1, NG_RSEQ = 2, NG_CLONE3 = 4 };

/* 仅识别直线、已核对的 AArch64 指令序列。不能只向上搜索最近的
 * MOV X8，分支或对 X8 的重写会使那种匹配误伤其他调用。未知序列保留。 */
static int ng_glibc_site(const uint32_t *p, size_t n, unsigned traps) {
    if (*p != 0xd4000001) return 0; /* svc #0 */
    /* set_robust_list 的第一个参数是线程描述符内的链表地址。编译器可
     * 在加载 X8 前取出线程指针，也可在加载后用 LDR X0,[X0,#imm] 取出。
     * 两种顺序都要求 ADD X0,X0,#224 紧邻 svc，不能跨过其他指令。 */
    if ((traps & NG_ROBUST) &&
        ((n >= 2 && p[-2] == 0xd2800c68 &&
          (p[-1] == 0xa90d80c0 || p[-1] == 0x91038000)) ||
         (n >= 3 && p[-3] == 0xd2800c68 && (p[-2] & 0xffc003ff) == 0xf9400000 &&
          p[-1] == 0x91038000))) return NG_ROBUST;
    if (traps & NG_RSEQ) {
        /* rseq 的参数有时已经就绪，有时还需初始化 TLS 内的注册区。
         * 仅按已核对的寄存器和指令顺序匹配，不依赖发行版、地址或包版本。
         * 旧版内联的长度选择和清零序列稍长，不能放宽成任意间隔。 */
        if (n >= 1 && p[-1] == 0xd28024a8) return NG_RSEQ;
        if (n >= 2 && p[-2] == 0xd28024a8 && p[-1] == 0xb9000405) return NG_RSEQ;
        if (n >= 3 && p[-3] == 0xd28024a8 &&
            ((p[-2] == 0xb9000480 && p[-1] == 0xaa0403e0) ||
             ((p[-2] & 0xffc003ff) == 0xf9400004 && p[-1] == 0x911c8080))) return NG_RSEQ;
        if (n >= 5 && p[-5] == 0xd28024a8 && p[-4] == 0xf903d4df &&
            p[-3] == 0x6b05003f && p[-2] == 0xb907b0df && p[-1] == 0x1a852021)
            return NG_RSEQ;
        if (n >= 6 && p[-6] == 0xd28024a8 && p[-5] == 0x1a842021 &&
            p[-4] == 0xd2800002 && p[-3] == 0xfd0390a0 && p[-2] == 0xf90394bf &&
            p[-1] == 0xb90730bf) return NG_RSEQ;
    }
    if ((traps & NG_CLONE3) && n && p[-1] == 0xd2803668) return NG_CLONE3;
    return 0;
}

/* 按页生成私有只读执行视图。先完成一整页，清指令缓存后原子替换，
 * 不产生可写且可执行的映射，不改变其他进程对同一文件的访问。 */
static int ng_glibc_segment(const uint32_t *text, size_t words, size_t page, unsigned traps) {
    for (size_t i = 0; i < words; ++i) {
        if (!ng_glibc_site(text + i, i, traps)) continue;
        uintptr_t base = (uintptr_t)(text + i) & ~(page - 1);
        void *copy = mmap(NULL, page, PROT_READ | PROT_WRITE, MAP_ANONYMOUS | MAP_PRIVATE, -1, 0);
        if (copy == MAP_FAILED) return -1;
        memcpy(copy, (const void *)base, page);
        for (; i < words && (uintptr_t)(text + i) < base + page; ++i) {
            if (ng_glibc_site(text + i, i, traps))
                *(uint32_t *)((char *)copy + ((uintptr_t)(text + i) - base)) = 0x928004a0; /* mov x0,#-ENOSYS */
        }
        --i;
        __builtin___clear_cache((char *)copy, (char *)copy + page);
        if (mprotect(copy, page, PROT_READ | PROT_EXEC) ||
            mremap(copy, page, page, MREMAP_MAYMOVE | MREMAP_FIXED, (void *)base) == MAP_FAILED) {
            munmap(copy, page);
            return -1;
        }
    }
    return 0;
}

struct ng_glibc_view { uintptr_t base; size_t page; unsigned traps; };
static int ng_glibc_object(struct dl_phdr_info *obj, size_t size, void *arg) {
    (void)size;
    struct ng_glibc_view *v = arg;
    if (obj->dlpi_addr != v->base) return 0;
    for (int i = 0; i < obj->dlpi_phnum; ++i) {
        const ElfW(Phdr) *p = obj->dlpi_phdr + i;
        if (p->p_type != PT_LOAD || (p->p_flags & (PF_R | PF_W | PF_X)) != (PF_R | PF_X)) continue;
        if (ng_glibc_segment((const uint32_t *)(v->base + p->p_vaddr),
                             p->p_filesz / 4, v->page, v->traps)) return -1;
    }
    return 1;
}

static void ng_glibc_start(void) {
    int saved = errno;
    Dl_info library;
    void *gnu = dlsym(RTLD_NEXT, "gnu_get_libc_version");
    size_t page = getauxval(AT_PAGESZ);
    if (gnu && page && !(page & (page - 1)) && dladdr(gnu, &library) && library.dli_fname) {
        const char *name = strrchr(library.dli_fname, '/');
        if (!strcmp(name ? name + 1 : library.dli_fname, "libc.so.6")) {
            struct ng_glibc_view view = { (uintptr_t)library.dli_fbase, page, 0 };
            if (ng_glibc_traps(__NR_set_robust_list)) view.traps |= NG_ROBUST;
            if (ng_glibc_traps(__NR_rseq)) view.traps |= NG_RSEQ;
            if (ng_glibc_traps(__NR_clone3)) view.traps |= NG_CLONE3;
            if (view.traps && dl_iterate_phdr(ng_glibc_object, &view) < 0) {
                static const char msg[] = "NG: cannot prepare glibc thread ABI\n";
                ssize_t reported = write(STDERR_FILENO, msg, sizeof(msg) - 1);
                (void)reported;
            }
        }
    }
    errno = saved;
}
#endif
