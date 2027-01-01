#define _GNU_SOURCE
#include <dirent.h>
#include <arpa/inet.h>
#include <poll.h>
#include <sys/signalfd.h>
#include <time.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdio.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/wait.h>
#include <unistd.h>
#include "guest_namespaces.h"
#include "guest_tree.h"

/* In the host PID namespace kill(-1, sig) reaches Android and sibling
 * sessions before the kernel can return a permission error. pid_t is
 * 32-bit even when the caller passes a zero-extended register. */
static int guard_host_broadcast(void) {
    struct sock_filter code[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_kill, 0, 3),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, UINT32_MAX, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
    };
    struct sock_fprog prog = { .len = sizeof(code) / sizeof(code[0]), .filter = code };
    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) < 0) return -1;
    return prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &prog, 0, 0);
}

static int guard_namespace_init(int lifetime) {
    /* The parent is outside the PID namespace, so getppid cannot
     * detect its death here. EOF covers death before prctl. */
    if (prctl(PR_SET_PDEATHSIG, SIGKILL, 0, 0, 0) < 0) return -1;
    char unused;
    ssize_t count;
    do { count = read(lifetime, &unused, 1); } while (count < 0 && errno == EINTR);
    int error = errno;
    close(lifetime);
    if (count < 0 && error == EAGAIN) return 0;
    errno = count < 0 ? error : EPIPE;
    return -1;
}

struct start_error {
    int code;
    int unavailable;
};

static int result(int fd, const char *kind, int code, int exit_code) {
    if (fd >= 0) {
        dprintf(fd, "%s %d\n", kind, code);
        close(fd);
    }
    return exit_code;
}

static int terminate_listed_children(FILE *children, int sig) {
    int pid;
    while (fscanf(children, "%d", &pid) == 1) {
        if (pid > 1 && kill(pid, sig) < 0 && errno != ESRCH) {
            int saved = errno;
            fclose(children);
            errno = saved;
            return -1;
        }
    }
    fclose(children);
    return 0;
}

static int direct_child(int pid, int self) {
    char path[48], buffer[1024];
    snprintf(path, sizeof(path), "/proc/%d/stat", pid);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;
    ssize_t length = read(fd, buffer, sizeof(buffer) - 1);
    close(fd);
    if (length < 0) return 0;
    buffer[length] = 0;
    char *fields = strrchr(buffer, ')');
    int parent;
    return fields && sscanf(fields + 1, " %*c %d", &parent) == 1 && parent == self;
}

static int terminate_children(int sig) {
    FILE *children = fopen("/proc/thread-self/children", "re");
    if (children) return terminate_listed_children(children, sig);
    if (errno != ENOENT) return -1;

    // Some Android kernels omit the children file. Recheck PPid under our UID.
    DIR *proc = opendir("/proc");
    if (!proc) return -1;
    int self = getpid();
    struct dirent *entry;
    while ((entry = readdir(proc))) {
        char *end;
        long pid = strtol(entry->d_name, &end, 10);
        if (*end || pid <= 1 || pid > INT32_MAX || !direct_child((int)pid, self)) continue;
        if (kill((int)pid, sig) < 0 && errno != ESRCH) {
            int saved = errno;
            closedir(proc);
            errno = saved;
            return -1;
        }
    }
    closedir(proc);
    return 0;
}

// SO_PEERCRED 的普通用户映射必须有内核会话归属。不能接受调用方传来的
// SID，也不能依赖发行版安装 setsid 或通过 Bash、X11、输入法入口启动。
// 终端由 JNI 创建，保留其控制终端和作业控制。管道入口单独建立会话。
static int prepare_unix_session(int ordinary) {
    if (unsetenv("NG_UNIX_SESSION") < 0) return -1;
    const char *uid = getenv("NG_UID");
    if (!ordinary || !uid || !*uid || !strcmp(uid, "0")) return 0;
    pid_t sid = getsid(0);
    if (sid < 0) return -1;
    if (sid != getppid() || !isatty(STDIN_FILENO)) {
        sid = setsid();
        if (sid < 0) return -1;
    }
    char value[32];
    snprintf(value, sizeof(value), "%d", sid);
    return setenv("NG_UNIX_SESSION", value, 1);
}

