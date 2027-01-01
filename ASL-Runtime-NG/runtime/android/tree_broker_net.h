#pragma once

#include <linux/netlink.h>
#include <limits.h>
#include <netinet/in.h>
#include <pthread.h>
#include <stdatomic.h>
#include <sys/ioctl.h>
#include <sys/un.h>

/* 无 Landlock 的受监督会话。地址、消息和描述符均属于通知瞬间的调用者。
 * 从不在检查后 CONTINUE 让内核重新读取客体能改写的 sockaddr 或 msghdr。
 * 用户提供的 fd 编号只在 pidfd_getfd 中使用，不能直接传给监督器的系统调用。 */
#define NG_BROKER_DEFERRED LONG_MIN
enum { NG_NET_MAX_RIGHTS = 253, NG_NET_MAX_IOV = 1024, NG_NET_MAX_BYTES = 4 * 1024 * 1024 };
union ng_net_address {
    struct sockaddr_storage storage;
    struct sockaddr address;
    struct sockaddr_un local;
    struct sockaddr_nl netlink;
};

struct ng_net_call {
    int fd, pin, family;
    union ng_net_address name;
    socklen_t length;
};

static int ng_net_valid(int listener, uint64_t id) {
    return ioctl(listener, SECCOMP_IOCTL_NOTIF_ID_VALID, &id) == 0;
}

static int ng_net_restricted(const struct ng_tree *tree, const struct ng_task *t) {
    return tree->offline || (t->ns.net ? t->ns.net->restricted : t->net_restricted);
}

static int ng_net_duplicate(const struct ng_task *t, int number) {
    if (number < 0 || !t->process || t->process->pidfd < 0) return broker_fail(EBADF);
    int fd = syscall(SYS_pidfd_getfd, t->process->pidfd, number, 0);
    if (fd < 0) return -1;
    /* pidfd 指向组长，非组长可能已解除共享 fd 表。不能把另一张表上同号
     * 文件交给当前线程。拿不到调用线程的对应文件时保守拒绝。 */
    if (t->tid != t->process->leader) {
        struct stat held, requested;
        char path[80];
        snprintf(path, sizeof(path), "/proc/%d/fd/%d", t->tid, number);
        if (fstat(fd, &held) || stat(path, &requested) ||
            held.st_dev != requested.st_dev || held.st_ino != requested.st_ino ||
            (held.st_mode & S_IFMT) != (requested.st_mode & S_IFMT)) {
            close(fd);
            return broker_fail(EBADF);
        }
    }
    return fd;
}

static void ng_net_close(struct ng_net_call *call) {
    if (call->pin >= 0) close(call->pin);
    if (call->fd >= 0) close(call->fd);
}

static int ng_net_option(int fd, int name) {
    int value = -1;
    socklen_t len = sizeof(value);
    if (getsockopt(fd, SOL_SOCKET, name, &value, &len)) return -1;
    return len == sizeof(value) ? value : broker_fail(EINVAL);
}

/* 仅受信启动器的原始 cookie 与私有身份路径。绝不使用客体发送的 PID 或
 * SCM_CREDENTIALS。向这两处转发时必须保留真实发送者，由本树直接分发。 */
static int ng_net_private(const struct ng_net_call *call, const char *path) {
    const char *meta = getenv("NG_TREE_META");
    if (!meta || call->family != AF_UNIX) return 0;
    char *end;
    uint64_t cookie = strtoull(meta, &end, 10), actual = 0;
    if (!cookie || *end != ':' || end[1] != '/') return 0;
    if (path) return !strcmp(end + 1, path) && ng_net_option(call->fd, SO_TYPE) == SOCK_DGRAM;
    socklen_t length = sizeof(actual);
    return !getsockopt(call->fd, SOL_SOCKET, SO_COOKIE, &actual, &length) &&
           length == sizeof(actual) && actual == cookie;
}

