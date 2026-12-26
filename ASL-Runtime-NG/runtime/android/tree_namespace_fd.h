#pragma once
#include <sys/epoll.h>
#include <linux/nsfs.h>

/* A member, a pending child domain and each ownership/parent edge are
 * strong references. A read-only pipe end is a kernel lifetime ticket,
 * never a path in the rootfs or a host nsfs inode. Only the supervisor
 * holds the writer. POLLERR follows the last kernel reader, even if it
 * was held by an undelivered SCM_RIGHTS datagram or a killed process. */
struct ng_ns_object {
    int type, reader, writer, audit;
    uint64_t key;
    unsigned owner_uid, refs, mapped;
    int restricted;
    dev_t device;
    ino_t inode;
    struct ng_pid_domain *domain;
    struct ng_ns_object *parent, *owner, *next;
};

static struct ng_ns_object *ns_hold(struct ng_ns_object *o) {
    if (o) ++o->refs;
    return o;
}

static void ns_drop(struct ng_tree *tree, struct ng_ns_object *o) {
    if (o && !--o->refs) tree->ns_dirty = 1;
}

static void ns_unbind(struct ng_tree *tree, struct ng_ns_membership *m) {
    ns_drop(tree, m->future);
    ns_drop(tree, m->net);
    ns_drop(tree, m->pid);
    ns_drop(tree, m->user);
    *m = (struct ng_ns_membership){0};
}

static struct ng_ns_object *ns_create(struct ng_tree *tree, int type, uint64_t key,
        struct ng_ns_object *parent, struct ng_ns_object *owner, unsigned uid,
        struct ng_pid_domain *domain) {
    struct ng_ns_object *o = calloc(1, sizeof(*o));
    if (!o) return NULL;
    *o = (struct ng_ns_object){.type = type, .key = key, .reader = -1, .writer = -1, .audit = -1,
        .parent = ns_hold(parent), .owner = ns_hold(owner), .owner_uid = uid,
        .domain = domain, .next = tree->namespaces, .refs = 1};
    if (domain) ++domain->references;
    tree->namespaces = o;
    tree->ns_created++;
    return o;
}

/* Birth and unshare are serialized in the supervisor. Inherit the actual
 * object, including its original owner when only the user domain changes. */
static int ns_bind(struct ng_tree *tree, struct ng_task *task, const struct ng_task *creator,
                   struct ng_process *p) {
    if (!tree->ns_enabled) return 0;
    struct ng_ns_membership from = creator ? creator->ns : (struct ng_ns_membership){0};
    struct ng_ns_membership m = {0};
    if (from.user && task->user == from.user->key) m.user = ns_hold(from.user);
    else {
        m.user = ns_create(tree, CLONE_NEWUSER, task->user, from.user, NULL,
                           from.user ? p->uid : 0, NULL);
        if (m.user) m.user->mapped = task->mapped;
    }
    if (!m.user) goto failure;
    if (from.pid && from.pid->domain == p->domain) m.pid = ns_hold(from.pid);
    else if (from.future && from.future->domain == p->domain) m.pid = ns_hold(from.future);
    else m.pid = ns_create(tree, CLONE_NEWPID, p->domain->id, from.pid, m.user, 0, p->domain);
    if (!m.pid) goto failure;
    if (from.net && task->network == from.net->key) m.net = ns_hold(from.net);
    else {
        m.net = ns_create(tree, CLONE_NEWNET, task->network, NULL, m.user, 0, NULL);
        if (m.net) m.net->restricted = task->net_restricted;
    }
    if (!m.net) goto failure;
    if (m.net->restricted != task->net_restricted || m.user->mapped != task->mapped) {
        errno = EPROTO;
        goto failure;
    }
    if (task->children) {
        if (from.future && task->children == from.future->domain) m.future = ns_hold(from.future);
        else m.future = ns_create(tree, CLONE_NEWPID, task->children->id, m.pid, m.user, 0, task->children);
        if (!m.future) goto failure;
    }
    ns_unbind(tree, &task->ns);
    task->ns = m;
    return 0;
failure:
    ns_unbind(tree, &m);
    return -1;
}

static int ns_export(struct ng_ns_object *o, int *fd) {
    if (!o || !o->refs) return EPERM;
    if (o->reader < 0) {
        int pair[2];
        if (pipe2(pair, O_CLOEXEC | O_NONBLOCK)) return errno;
        struct stat st;
        if (fstat(pair[0], &st)) {
            int error = errno;
            close(pair[0]);
            close(pair[1]);
            return error;
        }
        o->reader = pair[0];
        o->writer = pair[1];
        o->device = st.st_dev;
        o->inode = st.st_ino;
    }
    *fd = o->reader;
    return 0;
}

static struct ng_ns_object *ns_subject(struct ng_tree *tree, int fd) {
    struct stat st;
    if (fd < 0 || fstat(fd, &st) || !S_ISFIFO(st.st_mode)) return NULL;
    int flags = fcntl(fd, F_GETFL);
    if (flags < 0 || (flags & (O_ACCMODE | O_PATH)) != O_RDONLY) return NULL;
    for (struct ng_ns_object *o = tree->namespaces; o; o = o->next)
        if (o->writer >= 0 && o->device == st.st_dev && o->inode == st.st_ino) return o;
    return NULL;
}

static int ns_visible(struct ng_ns_object *o, const struct ng_ns_object *view) {
    for (; o; o = o->parent)
        if (o == view) return 1;
    return 0;
}