static int restore_guest_environment(int connected_tree) {
    const char *preload = getenv("NG_SESSION_LD_PRELOAD");
    const char *libraries = getenv("NG_SESSION_LD_LIBRARY_PATH");
    // 两个隔离后端分别固定受监督库与可选的图形库。仅在授权结束后
    // 为客体加载器组合文件名，不对包含多条路径的字符串授予目录权限。
    const char *gbm = connected_tree ? getenv("NG_SESSION_GBM") : NULL;
    char combined[PATH_MAX * 2 + 2];
    if (gbm) {
        if (!preload || !getenv("NG_SESSION_DISPLAY") || !getenv("NG_SESSION_RENDER_NODE") ||
            gbm[0] != '/' || strpbrk(gbm, ": \t\n\r") ||
            snprintf(combined, sizeof(combined), "%s:%s", preload, gbm) >= (int)sizeof(combined))
            return -1;
        preload = combined;
    }
    if (preload && setenv("LD_PRELOAD", preload, 1) < 0) return -1;
    if (libraries && setenv("LD_LIBRARY_PATH", libraries, 1) < 0) return -1;
    unsetenv("NG_SESSION_LD_PRELOAD");
    unsetenv("NG_SESSION_LD_LIBRARY_PATH");
    unsetenv("NG_SESSION_DISPLAY");
    unsetenv("NG_SESSION_CHILD_AUDIT");
    unsetenv("NG_SESSION_DRIVER");
    unsetenv("NG_SESSION_ICD");
    unsetenv("NG_SESSION_GBM");
    unsetenv("NG_SESSION_RENDER_NODE");
    unsetenv("NG_SESSION_DMA_HEAP");
    unsetenv("NG_SESSION_CODEC");
    unsetenv("NG_SESSION_PIXBUF");
    return 0;
}

// 仅用于由 NG 启动的前台服务。保留监听队列，客户端到达才创建客体。
static int listen_local(const char *port) {
    char *end;
    long n = strtol(port, &end, 10);
    if (*end || n < 1024 || n > 65535) { errno = EINVAL; return -1; }
    int fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    int one = 1;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    struct sockaddr_in addr = {.sin_family=AF_INET, .sin_port=htons(n),
                               .sin_addr.s_addr=htonl(INADDR_LOOPBACK)};
    if (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) || listen(fd, 128)) return -1;
    return fd;
}

static long long clock_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000LL + t.tv_nsec / 1000000;
}

