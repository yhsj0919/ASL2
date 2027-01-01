#pragma once

#include "tree_protocol.h"
#include "tree_alias.h"
#include <android/log.h>
#include <poll.h>
#include <sys/ptrace.h>
#include <sys/uio.h>
#include <linux/elf.h>
#include <sys/signalfd.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <time.h>
#include "../inode/static-entries.h"

#define TREE_LOG(...) __android_log_print(ANDROID_LOG_INFO, "NGTree", __VA_ARGS__)
#define NG_MAX_PID_DEPTH 32

/* A leader owns its numbers in all enclosing domains. Threads share a
 * leader and do not consume a new process number on pthread_create. */
struct ng_pid_domain {
    uint64_t id;
    unsigned depth, references;
    unsigned next;
    int closed, local, guest;
    /* Kernel identity if created by a native namespace transition. */
    ino_t inode;
    struct ng_pid_domain *outer;
};

/* A tracee exit is observed before the Linux parent consumes wait status.
 * Retain that parent's translation across the gap, not a live task object. */
struct ng_child_id {
    pid_t host, number;
    uint64_t generation;
    struct ng_child_id *next;
};

struct ng_process {
    uint64_t generation, parent;
    unsigned uid, gid, threads, execs;
    int pidfd;
    pid_t leader;
    struct ng_pid_domain *domain;
    pid_t number[NG_MAX_PID_DEPTH];
    struct ng_child_id *child_ids;
};

/* A transition belongs to the calling TID. In particular, unshare(NEWPID)
 * selects a domain for future children without moving the caller. */
struct ng_transition {
    int call;
    uint32_t flags;
    struct ng_pid_domain *reservation;
    ino_t original_user, original_net, original_pid;
    pid_t published;
    uint32_t guest_flags;
};

struct ng_ns_membership {
    struct ng_ns_object *user, *pid, *net, *future;
};

struct ng_task {
    struct ng_fs *fs;
    unsigned permitted, effective;
    struct ng_ns_membership ns;
    pid_t tid;
    struct ng_process *process;
    int birth_stop, new_pid_child;
    int64_t retire_by;
    uint32_t guest_clone;
    int net_restricted;
    uint64_t network, user;
    unsigned mapped;
    struct ng_transition transition;
    struct ng_directory_read directory;
    struct ng_pid_domain *children;
    struct ng_task *next;
};

struct ng_tree {
    struct ng_ns_object *namespaces;
    unsigned ns_created, ns_released, ns_exports, ns_deferred;
    unsigned fs_created, fs_released, fs_denied;
    int fs_listener, fs_display, child_audit;
    struct ng_alias_loader aliases;
    struct ng_alias_cursor count_cursor;
    struct stat proc_anchor;
    int ns_enabled, ns_dirty, ns_wait;
    uint64_t sequence;
    struct ng_task *tasks;
    /* 2026-12：图形程序冷启动的同一批线程会触发数万次监督事件。
     * 仅缓存本树内的存活任务，不缓存身份或权限决定。冲突时仍查完整链表。 */
    struct ng_task *recent[256];
    unsigned births, execs, retired, pending;
    unsigned awaiting_exit;
    unsigned requested, committed, rolled_back, access_denied;
    int offline;
    int cleanup_error;
    int64_t deadline;
};

static struct ng_task **task_slot(struct ng_tree *tree, pid_t tid) {
    return &tree->recent[(unsigned)tid % (sizeof(tree->recent) / sizeof(tree->recent[0]))];
}

static struct ng_task *find_task(struct ng_tree *tree, pid_t tid) {
    struct ng_task **slot = task_slot(tree, tid);
    if (*slot && (*slot)->tid == tid) return *slot;
    for (struct ng_task *t = tree->tasks; t; t = t->next) {
        if (t->tid == tid) {
            *slot = t;
            return t;
        }
    }
    return NULL;
}

static struct ng_task *register_task(struct ng_tree *tree, pid_t tid) {
    struct ng_task *task = calloc(1, sizeof(*task));
    if (!task) return NULL;
    task->tid = tid;
    task->next = tree->tasks;
    tree->tasks = task;
    *task_slot(tree, tid) = task;
    tree->pending++;
    return task;
}

static void release_domain(struct ng_pid_domain *domain) {
    while (domain && --domain->references == 0) {
        struct ng_pid_domain *outer = domain->outer;
        free(domain);
        domain = outer;
    }
}

static struct ng_pid_domain *new_domain(struct ng_tree *tree, struct ng_pid_domain *outer) {
    unsigned depth = outer ? outer->depth + 1 : 0;
    if (depth >= NG_MAX_PID_DEPTH) { errno = EUSERS; return NULL; }
    struct ng_pid_domain *domain = calloc(1, sizeof(*domain));
    if (!domain) return NULL;
    if (outer) outer->references++;
    domain->outer = outer;
    domain->local = outer ? outer->local : tree->offline;
    domain->guest = outer && outer->guest;
    domain->depth = depth;
    domain->next = 1;
    domain->references = 1;
    domain->id = ++tree->sequence;
    return domain;
}

static int read_guest_id(const char *key, unsigned *value) {
    const char *text = getenv(key);
    if (!text || *text < '0' || *text > '9') { errno = EINVAL; return -1; }
    char *end;
    unsigned long id = strtoul(text, &end, 10);
    if (*end || id >= UINT32_MAX) { errno = EINVAL; return -1; }
    *value = (unsigned)id;
    return 0;
}

#include "tree_transition.h"
#include "tree_namespace_fd.h"
#include "tree_fs.h"

static int bind_process(struct ng_tree *tree, struct ng_task *task, struct ng_task *creator) {
    struct ng_process *p = calloc(1, sizeof(*p));
    if (!p) return -1;
    p->leader = task->tid;
    p->generation = ++tree->sequence;
    p->pidfd = syscall(SYS_pidfd_open, p->leader, 0);
    if (p->pidfd < 0) goto fail;
    if (creator) {
        struct ng_process *parent = creator->process;
        p->parent = (creator->transition.flags & CLONE_PARENT) ? parent->parent : parent->generation;
        p->uid = parent->uid;
        p->gid = parent->gid;
        if (creator->transition.reservation) {
            p->domain = creator->transition.reservation;
            p->domain->references++;
        } else if (creator->children) {
            p->domain = creator->children;
            p->domain->references++;
        } else {
            p->domain = parent->domain;
            p->domain->references++;
        }
    } else {
        if (read_guest_id("NG_UID", &p->uid) || read_guest_id("NG_GID", &p->gid)) goto fail;
        task->network = tree->offline ? (uint64_t)getpid() : 0;
        task->net_restricted = tree->offline;
        p->domain = new_domain(tree, NULL);
    }
    if (!p->domain) goto fail;
    if (creator && verify_birth(tree, creator, task, p->domain) < 0) goto fail;
    if (ns_bind(tree, task, creator, p) < 0) goto fail;
    if (fs_bind(tree, task, creator)) goto fail;
    for (struct ng_pid_domain *d = p->domain; d; d = d->outer) {
        if (d->next > INT32_MAX) { errno = EOVERFLOW; goto fail; }
        p->number[d->depth] = (pid_t)d->next++;
    }
    if (creator && creator->process->domain->guest && p->parent == creator->process->generation) {
        struct ng_process *parent = creator->process;
        struct ng_child_id *record = malloc(sizeof(*record));
        if (!record) goto fail;
        /* A child reaped outside the wrapper (e.g. SA_NOCLDWAIT) leaves no
         * REAP request. Its old number must never name a replacement child. */
        for (struct ng_child_id **link = &parent->child_ids; *link;) {
            struct ng_child_id *old = *link;
            if (old->host == p->leader && old->generation != p->generation) {
                *link = old->next;
                free(old);
            } else {
                link = &old->next;
            }
        }
        *record = (struct ng_child_id){p->leader, p->number[parent->domain->depth],
                                       p->generation, parent->child_ids};
        parent->child_ids = record;
    }
    p->threads = 1;
    task->process = p;
    tree->pending--;
    tree->births++;
    TREE_LOG("birth host=%d gen=%llu parent=%llu uid=%u gid=%u scope=%llu pid=%d outer=%d network=%llu",
             p->leader, (unsigned long long)p->generation, (unsigned long long)p->parent,
             p->uid, p->gid, (unsigned long long)p->domain->id, p->number[p->domain->depth],
             p->number[0], (unsigned long long)task->network);
    return 0;
fail: {
        int saved = errno;
        ns_unbind(tree, &task->ns);
        fs_drop(tree, task->fs);
        task->fs = NULL;
        release_domain(p->domain);
        if (p->pidfd >= 0) close(p->pidfd);
        free(p);
        errno = saved;
        return -1;
    }
}

static int in_domain(const struct ng_process *process, const struct ng_pid_domain *domain) {
    for (const struct ng_pid_domain *d = process->domain; d; d = d->outer)
        if (d == domain) return 1;
    return 0;
}

