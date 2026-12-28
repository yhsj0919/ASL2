#define _GNU_SOURCE
#include <dirent.h>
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

static int terminate_listed_children(FILE *children) {
    int pid;
    while (fscanf(children, "%d", &pid) == 1) {
        if (pid > 1 && kill(pid, SIGKILL) < 0 && errno != ESRCH) {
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

static int terminate_children(void) {
    FILE *children = fopen("/proc/thread-self/children", "re");
    if (children) return terminate_listed_children(children);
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
        if (kill((int)pid, SIGKILL) < 0 && errno != ESRCH) {
            int saved = errno;
            closedir(proc);
            errno = saved;
            return -1;
        }
    }
    closedir(proc);
    return 0;
}

static int restore_guest_environment(void) {
    const char *preload = getenv("NG_SESSION_LD_PRELOAD");
    const char *libraries = getenv("NG_SESSION_LD_LIBRARY_PATH");
    if (preload && setenv("LD_PRELOAD", preload, 1) < 0) return -1;
    if (libraries && setenv("LD_LIBRARY_PATH", libraries, 1) < 0) return -1;
    unsetenv("NG_SESSION_LD_PRELOAD");
    unsetenv("NG_SESSION_LD_LIBRARY_PATH");
    unsetenv("NG_SESSION_DISPLAY");
    unsetenv("NG_SESSION_DRIVER");
    unsetenv("NG_SESSION_RENDER_NODE");
    unsetenv("NG_SESSION_DMA_HEAP");
    unsetenv("NG_SESSION_CODEC");
    unsetenv("NG_SESSION_PIXBUF");
    return 0;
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
        if (supervised) close(ports[0]);
        if (private_namespaces) close(lifetime[1]);
        signal(SIGINT, SIG_DFL);
        signal(SIGQUIT, SIG_DFL);
        if ((private_namespaces || guard_host_broadcast() == 0) &&
            (!supervised || await_tree(ports[1]) == 0) &&
            (!private_namespaces || guard_namespace_init(lifetime[0]) == 0) &&
            sigprocmask(SIG_SETMASK, &previous, NULL) == 0 &&
            (!restricted || restrict_command(private_namespaces ? &state : NULL, command[0],
                                              &failure.unavailable, control, connected_tree) == 0) &&
            (!supervised || prepare_tree(ports[1], control, connected_tree) == 0) &&
            restore_guest_environment() == 0)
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

    while (!supervised) {
        int status;
        pid_t finished;
        while ((finished = waitpid(-1, &status, WNOHANG)) > 0) {
            if (finished == guest) {
                guest_done = 1;
                guest_status = status;
            }
        }
        if (finished < 0 && errno == ECHILD) break;
        if (finished < 0 && errno == EINTR) continue;
        if (finished < 0) return result(report, "REAP_FAILED", errno, 125);
        if ((guest_done || stopped) && terminate_children() < 0)
            return result(report, "REAP_FAILED", errno, 125);

        // A killed child can leave a new generation adopted by this subreaper.
        // Recheck after every notification, with a bounded interval during cleanup.
        const struct timespec recheck = {.tv_sec = 0, .tv_nsec = 20000000};
        int event = (guest_done || stopped)
                ? sigtimedwait(&watched, NULL, &recheck) : sigwaitinfo(&watched, NULL);
        if (event == SIGTERM || event == SIGHUP) {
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
    if (guest_done && WIFSIGNALED(guest_status))
        return result(report, "SIGNALED", WTERMSIG(guest_status), 128 + WTERMSIG(guest_status));
    if (guest_done && WIFEXITED(guest_status))
        return result(report, "EXITED", WEXITSTATUS(guest_status), WEXITSTATUS(guest_status));
    return result(report, "REAP_FAILED", ECHILD, 125);
}