/* 1 表示本树的只读身份请求，0 表示已经固定地址，失败返回 -errno。 */
static int ng_net_address(struct ng_tree *tree, struct ng_task *t, struct ng_net_call *call,
                          uint64_t source, unsigned length, int operation) {
    if (length > sizeof(call->name) || length < sizeof(sa_family_t)) return -EINVAL;
    if (broker_read(t->tid, source, &call->name, length)) return -errno;
    call->length = length;
    int family = call->name.address.sa_family;
    if (family == AF_UNSPEC && operation == SYS_connect &&
        (call->family == AF_INET || call->family == AF_INET6 || call->family == AF_UNIX))
        return 0;
    if (family != call->family) return -EAFNOSUPPORT;
    if (family == AF_INET || family == AF_INET6) return 0;
    if (family == AF_NETLINK) {
        /* 仅保留普通路由查询。代理者不能替来宾指定另一个用户态端口。 */
        if (length != sizeof(struct sockaddr_nl) ||
            ng_net_option(call->fd, SO_PROTOCOL) != NETLINK_ROUTE) return -EACCES;
        uint32_t pid = call->name.netlink.nl_pid;
        return !pid || (operation == SYS_bind && pid == (uint32_t)t->process->leader) ? 0 : -EACCES;
    }
    if (family != AF_UNIX) return -EAFNOSUPPORT;
    struct sockaddr_un *local = &call->name.local;
    size_t base = offsetof(struct sockaddr_un, sun_path);
    if (length > sizeof(*local)) return -EINVAL;
    /* 零长度会触发自动抽象绑定。抽象地址既没有受控父目录也没有 inode。 */
    if (length <= base || !local->sun_path[0]) return -EACCES;
    char path[sizeof(local->sun_path) + 1], leaf[NAME_MAX + 1];
    memcpy(path, local->sun_path, length - base);
    path[length - base] = 0;
    if (operation == SYS_sendmsg && ng_net_private(call, path)) return 1;
    if (ng_net_restricted(tree, t)) return -EPERM;
    int binding = operation == SYS_bind;
    int parent = broker_parent(tree, t->tid, AT_FDCWD, path, binding ? 1 : 2, leaf);
    if (parent < 0) return -errno;
    int n;
    if (binding) {
        /* bind 原子创建末级，不能预先解析不存在的文件。 */
        call->pin = parent;
        n = snprintf(local->sun_path, sizeof(local->sun_path), "/proc/self/fd/%d/%s", parent, leaf);
    } else {
        /* connect 和有目的地址的数据报需要固定末级 socket，不能只固定父目录
         * 后让对端用一个符号链接替换末级。引用一直保留到实际调用结束。 */
        call->pin = openat(parent, leaf, O_PATH | O_NOFOLLOW | O_CLOEXEC);
        int error = errno;
        close(parent);
        if (call->pin < 0) return -error;
        struct stat st;
        if (fstat(call->pin, &st)) return -errno;
        if (!S_ISSOCK(st.st_mode)) return -EACCES;
        n = snprintf(local->sun_path, sizeof(local->sun_path), "/proc/self/fd/%d", call->pin);
    }
    if (n < 0 || (size_t)n >= sizeof(local->sun_path)) return -ENAMETOOLONG;
    call->length = base + n + 1;
    return 0;
}

/* 阻塞 connect 可能在等待远端握手，或等待同一进程树中的服务 accept。
 * 绝不能在负责放行那个服务的主循环里等待，也不能对共享 fd 改 F_SETFL。
 * 工作线程只持有固定副本与通知号，绝不保留 task/tree 等可能退役的指针。 */
struct ng_net_pending {
    struct ng_net_call call;
    int listener;
    uint64_t id;
};
static atomic_uint ng_net_pending_count;

