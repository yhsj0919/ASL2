// 普通账户执行。受 NG 监督时无参数，独立对照传 --untransformed 宿主UID 宿主GID。
// cc -O2 -Wall -Wextra -Werror session-peer.c -o session-peer
#define _GNU_SOURCE
#include <errno.h>
#include <limits.h>
#include <signal.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>

static uid_t uid;
static gid_t gid;
static int passcred = 1;
static const struct timeval timeout = {.tv_sec = 6};

static int check(const char *kind, pid_t expected, struct ucred actual) {
    int ok = actual.pid == expected && actual.uid == uid && actual.gid == gid;
    fprintf(stderr, "%s %s local=%d sid=%d peer=%d/%u/%u expected=%d/%u/%u\n",
            ok ? "OK" : "FAIL", kind, getpid(), getsid(0), actual.pid, actual.uid,
            actual.gid, expected, uid, gid);
    return !ok;
}

static int enable(int fd) {
    if (setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout)) ||
        setsockopt(fd, SOL_SOCKET, SO_PASSCRED, &passcred, sizeof(passcred))) {
        perror("setsockopt"); return 1;
    }
    return 0;
}

static int exchange(int fd, pid_t expected) {
    struct ucred peer;
    socklen_t len = sizeof(peer);
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &len) || len != sizeof(peer)) {
        perror("SO_PEERCRED"); return 1;
    }
    int failed = check("SO_PEERCRED", expected, peer);
    union { struct cmsghdr align; unsigned char data[CMSG_SPACE(sizeof(struct ucred))]; } control = {0};
    char byte = 'p';
    struct iovec vec = {.iov_base = &byte, .iov_len = 1};
    struct msghdr msg = {.msg_iov = &vec, .msg_iovlen = 1,
        .msg_control = control.data, .msg_controllen = sizeof(control.data)};
    struct cmsghdr *c = CMSG_FIRSTHDR(&msg);
    c->cmsg_level = SOL_SOCKET;
    c->cmsg_type = SCM_CREDENTIALS;
    c->cmsg_len = CMSG_LEN(sizeof(struct ucred));
    struct ucred own = {.pid = getpid(), .uid = getuid(), .gid = getgid()};
    memcpy(CMSG_DATA(c), &own, sizeof(own));
    if (sendmsg(fd, &msg, MSG_NOSIGNAL) != 1) { perror("sendmsg"); return 1; }
    memset(&control, 0, sizeof(control));
    byte = 0;
    if (recvmsg(fd, &msg, 0) != 1 || byte != 'p' || (msg.msg_flags & MSG_CTRUNC)) {
        perror("recvmsg"); return 1;
    }
    c = CMSG_FIRSTHDR(&msg);
    if (!c || c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_CREDENTIALS ||
        c->cmsg_len != CMSG_LEN(sizeof(peer))) {
        fprintf(stderr, "FAIL missing SCM_CREDENTIALS pid=%d\n", getpid()); return 1;
    }
    memcpy(&peer, CMSG_DATA(c), sizeof(peer));
    return failed | check("SCM_CREDENTIALS", expected, peer);
}

static int client(const struct sockaddr_un *addr, socklen_t len, pid_t server) {
    alarm(10);
    if (setsid() != getpid()) { perror("setsid"); return 1; }
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0 || connect(fd, (const struct sockaddr *)addr, len)) { perror("connect"); return 1; }
    // 父进程回收中间进程后才发起交换。双方检查完成前不退出，避免误测死进程。
    char start;
    if (enable(fd) || write(fd, "r", 1) != 1 ||
        read(fd, &start, 1) != 1 || start != 's') { perror("start"); return 1; }
    int failed = exchange(fd, server);
    char result = failed ? 'f' : 'o';
    if (write(fd, &result, 1) != 1 || read(fd, &start, 1) != 1) return 1;
    close(fd);
    return failed;
}

static int run(int listenfd, const struct sockaddr_un *addr, socklen_t len) {
    int report[2];
    if (pipe(report)) { perror("pipe"); return 1; }
    pid_t server = getpid(), child = fork();
    if (child < 0) { perror("fork"); return 1; }
    if (!child) {
        close(listenfd);
        close(report[0]);
        pid_t grandchild = fork();
        if (grandchild < 0) { perror("second fork"); _exit(1); }
        if (grandchild) _exit(write(report[1], &grandchild, sizeof(grandchild)) != sizeof(grandchild));
        close(report[1]);
        _exit(client(addr, len, server));
    }
    close(report[1]);
    int status;
    pid_t peer;
    if (waitpid(child, &status, 0) != child || status ||
        read(report[0], &peer, sizeof(peer)) != sizeof(peer)) {
        fprintf(stderr, "FAIL intermediate process\n"); return 1;
    }
    close(report[0]);
    int fd = accept(listenfd, NULL, NULL);
    char ready;
    if (fd < 0 || enable(fd) || read(fd, &ready, 1) != 1 ||
        ready != 'r' || write(fd, "s", 1) != 1) { perror("accept/start"); return 1; }
    int failed = exchange(fd, peer);
    char result;
    if (read(fd, &result, 1) != 1 || result != 'o' || write(fd, "a", 1) != 1) failed = 1;
    close(fd);
    return failed;
}

static unsigned parse_id(const char *s) {
    char *end;
    unsigned long id = strtoul(s, &end, 10);
    if (end == s || *end || id >= UINT_MAX) { fprintf(stderr, "invalid ID\n"); exit(2); }
    return (unsigned)id;
}

int main(int argc, char **argv) {
    uid = getuid(); gid = getgid();
    if (!uid) { fprintf(stderr, "run as a normal guest user\n"); return 2; }
    if (argc == 4 && !strcmp(argv[1], "--untransformed")) {
        uid = parse_id(argv[2]);
        gid = parse_id(argv[3]);
    } else if (argc != 1) { fprintf(stderr, "usage: %s [--untransformed UID GID]\n", argv[0]); return 2; }
    signal(SIGPIPE, SIG_IGN);
    char dir[] = "/tmp/ngpXXXXXX";
    if (!mkdtemp(dir)) { perror("mkdtemp"); return 1; }
    struct sockaddr_un addr = {.sun_family = AF_UNIX};
    snprintf(addr.sun_path, sizeof(addr.sun_path), "%s/s", dir);
    socklen_t len = offsetof(struct sockaddr_un, sun_path) + strlen(addr.sun_path) + 1;
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    int failed = 1;
    if (fd < 0 || setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout)) ||
        bind(fd, (const struct sockaddr *)&addr, len)) perror("bind");
    else {
        if (listen(fd, 1)) perror("listen");
        else failed = run(fd, &addr, len);
        if (unlink(addr.sun_path)) { perror("unlink"); failed = 1; }
    }
    if (fd >= 0) close(fd);
    if (rmdir(dir)) { perror("rmdir"); failed = 1; }
    puts(failed ? "FAIL session-peer" : "PASS session-peer");
    return failed;
}