static int is_retiring(const struct ng_process *p) {
    for (const struct ng_pid_domain *d = p->domain; d; d = d->outer)
        if (d->closed) return 1;
    return 0;
}

static int64_t tree_millis(void) {
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    return (int64_t)now.tv_sec * 1000 + now.tv_nsec / 1000000;
}

static void stop_process(struct ng_tree *tree, struct ng_process *p) {
    if (syscall(SYS_pidfd_send_signal, p->pidfd, SIGKILL, NULL, 0) < 0 && errno != ESRCH)
        tree->cleanup_error = errno;
}

static void terminate_domain(struct ng_tree *tree, struct ng_pid_domain *domain) {
    if (domain) domain->closed = 1;
    if ((!domain || !domain->outer) && !tree->deadline) tree->deadline = tree_millis() + 5000;
    for (struct ng_task *t = tree->tasks; t; t = t->next) {
        struct ng_process *p = t->process;
        if (p && (!domain || in_domain(p, domain)))
            stop_process(tree, p);
    }
}

static void retire_task(struct ng_tree *tree, struct ng_task *task) {
    struct ng_task **link = &tree->tasks;
    while (*link != task) link = &(*link)->next;
    *link = task->next;
    /* 包括非主线程 exec 合并 TID 的路径。回收前移除指针，不能清掉碰撞的其他任务。 */
    struct ng_task **slot = task_slot(tree, task->tid);
    if (*slot == task) *slot = NULL;
    struct ng_process *p = task->process;
    if (task->retire_by) tree->awaiting_exit--;
    if (task->transition.call) tree->rolled_back++;
    if (tree->count_cursor.tid == task->tid) ng_alias_close_cursor(&tree->count_cursor);
    release_domain(task->transition.reservation);
    release_domain(task->children);
    ns_unbind(tree, &task->ns);
    fs_drop(tree, task->fs);
    free(task);
    if (!p) { tree->pending--; return; }
    if (--p->threads) return;
    tree->retired++;
    TREE_LOG("retire host=%d gen=%llu execs=%u", p->leader,
             (unsigned long long)p->generation, p->execs);
    if (p->number[p->domain->depth] == 1) terminate_domain(tree, p->domain);
    close(p->pidfd);
    while (p->child_ids) {
        struct ng_child_id *next = p->child_ids->next;
        free(p->child_ids);
        p->child_ids = next;
    }
    release_domain(p->domain);
    free(p);
}

/* Match a PID in the caller's view, never by recycling a host PID. */
static struct ng_process *visible_process(struct ng_tree *tree,
        const struct ng_pid_domain *view, pid_t pid, uint64_t generation) {
    for (struct ng_task *t = tree->tasks; t; t = t->next) {
        struct ng_process *p = t->process;
        if (!p || !in_domain(p, view)) continue;
        if (generation ? p->generation == generation : p->number[view->depth] == pid) return p;
    }
    return NULL;
}

/* User-domain policy for controlled pipe sessions. These requests cannot
 * alter Android credentials. Only the creator's own single guest UID/GID
 * may be mapped, with no supplementary grants or privileged parent access. */
static int select_guest_scopes(struct ng_tree *tree, struct ng_task *task, uint32_t flags, int clone) {
    struct ng_process *p = task->process;
    if (!flags || (flags & ~(CLONE_NEWUSER | CLONE_NEWPID | CLONE_NEWNET))) return EOPNOTSUPP;
    if ((!clone && p->threads != 1) || task->new_pid_child || task->guest_clone || task->transition.call)
        return EBUSY;
    if (p->domain->inode || is_retiring(p)) return EPERM;
    if ((flags & CLONE_NEWUSER) && task->fs &&
        (task->fs->root >= 0 || (!clone && task->fs->refs > 1))) return EPERM;
    if (!(flags & CLONE_NEWUSER) && task->ns.user && task->user &&
        !(task->effective & NG_CAP_ADMIN)) return EPERM;
    if (flags & CLONE_NEWUSER) {
        unsigned depth = 0;
        for (struct ng_ns_object *u = task->ns.user; u; u = u->parent)
            if (++depth > 32) return EUSERS;
    }
    if (task->user && (task->mapped & NG_IDS_READY) != NG_IDS_READY) return EPERM;
    if ((flags & CLONE_NEWPID) && task->children) return EINVAL;
    if ((flags & CLONE_NEWPID) && p->domain->depth + 1 >= NG_MAX_PID_DEPTH) return EUSERS;
    if (!(flags & CLONE_NEWUSER) && !task->user && p->uid != 0) return EPERM;
    if (clone) {
        task->guest_clone = flags;
        TREE_LOG("guest clone armed tid=%d leader=%d flags=%#x", task->tid, p->leader, flags);
        return 0;
    }
    struct ng_pid_domain *next = NULL;
    if (flags & CLONE_NEWPID) {
        next = new_domain(tree, p->domain);
        if (!next) return errno;
        next->guest = 1;
        next->local = 1;
    }
    /* Prepare the full set before publishing any change to the live task. */
    struct ng_task staged = *task;
    if (flags & CLONE_NEWUSER) {
        staged.user = ++tree->sequence;
        staged.mapped = 0;
        staged.effective = staged.permitted = NG_CAP_DOMAIN;
    }
    if (flags & CLONE_NEWNET) {
        staged.network = ++tree->sequence;
        staged.net_restricted = 1;
    }
    if (next) staged.children = next;
    staged.ns = (struct ng_ns_membership){0};
    if (ns_bind(tree, &staged, task, p) < 0) {
        int error = errno;
        release_domain(next);
        return error;
    }
    ns_unbind(tree, &task->ns);
    *task = staged;
    TREE_LOG("guest unshare tid=%d flags=%#x current=%llu future=%llu", task->tid, flags,
             (unsigned long long)p->domain->id, (unsigned long long)(next ? next->id : 0));
    return 0;
}

/* The outer principal stays immutable. Nobody can map another guest's ID,
 * grant host capabilities or change a range once published. */
static int install_own_map(struct ng_tree *tree, struct ng_task *task, const struct ng_tree_request *req) {
    struct ng_process *p = task->process;
    if (!task->user || p->domain->inode || is_retiring(p)) return EPERM;
    unsigned bit;
    if (req->operation == NG_TREE_DENY_GROUPS) {
        if (req->pid || (task->mapped & NG_MAPPED_GID)) return EPERM;
        bit = NG_DENIED_GROUPS;
    } else {
        int group = req->operation == NG_TREE_MAP_GID;
        if (group && !(task->mapped & NG_DENIED_GROUPS)) return EPERM;
        bit = group ? NG_MAPPED_GID : NG_MAPPED_UID;
        if ((unsigned)req->pid != (group ? p->gid : p->uid) || (task->mapped & bit)) return EPERM;
    }
    if (task->ns.user) task->ns.user->mapped |= bit;
    for (struct ng_task *other = tree->tasks; other; other = other->next)
        if (task->ns.user ? other->ns.user == task->ns.user : other->user == task->user)
            other->mapped |= bit;
    TREE_LOG("user map tid=%d user=%llu state=%u", task->tid, (unsigned long long)task->user, task->mapped);
    return 0;
}

static unsigned mapped_id(const struct ng_task *t, unsigned principal, unsigned bit) {
    return t && t->user && !(t->mapped & bit) ? 65534 : principal;
}

static struct ng_tree_reply child_translation(struct ng_tree *tree, struct ng_process *p,
                                              const struct ng_tree_request *request) {
    if (request->pid <= 0 || !p->domain->guest) return (struct ng_tree_reply){.error = ECHILD};
    for (struct ng_child_id **link = &p->child_ids; *link; link = &(*link)->next) {
        struct ng_child_id *c = *link;
        if ((request->operation == NG_TREE_CHILD_TARGET ? c->number : c->host) != request->pid) continue;
        if (request->operation == NG_TREE_CHILD_TARGET) {
            /* No live task is normal between exit and wait. A different
             * generation at this host PID means the old child is gone. */
            struct ng_task *live = find_task(tree, c->host);
            if (live && (!live->process || live->process->generation != c->generation)) {
                *link = c->next;
                free(c);
                return (struct ng_tree_reply){.error = ECHILD};
            }
        }
        struct ng_tree_reply r = {.pid = c->number, .native = c->host, .generation = c->generation};
        if (request->operation == NG_TREE_CHILD_REAP) {
            *link = c->next;
            free(c);
        }
        return r;
    }
    return (struct ng_tree_reply){.error = ECHILD};
}

