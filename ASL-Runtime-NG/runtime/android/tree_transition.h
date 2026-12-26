#pragma once

/* Included by guest_tree.h after the task/domain primitives. Only a pending
 * creation transaction or unshare takes an exit stop. A stricter kernel/guest filter
 * wins over TRACE. Namespace arguments and return registers are unchanged. */
#define NG_NS_EVENT 0x4e47
#define NG_ACCESS_EVENT 0x4143
#define NG_SELF_EVENT 0x4e53
#define NG_NS_MASK (CLONE_NEWUSER | CLONE_NEWPID | CLONE_NEWNET | CLONE_NEWNS)

static ino_t task_namespace(pid_t tid, const char *name) {
    char path[64];
    struct stat st;
    snprintf(path, sizeof(path), "/proc/%d/ns/%s", tid, name);
    return stat(path, &st) == 0 ? st.st_ino : 0;
}

static int transition_error(struct ng_task *task, const char *stage) {
    TREE_LOG("transition invalid tid=%d stage=%s flags=%#x", task->tid, stage, task->transition.flags);
    errno = EPROTO;
    return -1;
}

static int enter_transition(struct ng_tree *tree, struct ng_task *task,
                            const struct ptrace_syscall_info *info) {
    struct ng_transition *tx = &task->transition;
    if (info->seccomp.nr == SYS_clone && !task->new_pid_child && !task->guest_clone &&
        !(task->children && task->children->guest) &&
        !(info->seccomp.args[0] & (NG_NS_MASK | CLONE_PARENT | (tree->ns_enabled ? CLONE_FS : 0)))) return 0;
    tx->call = (int)info->seccomp.nr;
    tx->flags = (uint32_t)info->seccomp.args[0];
    if (tx->call == SYS_clone && task->guest_clone) {
        tx->guest_flags = task->guest_clone;
        task->guest_clone = 0;
        if (tx->guest_flags & CLONE_NEWPID) {
            tx->reservation = new_domain(tree, task->process->domain);
            if (!tx->reservation) return -1;
            tx->reservation->local = 1;
            tx->reservation->guest = 1;
        }
    } else if (tx->call == SYS_clone && task->new_pid_child) {
        /* Voluntary NG domain on an ordinary fork. It is never a fallback
         * for a rejected native namespace syscall. Consume even on failure. */
        task->new_pid_child = 0;
        tx->reservation = new_domain(tree, task->process->domain);
        if (!tx->reservation) return -1;
        tx->reservation->local = 1;
    } else if (tx->flags & CLONE_NEWPID) {
        tx->reservation = new_domain(tree, task->process->domain);
        if (!tx->reservation) return -1;
        tx->original_pid = task_namespace(task->tid, "pid");
    }
    if (tx->flags & CLONE_NEWUSER) tx->original_user = task_namespace(task->tid, "user");
    if (tx->flags & CLONE_NEWNET) tx->original_net = task_namespace(task->tid, "net");
    tree->requested++;
    TREE_LOG("request tid=%d call=%s flags=%#x guest=%#x", task->tid,
             tx->call == SYS_clone ? "clone" : "unshare", tx->flags, tx->guest_flags);
    return 0;
}

static int changed_namespace(pid_t tid, const char *kind, ino_t original, uint64_t *id) {
    ino_t current = task_namespace(tid, kind);
    if (!original || !current || current == original) { errno = EPROTO; return -1; }
    *id = current;
    return 0;
}

static int verify_membership(const struct ng_transition *tx, struct ng_task *target) {
    if ((tx->flags & CLONE_NEWUSER) &&
        changed_namespace(target->tid, "user", tx->original_user, &target->user)) return -1;
    if ((tx->flags & CLONE_NEWNET) &&
        changed_namespace(target->tid, "net", tx->original_net, &target->network)) return -1;
    return 0;
}

/* The fork event is the publication point. Even if the child's initial stop
 * arrived first it cannot resume until the identity has been verified. */
static int verify_birth(struct ng_tree *tree, struct ng_task *creator,
                        struct ng_task *child, struct ng_pid_domain *domain) {
    struct ng_transition *tx = &creator->transition;
    if (tx->call) {
        if (tx->call != SYS_clone || tx->published || verify_membership(tx, child))
            return transition_error(creator, "clone membership");
        tx->published = child->tid;
    }
    if (tx->guest_flags & CLONE_NEWUSER) {
        child->user = ++tree->sequence;
        child->mapped = 0;
    }
    if (tx->guest_flags & CLONE_NEWNET) {
        child->network = ++tree->sequence;
        child->net_restricted = 1;
    }
    if (domain != creator->process->domain && !(tx->flags & CLONE_NEWPID) &&
        (tx->reservation || domain->guest)) {
        if (!child->net_restricted || !domain->guest) child->network = domain->id;
        child->net_restricted = 1;
    } else if (domain != creator->process->domain && (tx->reservation || creator->children)) {
        ino_t current = task_namespace(child->tid, "pid");
        ino_t outer = tx->reservation ? tx->original_pid : task_namespace(creator->tid, "pid");
        if (!current || !outer || current == outer || (domain->inode && current != domain->inode))
            return transition_error(creator, "pid membership");
        domain->inode = current;
    }
    return 0;
}

static int finish_transition(struct ng_tree *tree, struct ng_task *task) {
    struct ng_transition *tx = &task->transition;
    struct ptrace_syscall_info info = {0};
    long count = ptrace(PTRACE_GET_SYSCALL_INFO, task->tid, sizeof(info), &info);
    if (count < 0) return -1;
    if (!tx->call || count < (long)(offsetof(struct ptrace_syscall_info, exit.is_error) + 1)
        || info.op != PTRACE_SYSCALL_INFO_EXIT || info.arch != AUDIT_ARCH_AARCH64)
        return transition_error(task, "exit");
    if (info.exit.is_error) {
        if (tx->published) return transition_error(task, "failed after birth");
        tree->rolled_back++;
    } else {
        if (tx->call == SYS_unshare) {
            if (info.exit.rval || verify_membership(tx, task))
                return transition_error(task, "unshare membership");
            if (tx->reservation) {
                release_domain(task->children);
                task->children = tx->reservation;
                tx->reservation = NULL;
            }
        } else if (!tx->published || info.exit.rval <= 0) {
            return transition_error(task, "missing birth");
        }
        tree->committed++;
    }
    TREE_LOG("resolve tid=%d call=%s flags=%#x result=%lld birth=%d %s", task->tid,
             tx->call == SYS_clone ? "clone" : "unshare", tx->flags,
             (long long)info.exit.rval, tx->published, info.exit.is_error ? "rollback" : "commit");
    release_domain(tx->reservation);
    *tx = (struct ng_transition){0};
    return 0;
}
