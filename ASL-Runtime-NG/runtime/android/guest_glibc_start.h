/* NG / ARM64 glibc 引导。由 build-launcher.py 插在 ddexec 的 sys6 之后。
 * ld.so 建立 TLS 时，LD_PRELOAD 的构造器还没有运行。Android 对不支持的
 * ABI 可发 SIGSYS。只把下面三个内核拒绝转换为 libc 能处理的 ENOSYS。
 * 不重试被拒绝的调用，不改变 Android 的过滤规则，不扫描或改写客体代码。
 */
#include <signal.h>
#include <sys/ucontext.h>
#include <asm/unistd.h>
#include <errno.h>

#if !defined(__aarch64__)
#error Only ARM64 signal frames are supported
#endif

/* freestanding 的启动器直接使用内核 ABI，不能用 Bionic 的 struct sigaction。 */
struct ng_kernel_action {
    void (*handler)(int, siginfo_t *, void *);
    unsigned long flags;
    void (*restorer)(void);
    unsigned long mask;
};
_Static_assert(sizeof(struct ng_kernel_action) == 32, "arm64 rt_sigaction");

static void ng_early_sigsys(int sig, siginfo_t *info, void *opaque) {
    if (sig == SIGSYS && info && info->si_code == 1 /* SYS_SECCOMP */ &&
        info->si_errno == 0 && info->si_arch == 0xc00000b7U &&
        (info->si_syscall == __NR_set_robust_list || info->si_syscall == __NR_rseq ||
         info->si_syscall == __NR_clone3)) {
        /* ARM64 的同步异常返回地址已经在 svc 之后，不要再跳一条指令。 */
        ((ucontext_t *)opaque)->uc_mcontext.regs[0] = (unsigned long)-ENOSYS;
        return;
    }
    /* 其他来源保持 exec 后的默认 SIGSYS 语义。包括 kill/raise 和其他
     * 过滤器的私有事件。信号在本处理器内被阻塞，返回时按默认动作递送。 */
    struct ng_kernel_action reset = {0};
    if (!sys6(__NR_rt_sigaction, SIGSYS, (long)&reset, 0, sizeof(reset.mask), 0, 0) &&
        !sys6(__NR_tgkill, sys6(__NR_getpid, 0, 0, 0, 0, 0, 0),
              sys6(__NR_gettid, 0, 0, 0, 0, 0, 0), SIGSYS, 0, 0, 0)) return;
    sys6(__NR_exit_group, 128 + SIGSYS, 0, 0, 0, 0, 0);
}

static int ng_early_glibc(void) {
    /* freestanding static PIE 由内核直接进入 _start，无动态链接器执行
     * RELATIVE 重定位。强制在运行时取地址，不能复制含指针的常量表。 */
    void (*handler)(int, siginfo_t *, void *) = ng_early_sigsys;
    __asm__ volatile("" : "+r"(handler));
    const struct ng_kernel_action action = {handler, SA_SIGINFO, 0, 0};
    unsigned long bit = 1UL << (SIGSYS - 1);
    /* posix_spawn 的子进程可能继承了临时屏蔽集。这里只解除 NG 为
     * glibc 保留的 SIGSYS。动态兼容模块装入后由其正式信号处理器接管。 */
    return sys6(__NR_rt_sigaction, SIGSYS, (long)&action, 0, sizeof(bit), 0, 0) ||
           sys6(__NR_rt_sigprocmask, SIG_UNBLOCK, (long)&bit, 0, sizeof(bit), 0, 0);
}