static int ns_request(struct ng_tree *tree, pid_t sender, const struct ng_tree_request *q,
                      int subject, struct ng_ns_reply *reply, int *pass) {
    struct ng_task *caller = find_task(tree, q->tid);
    if (!caller || !caller->process || caller->process->leader != sender) return ESRCH;
    struct ng_ns_membership *m = &caller->ns;
    if (!m->user) return EOPNOTSUPP;
    struct ng_ns_object *o;
    if (q->operation == NG_TREE_NS_OPEN) {
        if (subject >= 0) return EINVAL;
        switch (q->pid) {
        case CLONE_NEWUSER: o = m->user; break;
        case CLONE_NEWPID: o = m->pid; break;
        case CLONE_NEWNET: o = m->net; break;
        default: return EINVAL;
        }
    } else {
        o = ns_subject(tree, subject);
        if (!o) return ENOTTY;
        switch (q->pid) {
        case NS_GET_NSTYPE:
            reply->type = o->type;
            return 0;
        case NS_GET_OWNER_UID:
            if (o->type != CLONE_NEWUSER) return EINVAL;
            reply->owner = o->owner_uid;
            if (m->user->parent && (!(m->user->mapped & NG_MAPPED_UID) ||
                                    reply->owner != caller->process->uid)) reply->owner = 65534;
            return 0;
        case NS_GET_PARENT:
            if (o->type == CLONE_NEWNET) return EINVAL;
            o = o->parent;
            break;
        case NS_GET_USERNS:
            o = o->type == CLONE_NEWUSER ? o->parent : o->owner;
            break;
        default: return ENOTTY;
        }
        if (!o || !ns_visible(o, o->type == CLONE_NEWPID ? m->pid : m->user)) return EPERM;
    }
    reply->type = o->type;
    return ns_export(o, pass);
}

static void ns_serve(struct ng_tree *tree, pid_t sender, const struct ng_tree_request *q,
                     int endpoint, int subject) {
    int pass = -1;
    struct ng_ns_reply reply = {0};
    reply.error = ns_request(tree, sender, q, subject, &reply, &pass);
    struct iovec data = {&reply, sizeof(reply)};
    struct msghdr msg = {.msg_iov = &data, .msg_iovlen = 1};
    union { struct cmsghdr align; char bytes[CMSG_SPACE(sizeof(int))]; } control = {0};
    if (!reply.error && pass >= 0) {
        msg.msg_control = control.bytes;
        msg.msg_controllen = sizeof(control.bytes);
        struct cmsghdr *hdr = CMSG_FIRSTHDR(&msg);
        hdr->cmsg_level = SOL_SOCKET;
        hdr->cmsg_type = SCM_RIGHTS;
        hdr->cmsg_len = CMSG_LEN(sizeof(int));
        memcpy(CMSG_DATA(hdr), &pass, sizeof(pass));
    }
    ssize_t sent = sendmsg(endpoint, &msg, MSG_DONTWAIT | MSG_NOSIGNAL);
    if (sent == sizeof(reply) && pass >= 0) tree->ns_exports++;
    if (reply.error || q->operation == NG_TREE_NS_OPEN)
        TREE_LOG("nsfd host=%d request=%#x type=%#x errno=%d", sender, q->pid, reply.type, reply.error);
}

/* Newest first, so that removing an edge can release its target in this
 * same pass. Arm the kernel wakeup only for objects held solely by FDs. */
static int ns_collect(struct ng_tree *tree) {
    for (struct ng_ns_object **link = &tree->namespaces; *link;) {
        struct ng_ns_object *o = *link;
        if (o->refs) { link = &o->next; continue; }
        if (o->writer >= 0) {
            int first = o->reader >= 0;
            if (first) { close(o->reader); o->reader = -1; }
            struct pollfd check = {.fd = o->writer};
            int n;
            do { n = poll(&check, 1, 0); } while (n < 0 && errno == EINTR);
            if (n < 0) return -1;
            if (!(check.revents & POLLERR)) {
                if (first) {
                    if (tree->ns_wait < 0) tree->ns_wait = epoll_create1(EPOLL_CLOEXEC);
                    struct epoll_event event = {.events = EPOLLERR};
                    if (tree->ns_wait < 0 || epoll_ctl(tree->ns_wait, EPOLL_CTL_ADD, o->writer, &event))
                        return -1;
                    tree->ns_deferred++;
                    TREE_LOG("nsfd pinned type=%#x key=%llu", o->type, (unsigned long long)o->key);
                }
                link = &o->next;
                continue;
            }
            close(o->writer);
            TREE_LOG("nsfd released type=%#x key=%llu", o->type, (unsigned long long)o->key);
        }
        if (o->audit >= 0) {
            epoll_ctl(tree->fs_listener, EPOLL_CTL_DEL, o->audit, NULL);
            close(o->audit);
        }
        ns_drop(tree, o->owner);
        ns_drop(tree, o->parent);
        release_domain(o->domain);
        *link = o->next;
        free(o);
        tree->ns_released++;
    }
    tree->ns_dirty = 0;
    return 0;
}

static void ns_finish(struct ng_tree *tree) {
    if (!tree->ns_enabled) return;
    TREE_LOG("nsfd complete created=%u released=%u exported=%u deferred=%u outstanding=%u",
             tree->ns_created, tree->ns_released, tree->ns_exports, tree->ns_deferred,
             tree->ns_created - tree->ns_released);
    if (tree->ns_wait >= 0) close(tree->ns_wait);
    /* No member survives the session. Outside recipients cannot join a
     * different tree. The supervisor process closes any remaining peers. */
}