static struct ng_tree_reply tree_request(struct ng_tree *tree, pid_t sender,
                                          const struct ng_tree_request *request) {
    struct ng_task *task = find_task(tree, sender);
    if (!task || !task->process) return (struct ng_tree_reply){.error = ESRCH};
    struct ng_process *p = task->process;
    struct ng_pid_domain *view = p->domain;
    if (request->operation == NG_TREE_GUEST_CLONE || request->operation == NG_TREE_CANCEL_CLONE ||
        request->operation == NG_TREE_GUEST_UNSHARE) {
        struct ng_task *thread = find_task(tree, request->tid);
        if (!thread || thread->process != p) return (struct ng_tree_reply){.error = EPERM};
        task = thread;
    }
    if (request->operation == NG_TREE_GUEST_CLONE || request->operation == NG_TREE_GUEST_UNSHARE) {
        int error = select_guest_scopes(tree, task, (uint32_t)request->pid,
                                        request->operation == NG_TREE_GUEST_CLONE);
        if (error) {
            TREE_LOG("guest request rejected tid=%d op=%d flags=%#x errno=%d", task->tid,
                     request->operation, (uint32_t)request->pid, error);
            return (struct ng_tree_reply){.error = error};
        }
    } else if (request->operation == NG_TREE_MAP_UID || request->operation == NG_TREE_MAP_GID ||
               request->operation == NG_TREE_DENY_GROUPS) {
        int error = install_own_map(tree, task, request);
        if (error) {
            TREE_LOG("user map rejected tid=%d op=%u state=%u errno=%d", task->tid, request->operation,
                     task->mapped, error);
            return (struct ng_tree_reply){.error = error};
        }
    } else if (request->operation == NG_TREE_NS_OBSERVED) {
        TREE_LOG("guest access host=%d ns=%#x errno=%d", sender, request->pid, request->observed_errno);
        return (struct ng_tree_reply){0};
    } else if (request->operation == NG_TREE_CANCEL_CLONE) {
        task->guest_clone = 0;
    } else if (request->operation == NG_TREE_CHILD_NUMBER || request->operation == NG_TREE_CHILD_TARGET ||
               request->operation == NG_TREE_CHILD_REAP) {
        return child_translation(tree, p, request);
    } else if (request->operation == NG_TREE_NEW_PID_CHILD) {
        if (task->user && task->ns.user && !(task->effective & NG_CAP_ADMIN))
            return (struct ng_tree_reply){.error = EPERM};
        if (p->threads != 1 || task->new_pid_child || task->guest_clone || task->children || task->transition.call)
            return (struct ng_tree_reply){.error = EBUSY};
        if (view->depth + 1 >= NG_MAX_PID_DEPTH) return (struct ng_tree_reply){.error = EUSERS};
        task->new_pid_child = 1;
    } else if (request->operation == NG_TREE_LOOKUP || request->operation == NG_TREE_GUEST_TARGET) {
        if (request->operation == NG_TREE_GUEST_TARGET && !view->guest)
            return (struct ng_tree_reply){.error = ESRCH};
        p = visible_process(tree, view, request->pid, 0);
        if (!p) return (struct ng_tree_reply){.error = ESRCH};
    } else if (request->operation != NG_TREE_SELF) {
        return (struct ng_tree_reply){.error = EINVAL};
    }
    struct ng_process *parent = p->parent ? visible_process(tree, view, 0, p->parent) : NULL;
    struct ng_task *leader = find_task(tree, p->leader);
    return (struct ng_tree_reply){
        .uid = mapped_id(leader, p->uid, NG_MAPPED_UID),
        .gid = mapped_id(leader, p->gid, NG_MAPPED_GID), .pid = p->number[view->depth],
        .parent = parent ? parent->number[view->depth] : 0,
        .scope = view->id, .depth = view->depth, .network = leader ? leader->network : 0,
        .generation = p->generation, .guest_view = view->guest,
        .user_scope = leader ? leader->user : 0,
        .mapped = leader ? leader->mapped : 0,
        .native = request->operation == NG_TREE_GUEST_TARGET ? p->leader : 0
    };
}

static int owned_descendant(struct ng_tree *, const struct ng_process *, const struct ng_process *);

// stat 的进程组、会话可能由树外的宿主进程创建。只翻译当前域内仍存活且
// 同身份的组长，映射不成立时返回不可见的 0，绝不把宿主编号带出监督器。
static pid_t stat_visible_id(struct ng_tree *tree, const struct ng_task *caller, long id) {
    if (id <= 0 || id > INT32_MAX) return 0;
    struct ng_task *leader = find_task(tree, (pid_t)id);
    if (!leader || !leader->process || leader->process->leader != id ||
        leader->process->domain != caller->process->domain || leader->user != caller->user ||
        leader->process->uid != caller->process->uid || fs_locked(leader)) return 0;
    return leader->process->number[caller->process->domain->depth];
}

// libuv 等运行时从 /proc/self/stat 的第 24 列读取驻留页数。statm 无法替代。
// 只保留统计字段，按 Linux 列序重新生成文本。原始地址、信号掩码和宿主编号
// 不进入回复缓冲区（发送时会传整个结构体）。comm 允许包含空格和右括号。
static int format_self_stat(struct ng_tree *tree, struct ng_task *caller, char *raw,
                            struct ng_tree_status *out) {
    struct ng_process *p = caller->process;
    struct ng_pid_domain *view = p->domain;
    char *begin = strchr(raw, '('), *end = strrchr(raw, ')');
    if (!begin || !end || end <= begin || end[1] != ' ' || !end[2] || end[3] != ' ') return EIO;
    *end = 0;
    const char *comm = begin + 1;
    if (strpbrk(comm, "/\\\r\n")) comm = "-";
    char *field[25] = {0}, *save = NULL;
    for (int i = 4; i <= 24; ++i) {
        char *s = strtok_r(i == 4 ? end + 4 : NULL, " \n", &save);
        if (!s) return EIO;
        field[i] = s;
        if (*s == '-') ++s;
        if (!*s || s[strspn(s, "0123456789")]) return EIO;
    }
    struct ng_process *parent = p->parent ? visible_process(tree, view, 0, p->parent) : NULL;
    pid_t ppid = parent ? stat_visible_id(tree, caller, parent->leader) : 0;
    pid_t group = stat_visible_id(tree, caller, strtol(field[5], NULL, 10));
    pid_t session = stat_visible_id(tree, caller, strtol(field[6], NULL, 10));
    int n = snprintf(out->text, sizeof(out->text), "%d (%s) %c %d %d %d 0 -1 0",
                     p->number[view->depth], comm, end[2], ppid, group, session);
    if (n < 0 || (size_t)n >= sizeof(out->text)) return EOVERFLOW;
    size_t used = (size_t)n;
    // 10–24 为缺页、CPU 时间、优先级、线程数、启动时刻、虚拟内存和 RSS。
    // 25–52 含代码、栈、参数、环境和等待地址，统一隐藏并保留字段位置。
    for (int i = 10; i <= 52; ++i) {
        const char *value = i <= 24 ? field[i] : "0";
        size_t size = strlen(value);
        if (used + size + 2 >= sizeof(out->text)) return EOVERFLOW;
        out->text[used++] = ' ';
        memcpy(out->text + used, value, size);
        used += size;
    }
    out->text[used++] = '\n';
    out->length = (uint32_t)used;
    return 0;
}

/* Only the outer PID view currently has a complete TID mapping. Never
 * disclose native TIDs to a nested domain. Do not broaden Landlock access
 * to procfs or allow a request to carry an arbitrary path. */
static int snapshot_process_info(struct ng_tree *tree, pid_t sender,
                                 const struct ng_tree_request *q,
                                 struct ng_tree_tasks *tasks, struct ng_tree_status *text) {
    int self_stat = q->operation == NG_TREE_SELF_STAT;
    if (self_stat && q->pid != 0) return ESRCH;
    struct ng_task *caller = find_task(tree, sender);
    struct ng_task *target = find_task(tree, q->pid ? q->pid : sender);
    if (!caller || !caller->process || !target || !target->process ||
        target->tid != target->process->leader || caller->process->domain->guest ||
        target->process->domain != caller->process->domain ||
        caller->user != target->user || caller->process->uid != target->process->uid ||
        !owned_descendant(tree, caller->process, target->process)) return ESRCH;
    if (fs_locked(caller) || fs_locked(target)) return EACCES;
    char path[80];
    if (tasks) {
        snprintf(path, sizeof(path), "/proc/%d/task", target->tid);
        DIR *directory = opendir(path);
        if (!directory) return errno;
        int error = 0;
        for (;;) {
            errno = 0;
            struct dirent *entry = readdir(directory);
            if (!entry) { error = errno; break; }
            char *end;
            long tid = strtol(entry->d_name, &end, 10);
            if (*end || tid <= 0 || tid > INT32_MAX) continue;
            struct ng_task *thread = find_task(tree, (pid_t)tid);
            if (!thread || thread->process != target->process || fs_locked(thread)) continue;
            if (tasks->count == NG_TASK_LIMIT) { error = EOVERFLOW; break; }
            tasks->entries[tasks->count].inode = entry->d_ino;
            tasks->entries[tasks->count++].tid = (pid_t)tid;
        }
        closedir(directory);
        return error;
    }
    if (q->operation == NG_TREE_TASK_COMM) {
        struct ng_task *thread = find_task(tree, q->subject_tid);
        if (!thread || thread->process != target->process || fs_locked(thread)) return ESRCH;
        snprintf(path, sizeof(path), "/proc/%d/task/%d/comm", target->tid, thread->tid);
    } else if (self_stat) {
        snprintf(path, sizeof(path), "/proc/%d/stat", sender);
    } else {
        snprintf(path, sizeof(path), "/proc/%d/statm", target->tid);
    }
    int fd = open(path, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) return errno;
    char raw[sizeof(text->text)];
    char *buffer = self_stat ? raw : text->text;
    ssize_t n;
    do { n = read(fd, buffer, sizeof(text->text)); } while (n < 0 && errno == EINTR);
    int error = n < 0 ? errno : (!n || n == (ssize_t)sizeof(text->text)) ? EIO : 0;
    close(fd);
    if (!error && self_stat) {
        raw[n] = 0;
        return format_self_stat(tree, caller, raw, text);
    }
    if (!error) text->length = (uint32_t)n;
    return error;
}