int main(int argc, char **argv) {
    if (argc < 3) return 125;
    int report = open(argv[1], O_WRONLY | O_TRUNC | O_CLOEXEC | O_NOFOLLOW);
    if (report < 0) return 125;
    int private_namespaces = !strcmp(argv[2], "--private-namespaces");
    int offline_tree = !strcmp(argv[2], "--supervised-tree");
    int connected_tree = !strcmp(argv[2], "--scoped-children");
    int control = offline_tree || connected_tree;
    int supervised = control || !strcmp(argv[2], "--managed-tree");
    int restricted = private_namespaces || control || !strcmp(argv[2], "--local-scope");
    char **command = argv + ((restricted || supervised) ? 3 : 2);
    if (!command[0]) return result(report, "START_FAILED", EINVAL, 125);

    sigset_t watched, previous;
    sigemptyset(&watched);
    sigaddset(&watched, SIGCHLD);
    sigaddset(&watched, SIGTERM);
    sigaddset(&watched, SIGHUP);
    if (sigprocmask(SIG_BLOCK, &watched, &previous) < 0 ||
        prctl(PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0) < 0 ||
        prctl(PR_SET_PDEATHSIG, SIGHUP, 0, 0, 0) < 0)
        return result(report, "START_FAILED", errno, 125);
    if (getppid() == 1) return result(report, "INTERRUPTED", SIGHUP, 125);
    // The guest shell owns interactive job control. The supervisor only handles lifecycle signals.
    signal(SIGINT, SIG_IGN);
    signal(SIGQUIT, SIG_IGN);

    int service = !supervised && !restricted && getenv("NG_SESSION_SERVICE") != NULL;
    int listener = -1, events = -1;
    if (service) {
        unsetenv("NG_SESSION_SERVICE");
        sigaddset(&watched, SIGUSR1);
        sigaddset(&watched, SIGUSR2);
        // Android 创建线程的信号掩码不能泄漏给服务。覆盖继承的忽略设置。
        if (sigprocmask(SIG_BLOCK, &watched, NULL) < 0)
            return result(report,"START_FAILED",errno,125);
        const int forwarded[] = { SIGUSR1, SIGUSR2, SIGHUP, SIGTERM, SIGCHLD };
        for (unsigned i=0; i<sizeof(forwarded)/sizeof(forwarded[0]); i++) {
            signal(forwarded[i], SIG_DFL);
            sigdelset(&previous, forwarded[i]);
        }
        const char *port = getenv("NG_SESSION_LISTEN");
        if (port) {
            listener = listen_local(port);
            events = signalfd(-1, &watched, SFD_CLOEXEC);
            if (listener < 0 || events < 0) return result(report,"START_FAILED",errno,125);
            unsetenv("NG_SESSION_LISTEN");
        }
    }
    int rapid = 0;
    long long last = 0;
again:
    if (listener >= 0) {
        struct pollfd fds[] = {{listener,POLLIN,0},{events,POLLIN,0}};
        int n;
        do { n = poll(fds, 2, -1); } while (n < 0 && errno == EINTR);
        if (n < 0) return result(report,"START_FAILED",errno,125);
        if (fds[1].revents) {
            struct signalfd_siginfo si;
            if (read(events,&si,sizeof(si)) != sizeof(si)) return result(report,"START_FAILED",errno,125);
            if (si.ssi_signo == SIGTERM || si.ssi_signo == SIGHUP) return result(report,"STOPPED",si.ssi_signo,0);
            goto again;
        }
        if (!(fds[0].revents & POLLIN)) return result(report,"START_FAILED",EIO,125);
        long long now = clock_ms();
        rapid = now-last < 200 ? rapid+1 : 0;
        last = now;
        if (rapid > 10) return result(report,"START_FAILED",EAGAIN,125);
    }
    struct namespace_state state;
    struct start_error failure = {0};
    if (private_namespaces && prepare_namespaces(&state, &failure.unavailable) < 0)
        return result(report, failure.unavailable ? "ISOLATION_UNAVAILABLE" : "START_FAILED", errno, 125);
    int exec_status[2];
    if (pipe2(exec_status, O_CLOEXEC) < 0) return result(report, "START_FAILED", errno, 125);
    int lifetime[2] = {-1, -1};
    if (private_namespaces && pipe2(lifetime, O_CLOEXEC | O_NONBLOCK) < 0)
        return result(report, "START_FAILED", errno, 125);
    int ports[2] = {-1, -1};
    if (supervised && socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, ports) < 0)
        return result(report, "START_FAILED", errno, 125);
    struct sockaddr_un address = {0};
    int identity = -1;
    if (connected_tree) {
        if (broker_prepare(command[0]) < 0)
            return result(report, "ISOLATION_UNAVAILABLE", errno, 125);
        identity = identity_endpoint(argv[1], ports[1], &address);
        if (identity < 0) return result(report, "START_FAILED", errno, 125);
    }
    pid_t guest = fork();
    if (guest < 0) {
        int error = errno;
        if (identity >= 0) unlink(address.sun_path);
        return result(report, "START_FAILED", error, 125);
    }
    if (guest == 0) {
        if (identity >= 0) close(identity);
        close(exec_status[0]);
        close(report);
        if (service && setpgid(0,0) < 0) _exit(125);
        if (listener >= 0) {
            char pid[32];
            snprintf(pid,sizeof(pid),"%d",getpid());
            if (dup2(listener,3) < 0 || fcntl(3,F_SETFD,0) < 0 ||
                setenv("LISTEN_PID",pid,1) || setenv("LISTEN_FDS","1",1)) _exit(125);
        }
        if (supervised) close(ports[0]);
        if (private_namespaces) close(lifetime[1]);
        signal(SIGINT, SIG_DFL);
        signal(SIGQUIT, SIG_DFL);
        if (prepare_unix_session(!restricted && !supervised && !service) == 0 &&
            (private_namespaces || guard_host_broadcast() == 0) &&
            (!supervised || await_tree(ports[1]) == 0) &&
            (!private_namespaces || guard_namespace_init(lifetime[0]) == 0) &&
            sigprocmask(SIG_SETMASK, &previous, NULL) == 0 &&
            (!restricted || restrict_command(private_namespaces ? &state : NULL, command[0],
                                              &failure.unavailable, control, connected_tree, broker.active) == 0) &&
            (!supervised || prepare_tree(ports[1], control, connected_tree) == 0) &&
            restore_guest_environment(connected_tree) == 0)
            execv(command[0], command);
        failure.code = errno;
        while (write(exec_status[1], &failure, sizeof(failure)) < 0 && errno == EINTR) {}
        _exit(126);
    }
    if (private_namespaces) close(lifetime[0]);
    close(exec_status[1]);
    int guest_status = 0;
    int stopped = 0;
    int guest_done = 0;
    if (supervised) {
        close(ports[1]);
        int watched_ok = watch_tree(guest, ports[0], identity, &watched, offline_tree, control, &guest_status, &stopped);
        int error = errno;
        if (identity >= 0) {
            close(identity);
            if (unlink(address.sun_path) && errno != ENOENT && watched_ok == 0)
                return result(report, "REAP_FAILED", errno, 125);
        }
        if (watched_ok < 0) return result(report, "REAP_FAILED", error, 125);
        guest_done = 1;
    }
    ssize_t received;
    do { received = read(exec_status[0], &failure, sizeof(failure)); }
    while (received < 0 && errno == EINTR);
    close(exec_status[0]);

    long long deadline = 0;
    while (!supervised) {
        int status;
        pid_t finished;
        while ((finished = waitpid(-1, &status, WNOHANG)) > 0) {
#ifdef NG_QA_REAP_TRACE
            // 桌面会话会收养脱离原父进程的网页宿主。仅诊断构建记录回收结果，
            // 区分正常退出、信号终止和空间清理，不采集命令行、网址或账号信息。
            if (WIFEXITED(status) || WIFSIGNALED(status))
                TREE_LOG("reap session=%d pid=%d exit=%d signal=%d stopping=%d",
                         guest, finished, WIFEXITED(status) ? WEXITSTATUS(status) : -1,
                         WIFSIGNALED(status) ? WTERMSIG(status) : 0, !!(guest_done || stopped));
#endif
            if (finished == guest) {
                guest_done = 1;
                guest_status = status;
            }
        }
        if (finished < 0 && errno == ECHILD) break;
        if (finished < 0 && errno == EINTR) continue;
        if (finished < 0) return result(report, "REAP_FAILED", errno, 125);
        // 先向独立服务进程组转发 TERM。主进程退出后由 subreaper 收养脱组后代。
        if (service && !deadline && (guest_done || stopped)) {
            deadline = clock_ms() + 2000;
            if (!guest_done && kill(-guest, SIGTERM) < 0 && errno == ESRCH) kill(guest, SIGTERM);
            if (guest_done && terminate_children(SIGTERM) < 0) return result(report,"REAP_FAILED",errno,125);
        }
        if ((guest_done || stopped) && (!service || clock_ms() >= deadline) && terminate_children(SIGKILL) < 0)
            return result(report, "REAP_FAILED", errno, 125);

        // A killed child can leave a new generation adopted by this subreaper.
        // Recheck after every notification, with a bounded interval during cleanup.
        const struct timespec recheck = {.tv_sec = 0, .tv_nsec = 20000000};
        int event = (guest_done || stopped)
                ? sigtimedwait(&watched, NULL, &recheck) : sigwaitinfo(&watched, NULL);
        if (service && (event == SIGUSR1 || event == SIGUSR2 || (event == SIGHUP && getppid() != 1))) {
            if (!guest_done && !stopped) kill(guest, event);
        } else if (event == SIGTERM || event == SIGHUP) {
            if (!stopped) stopped = event;
        } else if (event < 0 && errno != EINTR && errno != EAGAIN) {
            return result(report, "REAP_FAILED", errno, 125);
        }
    }
    if (received == sizeof(failure))
        return result(report, failure.unavailable ? "ISOLATION_UNAVAILABLE" : "START_FAILED",
                      failure.code, 126);
    if (received != 0) return result(report, "START_FAILED", EIO, 126);
    if (stopped) return result(report, stopped == SIGTERM ? "STOPPED" : "INTERRUPTED",
                               stopped, 128 + stopped);
    if (listener >= 0 && !stopped && guest_done && WIFEXITED(guest_status) && !WEXITSTATUS(guest_status)) goto again;
    if (guest_done && WIFSIGNALED(guest_status))
        return result(report, "SIGNALED", WTERMSIG(guest_status), 128 + WTERMSIG(guest_status));
    if (guest_done && WIFEXITED(guest_status))
        return result(report, "EXITED", WEXITSTATUS(guest_status), WEXITSTATUS(guest_status));
    return result(report, "REAP_FAILED", ECHILD, 125);
}