static void *ng_net_connect_worker(void *opaque) {
    struct ng_net_pending *job = opaque;
    if (ng_net_valid(job->listener, job->id)) {
        struct seccomp_notif_resp reply = {.id = job->id};
        if (connect(job->call.fd, &job->call.name.address, job->call.length)) reply.error = -errno;
        ioctl(job->listener, SECCOMP_IOCTL_NOTIF_SEND, &reply);
    }
    ng_net_close(&job->call);
    close(job->listener);
    free(job);
    atomic_fetch_sub(&ng_net_pending_count, 1);
    return NULL;
}

static long ng_net_defer(struct ng_net_call *call, int listener, uint64_t id) {
    if (atomic_fetch_add(&ng_net_pending_count, 1) >= 32) {
        atomic_fetch_sub(&ng_net_pending_count, 1);
        return -EAGAIN;
    }
    struct ng_net_pending *job = malloc(sizeof(*job));
    int error = ENOMEM;
    if (job) {
        *job = (struct ng_net_pending){.call = *call, .id = id,
            .listener = fcntl(listener, F_DUPFD_CLOEXEC, 3)};
        error = errno;
        if (job->listener >= 0) {
            pthread_t thread;
            error = pthread_create(&thread, NULL, ng_net_connect_worker, job);
            if (!error) {
                pthread_detach(thread);
                call->fd = call->pin = -1;
                return NG_BROKER_DEFERRED;
            }
            close(job->listener);
        }
        free(job);
    }
    atomic_fetch_sub(&ng_net_pending_count, 1);
    return -error;
}

/* 只解释固定快照中的 cmsg。SCM_RIGHTS 必须把客体编号全部换成本次取得的
 * 副本。未知凭据、嵌套的控制格式及超限数组都不能原样交给监督器。 */
struct ng_net_message {
    struct iovec data;
    struct msghdr local;
    union { struct cmsghdr align; unsigned char bytes[4096]; } control;
    int rights[NG_NET_MAX_RIGHTS];
    unsigned count;
};

static int ng_net_control(struct ng_task *t, int family, const struct msghdr *user,
                          struct ng_net_message *m) {
    size_t size = user->msg_controllen;
    if (!size) return 0;
    if (size < CMSG_LEN(0) || size > sizeof(m->control.bytes)) return -EINVAL;
    unsigned char *bytes = m->control.bytes;
    if (broker_read(t->tid, (uintptr_t)user->msg_control, bytes, size)) return -errno;
    m->local.msg_control = bytes;
    m->local.msg_controllen = size;
    for (size_t pos = 0; pos + CMSG_LEN(0) <= size;) {
        struct cmsghdr *c = (struct cmsghdr *)(bytes + pos);
        if (c->cmsg_len < CMSG_LEN(0) || c->cmsg_len > size - pos) return -EINVAL;
        size_t n = c->cmsg_len - CMSG_LEN(0);
        if (family == AF_UNIX && c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS) {
            if (!n || n % sizeof(int) || n / sizeof(int) > NG_NET_MAX_RIGHTS - m->count)
                return -EINVAL;
            for (size_t off = 0; off < n; off += sizeof(int)) {
                int guest;
                memcpy(&guest, CMSG_DATA(c) + off, sizeof(guest));
                int fd = ng_net_duplicate(t, guest);
                if (fd < 0) return -errno;
                m->rights[m->count++] = fd;
                memcpy(CMSG_DATA(c) + off, &fd, sizeof(fd));
            }
        } else if ((family != AF_INET && family != AF_INET6) ||
                   (c->cmsg_level != IPPROTO_IP && c->cmsg_level != IPPROTO_IPV6 &&
                    c->cmsg_level != IPPROTO_UDP)) return -EOPNOTSUPP;
        pos += CMSG_SPACE(n);
    }
    return 0;
}

