#pragma once
#include "tree_protocol.h"
#include <errno.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/time.h>
#include <unistd.h>

#ifdef NG_SCOPED_ABI
#include <sys/un.h>
/* Some programs implement getenv() using their own variables. Capture the
 * inherited descriptor before their main() changes that environment. */
static char ng_initial_port[12];
static char ng_tree_meta[sizeof(((struct sockaddr_un *)0)->sun_path) + 24];
/* Losing the inherited capability is permanent. The only remaining writes
 * are further user or PID isolation, immutable self-map and deny-setgroups. Never
 * reconnect the control channel or obtain a namespace fd via this ABI. */
static int ng_local_identity(enum ng_tree_op op, pid_t arg, struct ng_tree_reply *out) {
    memset(out, 0, sizeof(*out));
    if (op == NG_TREE_CHILD_NUMBER || op == NG_TREE_CHILD_TARGET || op == NG_TREE_CHILD_REAP) {
        long value = syscall(SYS_prctl, NG_SELF_CONTROL, op, (unsigned)arg, 0UL, 0UL);
        if (value < 0) return -1;
        if (op == NG_TREE_CHILD_TARGET) out->native = value;
        else out->pid = value;
        return 0;
    }
    if (op != NG_TREE_SELF)
        return syscall(SYS_prctl, NG_SELF_CONTROL, op, (unsigned)arg, 0UL, 0UL);
    if (arg) { errno = EPERM; return -1; }
    for (int attempt = 0; attempt < 4; ++attempt) {
#define NG_READ_FIELD(dest, field) do { \
        long val = syscall(SYS_prctl, NG_SELF_CONTROL, NG_TREE_SELF, field, 0UL, 0UL); \
        if (val < 0) return -1; \
        (dest) = val; \
    } while (0)
        unsigned check;
        NG_READ_FIELD(out->mapped, NG_ID_STATE);
        NG_READ_FIELD(out->uid, NG_ID_UID);
        NG_READ_FIELD(out->gid, NG_ID_GID);
        NG_READ_FIELD(out->pid, NG_ID_PID);
        NG_READ_FIELD(out->parent, NG_ID_PARENT);
        NG_READ_FIELD(out->depth, NG_ID_DEPTH);
        NG_READ_FIELD(out->scope, NG_ID_SCOPE);
        NG_READ_FIELD(out->network, NG_ID_NETWORK);
        NG_READ_FIELD(out->generation, NG_ID_GENERATION);
        NG_READ_FIELD(out->user_scope, NG_ID_USER);
        NG_READ_FIELD(out->guest_view, NG_ID_VIEW);
        NG_READ_FIELD(check, NG_ID_STATE);
        if (check == out->mapped) return 0;
#undef NG_READ_FIELD
    }
    errno = EAGAIN;
    return -1;
}
__attribute__((constructor(102))) static void ng_capture_port(int argc, char **argv, char **env) {
    (void)argc;
    (void)argv;
    for (; env && *env; ++env) {
        if (!strncmp(*env, "NG_TREE_FD=", 11)) {
            size_t n = strnlen(*env + 11, sizeof(ng_initial_port));
            if (n < sizeof(ng_initial_port)) memcpy(ng_initial_port, *env + 11, n + 1);
        } else if (!strncmp(*env, "NG_TREE_META=", 13)) {
            size_t n = strnlen(*env + 13, sizeof(ng_tree_meta));
            if (n < sizeof(ng_tree_meta)) memcpy(ng_tree_meta, *env + 13, n + 1);
        }
    }
}
#endif

/* A private reply endpoint per request allows concurrent descendants to
 * share the inherited request port without consuming one another's replies. */