/* A static ELF's syscall broker is its ancestor. It can ask on behalf
 * of its own descendants, never its parent, a sibling or a foreign tree.
 * Publish only self fields from the live task. In particular do not expose
 * the outer PPid, TracerPid, host groups, or signal targets to a child. */
static int snapshot_status(struct ng_tree *tree, pid_t sender, pid_t subject,
                           struct ng_tree_status *out, int subject_is_guest) {
    struct ng_task *caller = find_task(tree, sender);
    struct ng_task *target = find_task(tree, subject ? subject : sender);
    if (subject_is_guest && caller && caller->process && caller->process->domain->guest && subject) {
        struct ng_process *p = visible_process(tree, caller->process->domain, subject, 0);
        target = p ? find_task(tree, p->leader) : NULL;
    }
    if (!caller || !caller->process || !target || !target->process ||
        !owned_descendant(tree, caller->process, target->process)) return ESRCH;
    if (fs_locked(caller) || fs_locked(target)) return EACCES;
    static const char *const allowed[] = {
        "Name:", "Umask:", "State:", "Tgid:", "Pid:", "Threads:",
        "VmPeak:", "VmSize:", "VmHWM:", "VmRSS:", "NoNewPrivs:", "Seccomp:", "Seccomp_filters:"
    };
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/status", target->tid);
    FILE *file = fopen(path, "re");
    if (!file) return errno;
    char *line = NULL;
    size_t capacity = 0;
    ssize_t length;
    int error = 0;
    struct ng_process *p = target->process;
    struct ng_pid_domain *view = caller->process->domain;
    /* The static broker identifies its child by a native TID. This affects
     * lookup only; the sender's domain determines the returned PID view. */
    if (view->guest || (subject_is_guest && caller->user)) {
        struct ng_process *parent = p->parent ? visible_process(tree, view, 0, p->parent) : NULL;
        int id = view->guest ? p->number[view->depth] : p->leader;
        int ppid = parent ? (view->guest ? parent->number[view->depth] : parent->leader) : 0;
        unsigned uid = mapped_id(target, p->uid, NG_MAPPED_UID);
        unsigned gid = mapped_id(target, p->gid, NG_MAPPED_GID);
        int n = snprintf(out->text, sizeof(out->text),
                         "Tgid:\t%d\nPid:\t%d\nPPid:\t%d\nUid:\t%u\t%u\t%u\t%u\nGid:\t%u\t%u\t%u\t%u\n",
                         id, id, ppid, uid, uid, uid, uid, gid, gid, gid, gid);
        if (n < 0 || (size_t)n >= sizeof(out->text)) { fclose(file); return EOVERFLOW; }
        out->length = n;
    }
    while ((length = getline(&line, &capacity, file)) > 0) {
        if ((view->guest || (subject_is_guest && caller->user)) &&
            (!strncmp(line, "Pid:", 4) || !strncmp(line, "Tgid:", 5))) continue;
        for (size_t i = 0; i < sizeof(allowed) / sizeof(allowed[0]); i++) {
            if (strncmp(line, allowed[i], strlen(allowed[i]))) continue;
            if ((size_t)length >= sizeof(out->text) - out->length) { error = EOVERFLOW; break; }
            memcpy(out->text + out->length, line, length);
            out->length += length;
            break;
        }
        if (error) break;
    }
    if (ferror(file) || !out->length) error = EIO;
    free(line);
    fclose(file);
    return error;
}

/* SO_PASSCRED resolves the sender, including after exec. Only reply on a
 * local socket. Never accept an identity asserted by a guest message. */
static void serve_tree_request(struct ng_tree *tree, int port, int identity_only) {
    struct ng_tree_request request;
    struct iovec io = {&request, sizeof(request)};
    union { struct cmsghdr align; char bytes[CMSG_SPACE(sizeof(struct ucred)) + CMSG_SPACE(2 * sizeof(int))]; } control;
    struct msghdr msg = {.msg_iov = &io, .msg_iovlen = 1, .msg_control = control.bytes,
                          .msg_controllen = sizeof(control.bytes)};
    ssize_t size = recvmsg(port, &msg, MSG_DONTWAIT | MSG_CMSG_CLOEXEC);
    if (size < 0) return;
    int endpoint = -1, subject = -1;
    pid_t sender = -1;
    for (struct cmsghdr *c = CMSG_FIRSTHDR(&msg); c; c = CMSG_NXTHDR(&msg,c)) {
        if (c->cmsg_level != SOL_SOCKET) continue;
        if (c->cmsg_type == SCM_CREDENTIALS && c->cmsg_len == CMSG_LEN(sizeof(struct ucred))) {
            struct ucred cred;
            memcpy(&cred, CMSG_DATA(c), sizeof(cred));
            if (cred.uid == getuid()) sender = cred.pid;
        }
        if (c->cmsg_type == SCM_RIGHTS) {
            size_t count = (c->cmsg_len - CMSG_LEN(0)) / sizeof(int);
            int *fds = (int *)CMSG_DATA(c);
            for (size_t i = 0; i < count; i++) {
                if (endpoint < 0) endpoint = fds[i];
                else if (subject < 0) subject = fds[i];
                else close(fds[i]);
            }
        }
    }
    if (size != sizeof(request) || (msg.msg_flags & (MSG_CTRUNC | MSG_TRUNC))) {
        if (endpoint >= 0) close(endpoint);
        if (subject >= 0) close(subject);
        return;
    }
    broker_tree_dispatch(tree, sender, request, endpoint, subject, identity_only);
}

/* A mediated sendmsg must retain the actual sender's identity. Never let
 * SCM_CREDENTIALS from a replay identify the supervisor as the guest. */