static int ng_net_payload(struct ng_task *t, const struct msghdr *user, struct ng_net_message *m,
                          int inline_iov) {
    struct iovec vectors[NG_NET_MAX_IOV];
    size_t count = user->msg_iovlen;
    if (count > NG_NET_MAX_IOV) return -EMSGSIZE;
    if (inline_iov) vectors[0] = *user->msg_iov;
    else if (count && broker_read(t->tid, (uintptr_t)user->msg_iov, vectors, count * sizeof(*vectors)))
        return -errno;
    size_t total = 0;
    for (size_t i = 0; i < count; ++i) {
        if (vectors[i].iov_len > NG_NET_MAX_BYTES - total) return -EMSGSIZE;
        total += vectors[i].iov_len;
    }
    if (total) {
        m->data.iov_base = malloc(total);
        if (!m->data.iov_base) return -ENOMEM;
        m->data.iov_len = total;
        ssize_t copied = process_vm_readv(t->tid, &m->data, 1, vectors, count, 0);
        if (copied != (ssize_t)total) return -EFAULT;
    }
    m->local.msg_iov = &m->data;
    m->local.msg_iovlen = 1;
    return 0;
}

static long ng_net_send_one(struct ng_tree *tree, struct ng_task *t, struct ng_net_call *call,
                            const struct msghdr *user, int inline_iov, int flags,
                            int listener, uint64_t id) {
    int metadata = 0;
    struct ng_net_message m = {0};
    if (user->msg_name && user->msg_namelen) {
        metadata = ng_net_address(tree, t, call, (uintptr_t)user->msg_name, user->msg_namelen,
                                  inline_iov ? SYS_sendto : SYS_sendmsg);
        if (metadata < 0) return metadata;
        if (!metadata && ng_net_restricted(tree, t)) return -EPERM;
        m.local.msg_name = &call->name;
        m.local.msg_namelen = call->length;
    }
    int control = !m.local.msg_name && ng_net_private(call, NULL);
    long result = ng_net_payload(t, user, &m, inline_iov);
    if (!result) result = ng_net_control(t, call->family, user, &m);
    if (!result && !ng_net_valid(listener, id)) result = -ENOENT;
    if (!result && (metadata || control)) {
        struct ng_tree_request request;
        if (m.data.iov_len != sizeof(request) || !m.count || m.count > 2) result = -EINVAL;
        else {
            memcpy(&request, m.data.iov_base, sizeof(request));
            broker_tree_dispatch(tree, t->process->leader, request, m.rights[0],
                                 m.count == 2 ? m.rights[1] : -1, metadata);
            m.count = 0; /* 分发函数已接管两个副本。 */
            result = sizeof(request);
        }
    } else if (!result) {
        /* 对端也可能正在等本树的下一次通知。背压返回 EAGAIN，绝不在此阻塞
         * 整个监督器。客体指针生命周期结束前已复制，不能启用异步零拷贝发送。 */
#ifdef MSG_ZEROCOPY
        if (flags & MSG_ZEROCOPY) result = -EOPNOTSUPP;
        else
#endif
        {
            result = sendmsg(call->fd, &m.local, flags | MSG_DONTWAIT | MSG_NOSIGNAL);
            if (result < 0) result = -errno;
        }
    }
    while (m.count) close(m.rights[--m.count]);
    free(m.data.iov_base);
    return result;
}

static long ng_net_send(struct ng_tree *tree, struct ng_task *t, struct ng_net_call *call,
                        const struct seccomp_notif *q, int listener) {
    int nr = q->data.nr;
    if (nr == SYS_sendto) {
        struct iovec v = {(void *)(uintptr_t)q->data.args[1], q->data.args[2]};
        struct msghdr one = {.msg_iov = &v, .msg_iovlen = 1,
            .msg_name = (void *)(uintptr_t)q->data.args[4], .msg_namelen = q->data.args[5]};
        return ng_net_send_one(tree, t, call, &one, 1, q->data.args[3], listener, q->id);
    }
    int batch = nr == SYS_sendmmsg;
    unsigned count = batch ? (unsigned)q->data.args[2] : 1;
    int flags = q->data.args[batch ? 3 : 2];
    if (count > NG_NET_MAX_IOV) count = NG_NET_MAX_IOV;
    uint64_t base = q->data.args[1];
    if (batch && base > UINT64_MAX - count * sizeof(struct mmsghdr)) return -EFAULT;
    for (unsigned i = 0; i < count; ++i) {
        struct msghdr one;
        uint64_t addr = base + i * sizeof(struct mmsghdr);
        if (broker_read(t->tid, addr, &one, sizeof(one))) return i ? (long)i : -errno;
        long result = ng_net_send_one(tree, t, call, &one, 0, flags, listener, q->id);
        if (!batch || result < 0) return i ? (long)i : result;
        if (call->pin >= 0) { close(call->pin); call->pin = -1; }
        unsigned bytes = result;
        if (!ng_net_valid(listener, q->id) ||
            broker_write(t->tid, addr + offsetof(struct mmsghdr, msg_len), &bytes, sizeof(bytes)))
            return i ? (long)i : -EFAULT;
    }
    return count;
}