static int ng_tree_exchange_request(enum ng_tree_op op, pid_t pid, void *reply, size_t capacity,
                                    int subject, int *result, pid_t subject_tid) {
    if (result) *result = -1;
    int observed = op == NG_TREE_NS_OBSERVED ? errno : 0;
#ifdef NG_SCOPED_ABI
    const char *value = ng_initial_port;
#else
    const char *value = getenv("NG_TREE_FD");
#endif
    char *end;
    long port = strtol(value ? value : "", &end, 10);
    if (*end || port < 3 || port > INT32_MAX) port = -1;
    int metadata = -1;
    struct msghdr msg = {0};
#ifdef NG_SCOPED_ABI
    struct sockaddr_un address = {.sun_family = AF_UNIX};
    uint64_t actual = 0, expected = strtoull(ng_tree_meta, &end, 10);
    socklen_t len = sizeof(actual);
    if (!expected || *end != ':' || end[1] != '/' || strlen(end + 1) >= sizeof(address.sun_path)) {
        errno = EPROTO;
        return -1;
    }
    /* Never send SCM_RIGHTS to an unrelated file occupying the same number.
     * After close only self metadata and the verified self FD directory
     * are available. Never send a guest directory to the metadata path. */
    if (port < 0 || getsockopt(port, SOL_SOCKET, SO_COOKIE, &actual, &len) || actual != expected) {
        if (!result && subject < 0 && capacity == sizeof(struct ng_tree_reply) &&
            (op == NG_TREE_CHILD_NUMBER || op == NG_TREE_CHILD_TARGET || op == NG_TREE_CHILD_REAP ||
             op == NG_TREE_SELF || op == NG_TREE_GUEST_UNSHARE || op == NG_TREE_MAP_UID ||
             op == NG_TREE_GUEST_CLONE || op == NG_TREE_CANCEL_CLONE ||
             op == NG_TREE_MAP_GID || op == NG_TREE_DENY_GROUPS))
            return ng_local_identity(op, pid, reply);
        if (op == NG_TREE_SELF_FDS && subject < 0 && pid >= 0 && result) {
            // pid 字段仅传调用方已有的 proc 目录编号，服务端按凭据核对。
        } else if ((op != NG_TREE_SELF && op != NG_TREE_STATUS && op != NG_TREE_GUEST_STATUS) || pid) {
            errno = ENOTCONN;
            return -1;
        }
        strcpy(address.sun_path, end + 1);
        msg.msg_name = &address;
        msg.msg_namelen = sizeof(address);
    }
#else
    if (port < 0) { errno = ENOTCONN; return -1; }
#endif
    int pair[2];
    if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, pair) < 0) return -1;
    struct timeval timeout = {.tv_sec = 3};
    if (setsockopt(pair[0], SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout))) {
        int error = errno;
        close(pair[0]);
        close(pair[1]);
        errno = error;
        return -1;
    }
    struct ng_tree_request request = {.operation = op, .pid = pid, .tid = syscall(SYS_gettid),
                                      .observed_errno = observed};
    if (op == NG_TREE_TASK_COMM) request.subject_tid = subject_tid;
    struct iovec data = {&request, sizeof(request)};
    int rights[2] = {pair[1], subject};
    size_t bytes = subject < 0 ? sizeof(int) : sizeof(rights);
    union { struct cmsghdr align; char bytes[CMSG_SPACE(2 * sizeof(int))]; } control = {0};
    msg.msg_iov = &data;
    msg.msg_iovlen = 1;
    msg.msg_control = control.bytes;
    msg.msg_controllen = CMSG_SPACE(bytes);
    struct cmsghdr *header = CMSG_FIRSTHDR(&msg);
    header->cmsg_level = SOL_SOCKET;
    header->cmsg_type = SCM_RIGHTS;
    header->cmsg_len = CMSG_LEN(bytes);
    memcpy(CMSG_DATA(header), rights, bytes);
    if (msg.msg_name) {
        metadata = socket(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0);
        if (metadata < 0) {
            int saved = errno;
            close(pair[0]);
            close(pair[1]);
            errno = saved;
            return -1;
        }
        port = metadata;
    }
    ssize_t sent;
    do { sent = sendmsg((int)port, &msg, MSG_NOSIGNAL | MSG_DONTWAIT); } while (sent < 0 && errno == EINTR);
    int error = sent < 0 ? errno : EPROTO;
    if (metadata >= 0) close(metadata);
    close(pair[1]);
    if (sent == sizeof(request)) {
        ssize_t count;
        if (result) {
            struct iovec out = {reply, capacity};
            struct msghdr incoming = {.msg_iov = &out, .msg_iovlen = 1,
                .msg_control = control.bytes, .msg_controllen = sizeof(control.bytes)};
            do { count = recvmsg(pair[0], &incoming, MSG_TRUNC | MSG_CMSG_CLOEXEC); }
            while (count < 0 && errno == EINTR);
            if (count < 0) error = errno;
            else {
                if (count == (ssize_t)capacity && !(incoming.msg_flags & (MSG_TRUNC | MSG_CTRUNC)))
                    memcpy(&error, reply, sizeof(error));
                for (struct cmsghdr *c = CMSG_FIRSTHDR(&incoming); c; c = CMSG_NXTHDR(&incoming, c)) {
                    if (c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_RIGHTS) continue;
                    int *fds = (int *)CMSG_DATA(c);
                    size_t n = (c->cmsg_len - CMSG_LEN(0)) / sizeof(int);
                    for (size_t i = 0; i < n; ++i) {
                        if (*result < 0) *result = fds[i];
                        else { close(fds[i]); error = EPROTO; }
                    }
                }
                if (!error && *result < 0) error = EPROTO;
                if (error && *result >= 0) { close(*result); *result = -1; }
            }
        } else {
            do { count = recv(pair[0], reply, capacity, MSG_TRUNC); } while (count < 0 && errno == EINTR);
            if (count == (ssize_t)capacity) memcpy(&error, reply, sizeof(error));
            else if (count < 0) error = errno;
        }
    }
    close(pair[0]);
    if (!error) return 0;
    errno = error;
    return -1;
}

static inline int ng_tree_exchange_fd(enum ng_tree_op op, pid_t pid, void *reply, size_t capacity,
                                      int subject, int *result) {
    return ng_tree_exchange_request(op, pid, reply, capacity, subject, result, 0);
}

static inline int ng_tree_exchange(enum ng_tree_op op, pid_t pid, void *reply, size_t capacity) {
    return ng_tree_exchange_fd(op, pid, reply, capacity, -1, NULL);
}

static inline int ng_tree_call(enum ng_tree_op op, pid_t pid, struct ng_tree_reply *reply) {
    return ng_tree_exchange(op, pid, reply, sizeof(*reply));
}