static void broker_tree_dispatch(struct ng_tree *tree, pid_t sender, struct ng_tree_request request,
                                 int endpoint, int subject, int identity_only) {
    if (endpoint < 0) {
        if (subject >= 0) close(subject);
        return;
    }
    union { struct cmsghdr align; char bytes[CMSG_SPACE(sizeof(int))]; } control;
    int type;
    socklen_t length = sizeof(type);
    if (getsockopt(endpoint, SOL_SOCKET, SO_TYPE, &type, &length) == 0 && type == SOCK_SEQPACKET &&
            getsockopt(endpoint, SOL_SOCKET, SO_DOMAIN, &type, &length) == 0 && type == AF_UNIX) {
        if (identity_only && request.operation != NG_TREE_SELF_FDS && ((request.operation != NG_TREE_SELF && request.operation != NG_TREE_STATUS &&
                               request.operation != NG_TREE_GUEST_STATUS) || request.pid != 0)) {
            struct ng_tree_reply denied = {.error = EPERM};
            send(endpoint, &denied, sizeof(denied), MSG_DONTWAIT | MSG_NOSIGNAL);
        } else if (request.operation == NG_TREE_SELF_FDS) {
            // 延迟审计的外层进程也需要枚举真实 FD。只认内核凭据和
            // 发送者自己的 proc 锚点，不能指定目标路径或代查其他进程。
            struct ng_task *t = find_task(tree, sender);
            int fd = -1, error = EACCES;
            if (tree->child_audit && tree->fs_display && t && t->process && !t->user &&
                !fs_locked(t) && request.tid == sender && subject < 0 &&
                fs_matches(sender, request.pid, &tree->proc_anchor)) {
                char path[64];
                snprintf(path, sizeof(path), "/proc/%d/fd", sender);
                fd = open(path, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
                error = fd < 0 ? errno : 0;
            }
            struct iovec data = {&error, sizeof(error)};
            struct msghdr response = {.msg_iov = &data, .msg_iovlen = 1};
            if (fd >= 0) {
                response.msg_control = control.bytes;
                response.msg_controllen = CMSG_SPACE(sizeof(fd));
                struct cmsghdr *h = CMSG_FIRSTHDR(&response);
                h->cmsg_level = SOL_SOCKET;
                h->cmsg_type = SCM_RIGHTS;
                h->cmsg_len = CMSG_LEN(sizeof(fd));
                memcpy(CMSG_DATA(h), &fd, sizeof(fd));
            }
            sendmsg(endpoint, &response, MSG_DONTWAIT | MSG_NOSIGNAL);
            if (fd >= 0) close(fd);
            TREE_LOG("self fd directory sender=%d error=%d", sender, error);
        } else if (request.operation == NG_TREE_FS_LISTENER) {
            struct ng_tree_reply ack = {.error = fs_register(tree, sender, subject)};
            if (!ack.error) subject = -1;
            send(endpoint, &ack, sizeof(ack), MSG_DONTWAIT | MSG_NOSIGNAL);
        } else if (request.operation == NG_TREE_NS_OPEN || request.operation == NG_TREE_NS_QUERY) {
            ns_serve(tree, sender, &request, endpoint, subject);
        } else if (request.operation == NG_TREE_TASK_LIST) {
            struct ng_tree_tasks answer = {0};
            answer.error = snapshot_process_info(tree, sender, &request, &answer, NULL);
            send(endpoint, &answer, sizeof(answer), MSG_DONTWAIT | MSG_NOSIGNAL);
        } else if (request.operation == NG_TREE_STATM || request.operation == NG_TREE_TASK_COMM ||
                   request.operation == NG_TREE_SELF_STAT) {
            struct ng_tree_status answer = {0};
            answer.error = snapshot_process_info(tree, sender, &request, NULL, &answer);
            send(endpoint, &answer, sizeof(answer), MSG_DONTWAIT | MSG_NOSIGNAL);
        } else if (request.operation == NG_TREE_STATUS || request.operation == NG_TREE_GUEST_STATUS) {
            struct ng_tree_status answer = {0};
            answer.error = snapshot_status(tree, sender, request.pid, &answer,
                                           request.operation == NG_TREE_GUEST_STATUS);
            send(endpoint, &answer, sizeof(answer), MSG_DONTWAIT | MSG_NOSIGNAL);
        } else {
            struct ng_tree_reply answer = tree_request(tree, sender, &request);
            if (identity_only) TREE_LOG("exec identity host=%d error=%d", sender, answer.error);
            ssize_t sent = send(endpoint, &answer, sizeof(answer), MSG_DONTWAIT | MSG_NOSIGNAL);
            if (sent != (ssize_t)sizeof(answer) && !answer.error &&
                (request.operation == NG_TREE_GUEST_CLONE || request.operation == NG_TREE_NEW_PID_CHILD)) {
                /* Do not consume an unrelated future fork when the caller
                 * never received its one-shot reservation. */
                struct ng_task *owner = find_task(tree, request.operation == NG_TREE_GUEST_CLONE ?
                                                  request.tid : sender);
                if (owner && request.operation == NG_TREE_GUEST_CLONE) owner->guest_clone = 0;
                if (owner && request.operation == NG_TREE_NEW_PID_CHILD) owner->new_pid_child = 0;
            }
        }
    }
    if (subject >= 0) close(subject);
    close(endpoint);
}

static int resume_task(struct ng_task *task, int signal) {
    int request = (task->transition.call || task->directory.buffer) ? PTRACE_SYSCALL : PTRACE_CONT;
    if (ptrace(request, task->tid, NULL, (void *)(long)signal) == 0 || errno == ESRCH) return 0;
    return -1;
}

/* A single static ABI broker handles a whole family of forked processes.
 * A generation, unlike a host PID, cannot be reassigned to another child. */
static int owned_descendant(struct ng_tree *tree, const struct ng_process *source,
                            const struct ng_process *target) {
    while (target && target->uid == source->uid && in_domain(target, source->domain)) {
        if (target == source) return 1;
        if (!target->parent || target->parent >= target->generation) break;
        target = visible_process(tree, source->domain, 0, target->parent);
    }
    return 0;
}

/* Only for access denials or the private NG control requests.
 * Normal namespace syscalls are completed by the kernel. */
static int tree_return(struct ng_task *caller, long result) {
    int skip = -1;
    struct iovec selector = { &skip, sizeof(skip) };
    struct user_pt_regs regs;
    struct iovec state = { &regs, sizeof(regs) };
    if (ptrace(PTRACE_GETREGSET, caller->tid, (void *)NT_PRSTATUS, &state) < 0) return -1;
    if (state.iov_len != sizeof(regs)) { errno = EPROTO; return -1; }
    if (ptrace(PTRACE_SETREGSET, caller->tid, (void *)NT_ARM_SYSTEM_CALL, &selector) < 0) return -1;
    regs.regs[0] = (uint64_t)result;
    if (ptrace(PTRACE_SETREGSET, caller->tid, (void *)NT_PRSTATUS, &state) < 0) return -1;
    return 0;
}

static long local_identity(struct ng_tree *tree, struct ng_task *task, uint64_t op, uint64_t arg) {
    // 静态 ELF 代理可能在父应用关闭控制通道后启动。仅返回同域直属
    // 子进程的创建掩码，按代次核对父子关系，避免 PID 重用或跨沙箱读取。
    if (op == NG_TREE_CHILD_UMASK) {
        if (!tree->ns_enabled || !arg || arg > INT32_MAX || fs_locked(task)) return -EPERM;
        struct ng_task *t = find_task(tree, (pid_t)arg);
        if (!t || !t->process || !task->process ||
            t->process->parent != task->process->generation ||
            t->process->uid != task->process->uid || t->process->domain != task->process->domain ||
            t->ns.user != task->ns.user || fs_locked(t)) return -EACCES;
        char path[64], line[128];
        snprintf(path, sizeof(path), "/proc/%d/status", t->tid);
        FILE *f = fopen(path, "re");
        if (!f) return -errno;
        unsigned mask = 01000;
        while (fgets(line, sizeof(line), f))
            if (sscanf(line, "Umask: %o", &mask) == 1) break;
        fclose(f);
        return mask <= 0777 ? (long)mask : -EIO;
    }
    if (!tree->ns_enabled || !task->ns.user || arg > UINT32_MAX) return -EPERM;
    // close_range 后原控制 FD 可能已复用。只查当前线程仍持有的成员关系，
    // 不恢复控制通道，不允许跨进程查询或导出命名空间描述符。
    if (op == NG_TREE_SELF_NS_ACCESS) {
        if (fs_locked(task)) return -EACCES;
        struct ng_ns_object *ns = arg == CLONE_NEWUSER ? task->ns.user :
            arg == CLONE_NEWPID ? task->ns.pid : arg == CLONE_NEWNET ? task->ns.net : NULL;
        return ns && ns->type == (int)arg ? 0 : -ENOENT;
    }
    struct ng_tree_request q = {.operation = NG_TREE_SELF, .tid = task->tid};
    if (op == NG_TREE_CHILD_NUMBER || op == NG_TREE_CHILD_TARGET || op == NG_TREE_CHILD_REAP) {
        q.operation = op;
        q.pid = (pid_t)arg;
        struct ng_tree_reply child = child_translation(tree, task->process, &q);
        if (child.error) return -child.error;
        return op == NG_TREE_CHILD_TARGET ? child.native : child.pid;
    }
    if (op == NG_TREE_GUEST_UNSHARE) {
        /* A disconnected child may further isolate itself. This cannot
         * create a process, join an existing domain or reverse a denial. */
        // Chromium 在只创建用户域、写完自身映射并主动降权后会再 unshare
        // 验证非特权嵌套。此时尚未创建网络域，不应把网络隔离当作前提。
        // 仅允许嵌套自身，原网络成员关系不变，映射和深度仍由公共路径检查。
        if (!task->user || arg != CLONE_NEWUSER ||
            (!task->net_restricted && (task->effective || task->permitted))) return -EPERM;
        return -select_guest_scopes(tree, task, (uint32_t)arg, 0);
    }
    if (op == NG_TREE_GUEST_CLONE || op == NG_TREE_CANCEL_CLONE) {
        // 独立启动的嵌入式引擎可能先关闭所有非标准 FD。只允许通过原有
        // 审核创建新的子用户域，不得借此进入其他域或改变父进程权限。
        if (!task->user && !fs_locked(task)) {
            if (op == NG_TREE_CANCEL_CLONE && (task->guest_clone & CLONE_NEWUSER)) {
                task->guest_clone = 0;
                return 0;
            }
            if (op == NG_TREE_GUEST_CLONE && (arg & CLONE_NEWUSER))
                return -select_guest_scopes(tree, task, (uint32_t)arg, 1);
        }
        if (!task->user || !task->net_restricted || !fs_locked(task)) return -EPERM;
        if (op == NG_TREE_CANCEL_CLONE) {
            if (task->guest_clone == CLONE_NEWPID) task->guest_clone = 0;
            return 0;
        }
        if (arg != CLONE_NEWPID) return -EPERM;
        return -select_guest_scopes(tree, task, CLONE_NEWPID, 1);
    }
    if (op != NG_TREE_SELF) {
        if (op != NG_TREE_MAP_UID && op != NG_TREE_MAP_GID && op != NG_TREE_DENY_GROUPS)
            return -EPERM;
        if (!task->user || task->process->threads != 1) return -EPERM;
        q.operation = op;
        q.pid = (pid_t)arg;
        return -install_own_map(tree, task, &q);
    }
    struct ng_tree_reply v = tree_request(tree, task->process->leader, &q);
    if (v.error) return -v.error;
    switch (arg) {
    case NG_ID_STATE: return v.mapped;
    case NG_ID_UID: return v.uid;
    case NG_ID_GID: return v.gid;
    case NG_ID_PID: return v.pid;
    case NG_ID_PARENT: return v.parent;
    case NG_ID_DEPTH: return v.depth;
    case NG_ID_SCOPE: return v.scope;
    case NG_ID_NETWORK: return v.network;
    case NG_ID_GENERATION: return v.generation;
    case NG_ID_USER: return v.user_scope;
    case NG_ID_VIEW: return v.guest_view;
    default: return -EINVAL;
    }
}

static int reject_tree_call(struct ng_tree *tree, struct ng_task *caller, int nr, int target, int error) {
    if (tree_return(caller, -(long)error)) return -1;
    tree->access_denied++;
    TREE_LOG("denied tid=%d nr=%d target=%d errno=%d", caller->tid, nr, target, error);
    return 0;
}

static int deny_tree_call(struct ng_tree *tree, struct ng_task *caller, int nr, int target) {
    return reject_tree_call(tree, caller, nr, target, EPERM);
}

/* The target of a process_vm_* or signal call is a scalar, not a mutable
 * user pointer. Restrict the actual calling thread before kernel dispatch.
 * No newly issued pidfd can be used to signal outside the view. */
static int check_task_access(struct ng_tree *tree, struct ng_task *caller,
                             const struct ptrace_syscall_info *info) {
    const int nr = (int)info->seccomp.nr;
    const pid_t id = (pid_t)info->seccomp.args[0];
    int grouped = nr == SYS_tgkill || nr == SYS_rt_tgsigqueueinfo;
    int memory = nr == SYS_process_vm_readv || nr == SYS_process_vm_writev;
    struct ng_process *source = caller->process;
    /* pidfd_send_signal may be aimed at a pidfd inherited from the outer
     * task. A numeric FD is not proof of membership in this domain. */
    if (nr == SYS_pidfd_send_signal)
        return broker.active || source->domain->local || caller->user ? deny_tree_call(tree, caller, nr, id) : 0;
    /* With a native pid namespace the kernel itself resolves relative
     * numbers. Never look them up as supervisor PID numbers. */
    if (source->domain->inode) return 0;
    pid_t target_id = grouped ? (pid_t)info->seccomp.args[1] : id;
    struct ng_task *target = target_id > 0 ? find_task(tree, target_id) : NULL;
    struct ng_process *dest = target ? target->process : NULL;
    if (dest && (!grouped || dest->leader == id) && in_domain(dest, source->domain)
        && dest->uid == source->uid &&
        ((!memory && (caller->ns.user ? caller->ns.user == target->ns.user :
                        caller->user == target->user)) || owned_descendant(tree, source, dest)))
        return 0;
    return deny_tree_call(tree, caller, nr, target_id);
}

static int dispatch_tree_call(struct ng_tree *tree, struct ng_task *task) {
    struct ptrace_syscall_info info = {0};
    long count = ptrace(PTRACE_GET_SYSCALL_INFO, task->tid, sizeof(info), &info);
    if (count < 0) return -1;
    if (count < (long)(offsetof(struct ptrace_syscall_info, seccomp.ret_data) + sizeof(info.seccomp.ret_data))
        || info.op != PTRACE_SYSCALL_INFO_SECCOMP || info.arch != AUDIT_ARCH_AARCH64 ||
        task->transition.call) return transition_error(task, "entry");
    if (info.seccomp.ret_data == NG_FILTER_EVENT && info.seccomp.nr == SYS_seccomp) {
        TREE_LOG("filter request tid=%d op=%u flags=%u program=%d", task->tid,
            (unsigned)info.seccomp.args[0], (unsigned)info.seccomp.args[1], !!info.seccomp.args[2]);
        return 0;
    }
    if (info.seccomp.ret_data == NG_PATH_EVENT || info.seccomp.ret_data == NG_STATIC_DIRECTORY_EVENT) {
        if (!fs_locked(task)) {
            if (info.seccomp.ret_data == NG_STATIC_DIRECTORY_EVENT &&
                info.seccomp.nr == SYS_getdents64 && !task->user && tree->ns_enabled)
                task->directory = (struct ng_directory_read){
                    .fd = (int)info.seccomp.args[0], .buffer = info.seccomp.args[1],
                    .size = (unsigned)info.seccomp.args[2]};
            return 0;
        }
        if (info.seccomp.nr == SYS_getdents64 && fs_is_self_list(task, (int)info.seccomp.args[0]))
            return 0;
        tree->fs_denied++;
        return reject_tree_call(tree, task, info.seccomp.nr, -1, EACCES);
    }
    switch (info.seccomp.nr) {
    case SYS_prctl:
        if (info.seccomp.ret_data == NG_SELF_EVENT && info.seccomp.args[0] == NG_FS_CONTROL)
            return tree_return(task, fs_request(tree, task, &info));
        if (info.seccomp.ret_data != NG_SELF_EVENT || info.seccomp.args[0] != NG_SELF_CONTROL) break;
        return tree_return(task, local_identity(tree, task, info.seccomp.args[1], info.seccomp.args[2]));
    case SYS_socket: case SYS_connect: case SYS_bind:
        if (info.seccomp.ret_data != NG_NETWORK_EVENT) break;
        if (task->ns.net ? task->ns.net->restricted : task->net_restricted)
            return deny_tree_call(tree, task, info.seccomp.nr, -1);
        return 0;
    case SYS_unshare: case SYS_clone:
        if (info.seccomp.nr == SYS_clone && (task->new_pid_child ||
            (task->guest_clone && !(task->guest_clone & CLONE_NEWUSER)))
            && task->user && task->ns.user && !(task->effective & NG_CAP_ADMIN)) {
            task->new_pid_child = 0;
            task->guest_clone = 0;
            return deny_tree_call(tree, task, SYS_clone, -1);
        }
        if (info.seccomp.nr == SYS_clone && task->children && task->children->closed)
            return reject_tree_call(tree, task, SYS_clone, -1, ENOMEM);
        if (info.seccomp.nr == SYS_clone && (task->new_pid_child || task->guest_clone ||
             (task->children && task->children->guest)) &&
            (info.seccomp.args[0] & (CLONE_VM | CLONE_THREAD | CLONE_FILES | CLONE_PARENT |
                                      CLONE_SIGHAND | CLONE_FS | NG_NS_MASK))) {
            task->new_pid_child = 0;
            task->guest_clone = 0;
            return deny_tree_call(tree, task, SYS_clone, -1);
        }
        if (info.seccomp.ret_data == NG_NS_EVENT) return enter_transition(tree, task, &info);
        break;
    case SYS_kill: case SYS_tkill: case SYS_tgkill:
    case SYS_rt_sigqueueinfo: case SYS_rt_tgsigqueueinfo:
    case SYS_process_vm_readv: case SYS_process_vm_writev: case SYS_pidfd_open: case SYS_pidfd_send_signal:
        if (info.seccomp.ret_data == NG_ACCESS_EVENT) return check_task_access(tree, task, &info);
        break;
    }
    return transition_error(task, "unknown event");
}

static int register_birth(struct ng_tree *tree, struct ng_task *creator, pid_t tid, int event) {
    struct ng_task *child = find_task(tree, tid);
    if (!child) child = register_task(tree, tid);
    if (!child) return -1;
    if (child->process) { errno = EPROTO; return -1; }
    child->network = creator->network;
    child->net_restricted = creator->net_restricted;
    child->user = creator->user;
    child->mapped = creator->mapped;
    /* Ask the kernel for group membership before opening a process pidfd.
     * A clone event may also create a distinct process. */
    if (event == PTRACE_EVENT_CLONE && syscall(SYS_tgkill, creator->process->leader, tid, 0) == 0) {
        if (verify_birth(tree, creator, child, creator->process->domain) < 0) return -1;
        if (ns_bind(tree, child, creator, creator->process) < 0) return -1;
        if (fs_bind(tree, child, creator)) return -1;
        child->process = creator->process;
        child->process->threads++;
        tree->pending--;
        TREE_LOG("thread tid=%d leader=%d", tid, child->process->leader);
    } else if (bind_process(tree, child, creator) < 0) {
        int saved = errno;
        TREE_LOG("bind failed tid=%d event=%d errno=%d", tid, event, saved);
        errno = saved;
        return -1;
    }
    if (is_retiring(child->process)) stop_process(tree, child->process);
    return child->birth_stop ? resume_task(child, 0) : 0;
}

static int handle_tree_stop(struct ng_tree *tree, pid_t tid, int status) {
    unsigned event = (unsigned)status >> 16;
    int sig = WSTOPSIG(status);
    struct ng_task *task = find_task(tree, tid);
    if (task && task->retire_by && event != PTRACE_EVENT_EXIT) {
        errno = EPROTO;
        return -1;
    }
    if (event == PTRACE_EVENT_STOP) {
        if (!task) {
            task = register_task(tree, tid);
            if (!task) return -1;
            task->birth_stop = 1;
            return 0;
        }
        if (sig == SIGSTOP || sig == SIGTSTP || sig == SIGTTIN || sig == SIGTTOU)
            return ptrace(PTRACE_LISTEN, tid, NULL, NULL);
        return resume_task(task, 0);
    }
    /* A thread group can exit while clone is still in flight. A seized
     * child then reports EXIT before the creator reports its birth, or
     * without a birth notification at all. Only advance the kernel's
     * terminal stop. Never resume a live unbound syscall or signal stop. */
    if (event == PTRACE_EVENT_EXIT && sig == SIGTRAP && (!task || !task->process)) {
        unsigned long exit_status = 0;
        if (ptrace(PTRACE_GETEVENTMSG, tid, NULL, &exit_status) < 0)
            return errno == ESRCH ? 0 : -1;
        TREE_LOG("early exit tid=%d status=%lu", tid, exit_status);
        if (!task) task = register_task(tree, tid);
        if (!task) return -1;
        return resume_task(task, 0);
    }
    if (!task || !task->process) { errno = EPROTO; return -1; }
    unsigned long message = 0;
    switch (event) {
    case PTRACE_EVENT_SECCOMP:
        if (dispatch_tree_call(tree, task) < 0) {
            if (errno != ESRCH) return -1;
            /* A sibling's exit_group may have killed a stopped thread.
             * Do not continue an unverified syscall or retire its owner on
             * ESRCH. waitpid can report the actual exit considerably later. */
            task->retire_by = tree_millis() + 5000;
            tree->awaiting_exit++;
            TREE_LOG("await exit tid=%d after vanished syscall stop", tid);
            return 0;
        }
        break;
    case PTRACE_EVENT_FORK:
    case PTRACE_EVENT_VFORK:
    case PTRACE_EVENT_CLONE:
        if (ptrace(PTRACE_GETEVENTMSG, tid, NULL, &message) < 0 ||
            register_birth(tree, task, (pid_t)message, event) < 0) return -1;
        break;
    case PTRACE_EVENT_EXEC: {
        /* Check the kernel-selected executable while its first instruction
         * is still stopped. Only the pinned NG loader can enter this tree. */
        if (broker.active) {
            char path[64];
            struct stat image;
            snprintf(path, sizeof(path), "/proc/%d/exe", tid);
            if (stat(path, &image) || image.st_dev != broker.loader.st_dev ||
                    image.st_ino != broker.loader.st_ino) return broker_fail(EACCES);
        }
        if (ptrace(PTRACE_GETEVENTMSG, tid, NULL, &message) < 0) return -1;
        if (tree->count_cursor.tid == tid || tree->count_cursor.tid == (pid_t)message)
            ng_alias_close_cursor(&tree->count_cursor);
        struct ng_task *former = find_task(tree, (pid_t)message);
        if (former && former != task) {
            if (former->process != task->process) { errno = EPROTO; return -1; }
            task->network = former->network;
            task->net_restricted = former->net_restricted;
            task->user = former->user;
            task->mapped = former->mapped;
            fs_drop(tree, task->fs);
            task->fs = former->fs;
            former->fs = NULL;
            ns_unbind(tree, &task->ns);
            task->ns = former->ns;
            former->ns = (struct ng_ns_membership){0};
            release_domain(task->children);
            task->children = former->children;
            former->children = NULL;
            retire_task(tree, former);
        }
        task->new_pid_child = 0;
        task->guest_clone = 0;
        task->effective = task->permitted = 0;
        task->process->execs++;
        tree->execs++;
        TREE_LOG("exec host=%d gen=%llu", tid, (unsigned long long)task->process->generation);
        break;
    }
    case PTRACE_EVENT_EXIT:
        break;  /* wait for the kernel terminal status before releasing the PID */
    case 0:
        if (sig == SIGTRAP || sig == SIGSYS || sig == SIGABRT || sig == SIGSEGV) {
            siginfo_t detail = {0};
            if (!ptrace(PTRACE_GETSIGINFO, tid, NULL, &detail))
                TREE_LOG("signal tid=%d signal=%d code=%d syscall=%d", tid, sig, detail.si_code,
                         sig == SIGSYS && detail.si_code == SYS_SECCOMP ? detail.si_syscall : -1);
            if (tree->fs_display && sig == SIGSEGV && detail.si_code > 0) {
                struct user_pt_regs regs;
                struct iovec state = { &regs, sizeof(regs) };
                char name[64], line[768];
                snprintf(name, sizeof(name), "/proc/%d/maps", tid);
                FILE *in = fopen(name, "re");
                if (in && !ptrace(PTRACE_GETREGSET, tid, (void *)NT_PRSTATUS, &state)) {
                    while (fgets(line, sizeof(line), in)) {
                        unsigned long lo, hi, off;
                        if (sscanf(line, "%lx-%lx %*s %lx", &lo, &hi, &off) != 3) continue;
                        const char *leaf = strrchr(line, '/');
                        unsigned long addr[] = {regs.pc, regs.regs[30] & 0xffffffffffffUL};
                        for (unsigned i=0; i<2; i++) if (addr[i] >= lo && addr[i] < hi)
                            TREE_LOG("fault tid=%d %s offset=%lx module=%.72s", tid, i ? "lr":"pc",
                                     addr[i] - lo + off, leaf ? leaf + 1 : "anon");
                    }
                }
                if (in) fclose(in);
            }
            if (tree->fs_display && sig == SIGTRAP && detail.si_code > 0) {
                char name[64], field[128];
                snprintf(name, sizeof(name), "/proc/%d/status", tid);
                FILE *in = fopen(name, "re");
                if (in) {
                    while (fgets(field, sizeof(field), in)) {
                        if (!strncmp(field, "Seccomp_filters:", 16))
                            TREE_LOG("signal context tid=%d sealed=%d threads=%u %s", tid, fs_locked(task),
                                     task->process->threads, field);
                    }
                    fclose(in);
                }
            }
        }
        if (sig != (SIGTRAP | 0x80)) return resume_task(task, sig);
        if (task->directory.buffer) {
            struct ptrace_syscall_info info = {0};
            long n = ptrace(PTRACE_GET_SYSCALL_INFO, tid, sizeof(info), &info);
            if (n >= (long)(offsetof(struct ptrace_syscall_info, exit.is_error) + 1) &&
                info.op == PTRACE_SYSCALL_INFO_EXIT && !info.exit.is_error && !fs_locked(task))
                ng_directory_return(tid, &task->directory, info.exit.rval);
            task->directory.buffer = 0;
            break;
        }
        if (finish_transition(tree, task) < 0) return -1;
        if (task->ns.user && (task->user != task->ns.user->key || task->network != task->ns.net->key ||
                task->children != (task->ns.future ? task->ns.future->domain : NULL))) {
            if (ns_bind(tree, task, task, task->process) < 0) return -1;
        }
        break;
    default:
        errno = EPROTO;
        return -1;
    }
    return resume_task(task, 0);
}

static int await_tree(int channel) {
    char ready = 0;
    ssize_t count;
    do { count = recv(channel, &ready, 1, 0); } while (count < 0 && errno == EINTR);
    if (count == 1 && ready == 1) return 0;
    errno = EPIPE;
    return -1;
}

/* Restrict process creation to forms which generate a supervisor event.
 * clone3 uses an indirect flags pointer and cannot be inspected atomically
 * by a classic BPF program. Allow libc to use its legacy clone path. */
static int prepare_tree(int channel, int control, int scoped) {
    if (control) {
        char number[32];
        snprintf(number, sizeof(number), "%d", channel);
        if (fcntl(channel, F_SETFD, 0) < 0 || setenv("NG_TREE_FD", number, 1) < 0) return -1;
    } else {
        close(channel);
        unsetenv("NG_TREE_FD");
    }
    struct sock_filter filters[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AUDIT_ARCH_AARCH64, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_KILL_PROCESS),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_prctl, 0, 5),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, NG_FS_CONTROL, 1, 0),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, NG_SELF_CONTROL, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRACE | NG_SELF_EVENT),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_clone3, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | ENOSYS),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_unshare, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRACE | NG_NS_EVENT),