/* 父进程通过 SO_PASSCRED 收集子进程的真实 PID。代发会把所有子进程
 * 合并成监督器。只允许独占 fd 表的线程组长在已经连接、不能逐包改址的
 * Unix 通道上由内核直接发送。判断完全不依赖可改写的 msghdr。
 * broker_install 禁止跨组 CLONE_FILES，prepare_tree 禁止 clone3。
 * 数据报、共享表和新连接仍需固定快照并核验，不能仅依赖 msg_name 为空。 */
static int ng_net_fixed_peer(const struct ng_task *t, const struct ng_net_call *call) {
    if (call->family != AF_UNIX || t->process->threads != 1 ||
        t->tid != t->process->leader) return 0;
    int type = ng_net_option(call->fd, SO_TYPE);
    if (type != SOCK_STREAM && type != SOCK_SEQPACKET) return 0;
    struct sockaddr_un peer;
    socklen_t size = sizeof(peer);
    return !getpeername(call->fd, (struct sockaddr *)&peer, &size) &&
           size >= sizeof(peer.sun_family) && peer.sun_family == AF_UNIX;
}

static long broker_socket_call(struct ng_tree *tree, struct ng_task *t,
                               const struct seccomp_notif *q, int listener) {
    if (!t || t->tid != (pid_t)q->pid || !t->process || !ng_net_valid(listener, q->id))
        return -ESRCH;
    struct ng_net_call call = {.fd = ng_net_duplicate(t, (int)q->data.args[0]), .pin = -1};
    if (call.fd < 0) return -errno;
    int nr = q->data.nr;
    long result;
    call.family = ng_net_option(call.fd, SO_DOMAIN);
    if (call.family < 0) result = -errno;
    else if ((nr == SYS_sendmsg || nr == SYS_sendmmsg) && ng_net_fixed_peer(t, &call)) {
        struct seccomp_notif_resp reply = {.id=q->id, .flags=SECCOMP_USER_NOTIF_FLAG_CONTINUE};
        result = ioctl(listener, SECCOMP_IOCTL_NOTIF_SEND, &reply) ? -errno : NG_BROKER_DEFERRED;
    }
    else if (nr == SYS_sendto || nr == SYS_sendmsg || nr == SYS_sendmmsg)
        result = ng_net_send(tree, t, &call, q, listener);
    else if (nr != SYS_connect && nr != SYS_bind) result = -ENOSYS;
    else if (ng_net_restricted(tree, t)) result = -EPERM;
    else {
        result = ng_net_address(tree, t, &call, q->data.args[1], (unsigned)q->data.args[2], nr);
        if (!result && !ng_net_valid(listener, q->id)) result = -ENOENT;
        if (!result && nr == SYS_bind) {
            if (bind(call.fd, &call.name.address, call.length)) result = -errno;
        } else if (!result) {
            /* 即使此刻 fd 为非阻塞，别的线程也可能在 connect 前清除标志。
             * 让内核在工作线程按实际标志决定是否返回 EINPROGRESS。 */
            result = ng_net_defer(&call, listener, q->id);
        }
    }
    ng_net_close(&call);
    return result;
}