#define CHECK_TARGET(name) \
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_##name, 0, 1), \
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRACE | NG_ACCESS_EVENT)
        CHECK_TARGET(kill), CHECK_TARGET(tkill), CHECK_TARGET(tgkill),
        CHECK_TARGET(rt_sigqueueinfo), CHECK_TARGET(rt_tgsigqueueinfo),
        CHECK_TARGET(process_vm_readv), CHECK_TARGET(process_vm_writev), CHECK_TARGET(pidfd_open),
        CHECK_TARGET(pidfd_send_signal),
#undef CHECK_TARGET
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, SYS_clone, 0, 5),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])),
        BPF_JUMP(BPF_JMP | BPF_JSET | BPF_K, CLONE_UNTRACED, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM),
        BPF_JUMP(BPF_JMP | BPF_JSET | BPF_K, NG_NS_MASK | CLONE_PARENT, 0, control ? 0 : 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRACE | NG_NS_EVENT),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
    };
    struct sock_fprog program = {.len = sizeof(filters) / sizeof(filters[0]), .filter = filters};
    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) < 0) return -1;
    if (prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &program, 0, 0)) return -1;
    if (scoped && fs_guard()) return -1;
    return broker.active ? broker_install(channel) : 0;
}

static int drain_tree(struct ng_tree *tree, pid_t root, int *status, int *done, int stopping) {
    for (;;) {
        int event;
        pid_t tid = waitpid(-1, &event, __WALL | WNOHANG);
        if (tid == 0) return 0;
        if (tid < 0) {
            if (errno == EINTR) continue;
            if (errno == ECHILD && *done && !tree->tasks) return 1;
            return -1;
        }
        if (WIFSTOPPED(event)) {
            if (handle_tree_stop(tree, tid, event) < 0) {
                int saved = errno;
                struct ng_task *task = find_task(tree, tid);
                TREE_LOG("stop failed tid=%d event=%u signal=%d tracked=%d bound=%d errno=%d",
                         tid, (unsigned)event >> 16, WSTOPSIG(event), task != NULL,
                         task && task->process, saved);
                errno = saved;
                return -1;
            }
            if (stopping || *done) terminate_domain(tree, NULL);
        } else if (WIFEXITED(event) || WIFSIGNALED(event)) {
            struct ng_task *task = find_task(tree, tid);
            if (task) retire_task(tree, task);
            if (tid == root) {
                *status = event;
                *done = 1;
                terminate_domain(tree, NULL);
            }
        }
    }
}

/* Optional read-only bootstrap for a connected task that closes all inherited
 * files at exec. This socket cannot create domains or supply any descriptor.
 * It lives alongside the launcher's private temporary report, outside the root. */
static int identity_endpoint(const char *report, int channel, struct sockaddr_un *address) {
    uint64_t cookie;
    socklen_t size = sizeof(cookie);
    if (getsockopt(channel, SOL_SOCKET, SO_COOKIE, &cookie, &size) || size != sizeof(cookie)) return -1;
    address->sun_family = AF_UNIX;
    int n = snprintf(address->sun_path, sizeof(address->sun_path), "%s.id", report);
    if (n < 0 || (size_t)n >= sizeof(address->sun_path)) { errno = ENAMETOOLONG; return -1; }
    char value[sizeof(address->sun_path) + 24];
    snprintf(value, sizeof(value), "%llu:%s", (unsigned long long)cookie, address->sun_path);
    if (setenv("NG_TREE_META", value, 1)) return -1;
    int endpoint = socket(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (endpoint < 0) return -1;
    int enabled = 1;
    if (setsockopt(endpoint, SOL_SOCKET, SO_PASSCRED, &enabled, sizeof(enabled)) ||
        bind(endpoint, (struct sockaddr *)address, sizeof(*address))) {
        int error = errno;
        close(endpoint);
        errno = error;
        return -1;
    }
    return endpoint;
}

static int watch_tree(pid_t root, int port, int identity, const sigset_t *watched, int offline, int control,
                      int *status, int *stopped) {
    struct ng_tree tree = {.offline = offline, .ns_enabled = identity >= 0, .ns_wait = -1, .fs_listener = -1};
    if (tree.ns_enabled) {
        char proc[4096];
        const char *base = getenv("DDNATV_ROOT");
        tree.fs_display = getenv("NG_SESSION_DISPLAY") != NULL;
        tree.child_audit = tree.fs_display && getenv("NG_SESSION_CHILD_AUDIT") != NULL;
        if (base && snprintf(proc, sizeof(proc), "%s/proc", base) < (int)sizeof(proc))
            lstat(proc, &tree.proc_anchor);
    }
    int signals = signalfd(-1, watched, SFD_CLOEXEC | SFD_NONBLOCK);
    int enabled = 1;
    int done = 0;
    int attached = 0;
    struct ng_task *first = register_task(&tree, root);
    if (signals < 0 || !first || bind_process(&tree, first, NULL) < 0 ||
        setsockopt(port, SOL_SOCKET, SO_PASSCRED, &enabled, sizeof(enabled)) < 0) goto fail;
    long options = PTRACE_O_EXITKILL | PTRACE_O_TRACEFORK | PTRACE_O_TRACEVFORK |
                   PTRACE_O_TRACECLONE | PTRACE_O_TRACEEXEC | PTRACE_O_TRACEEXIT |
                   PTRACE_O_TRACESECCOMP | PTRACE_O_TRACESYSGOOD;
    if (ptrace(PTRACE_SEIZE, root, NULL, (void *)options) < 0) goto fail;
    attached = 1;
    if (tree.fs_display) ng_alias_prepare(&tree.aliases, getenv("DDNATV_ROOT"));
    char ready = 1;
    if (send(port, &ready, 1, MSG_NOSIGNAL) != 1) goto fail;
    struct pollfd events[] = {{signals, POLLIN, 0}, {control ? port : -1, POLLIN, 0},
                              {identity, POLLIN, 0}, {-1, POLLIN, 0}, {-1, POLLIN, 0}};
    for (;;) {
        int result = drain_tree(&tree, root, status, &done, *stopped);
        if (result < 0) goto fail;
        if (tree.ns_dirty && ns_collect(&tree) < 0) goto fail;
        if (tree.cleanup_error) { errno = tree.cleanup_error; goto fail; }
        if (result == 1) break;
        int64_t deadline = tree.deadline;
        if (tree.awaiting_exit) {
            for (struct ng_task *t = tree.tasks; t; t = t->next)
                if (t->retire_by && (!deadline || t->retire_by < deadline))
                    deadline = t->retire_by;
        }
        int64_t timeout = deadline ? deadline - tree_millis() : -1;
        if (deadline && timeout <= 0) { errno = ETIMEDOUT; goto fail; }
        events[3].fd = tree.ns_wait;
        events[4].fd = tree.fs_listener;
        int count = poll(events, 5, (int)timeout);
        if (count == -1 && errno == EINTR) continue;
        if (count < 0) goto fail;
        if (events[3].revents) tree.ns_dirty = 1;
        if (events[0].revents & POLLIN) {
            /* 高频 SIGCHLD 通常只有一条，短读后不再空读一次。信号可以合并，
             * 仍由下一轮 waitpid 排空所有线程，不能只等 ssi_pid 指向的进程。 */
            struct signalfd_siginfo batch[4];
            for (;;) {
                ssize_t n = read(signals, batch, sizeof(batch));
                if (n <= 0) break;
                for (size_t i = 0; i < (size_t)n / sizeof(batch[0]); ++i) {
                    int sig = (int)batch[i].ssi_signo;
                    if (sig != SIGTERM && sig != SIGHUP) continue;
                    if (!*stopped) *stopped = sig;
                    terminate_domain(&tree, NULL);
                }
                if ((size_t)n < sizeof(batch)) break;
            }
        }
        if (events[1].revents & POLLIN) {
            if (broker.active && broker.listener < 0) {
                if (broker_accept(&tree, port, root)) goto fail;
            } else serve_tree_request(&tree, port, 0);
        }
        if (events[2].revents & POLLIN) serve_tree_request(&tree, identity, 1);
        if (events[4].revents & POLLIN) fs_serve_directory(&tree);
        if (events[4].revents & (POLLHUP | POLLERR)) {
            close(tree.fs_listener);
            tree.fs_listener = -1;
        }
        if (events[1].revents & (POLLHUP | POLLERR)) events[1].fd = -1;
    }
    close(signals);
    ng_alias_close_cursor(&tree.count_cursor);
    ng_alias_stop(&tree.aliases);
    if (tree.fs_listener >= 0) close(tree.fs_listener);
    close(port);
    ns_finish(&tree);
    if (tree.ns_enabled)
        TREE_LOG("fs complete created=%u released=%u denied=%u", tree.fs_created, tree.fs_released, tree.fs_denied);
    TREE_LOG("complete root=%d births=%u execs=%u retired=%u pending=%u requests=%u committed=%u rollback=%u denied=%u",
             root, tree.births, tree.execs, tree.retired, tree.pending, tree.requested,
             tree.committed, tree.rolled_back, tree.access_denied);
    return 0;
fail: {
        int saved = errno;
        ng_alias_close_cursor(&tree.count_cursor);
        ng_alias_stop(&tree.aliases);
        TREE_LOG("error root=%d attached=%d errno=%d", root, attached, saved);
        close(port);
        if (!attached) {
            kill(root, SIGKILL);
            while (waitpid(root, NULL, 0) < 0 && errno == EINTR) {}
        } else {
            /* The supervisor exits immediately. EXITKILL covers children
             * still pending registration, as well as the retained pidfds. */
            terminate_domain(&tree, NULL);
        }
        errno = saved;
        return -1;
    }
}
