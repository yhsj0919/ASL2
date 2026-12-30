#define _GNU_SOURCE
#include <errno.h>
#include <string.h>
#include <fcntl.h>
#include <limits.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/file.h>
#include <sys/ipc.h>
#include <sys/random.h>
#include <sys/sem.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#define MAX_SEMS 64
#define MAX_UNDO 64
#define MAX_WAITERS 64
#define MAX_QUEUED_OPS 1024
#define WAITING 1
// 自测在调用前确认已加载此实现，避免误把调用交给 Android 内核。
const int ng_guest_sysv_abi = 2;
struct undo { pid_t pid; int adjustment[MAX_SEMS]; };
// 进程可同时有多个等待线程。按票号领取结果，不用 PID 充当请求 ID。
struct waiter {
    uint64_t ticket;
    int64_t deadline;
    pid_t pid;
    int result, blocked, zero;
    unsigned offset, count;
};
struct state {
    int id, count;
    key_t key;
    time_t changed, operated;
    int value[MAX_SEMS];
    pid_t last_pid[MAX_SEMS];
    struct undo undo[MAX_UNDO];
    uint64_t serial;
    unsigned nwait, nops, removed;
    struct waiter queue[MAX_WAITERS];
    struct sembuf ops[MAX_QUEUED_OPS];
};

key_t ftok(const char *path, int id)
{
    struct stat st;
    if (stat(path, &st) < 0) return (key_t)-1;
    return (key_t)(((unsigned)id & 255) << 24 |
                   ((unsigned)st.st_dev & 255) << 16 |
                   ((unsigned)st.st_ino & 65535));
}

static int close_entry(int fd, int answer)
{
    int error = errno;
    close(fd);
    errno = error;
    return answer;
}

static int finish(int lock, int answer)
{
    // 另一线程可能在临界区内 fork。显式解锁，避免依赖子进程关闭继承的 FD。
    int error = errno;
    while (flock(lock, LOCK_UN) < 0 && errno == EINTR) {}
    errno = error;
    return close_entry(lock, answer);
}

static int fail(int lock, int error)
{
    errno = error;
    return finish(lock, -1);
}


/* NG 普通图形会话专用。Android 不允许直接执行 SysV 信号量系统调用。
 * 仅使用普通用户自己的私有会话目录，禁止在共享 /tmp 下按 key 全局查找。
 * 逐级 O_NOFOLLOW 固定目录，目录 FD 同时作为原子操作的互斥锁。 */
static int private_directory(int parent, const char *name)
{
    int d = openat(parent, name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (d < 0) return -1;
    struct stat st;
    if (fstat(d, &st)) return close_entry(d, -1);
    if (!S_ISDIR(st.st_mode) || st.st_uid != geteuid() || (st.st_mode & 0777) != 0700) {
        errno = EACCES;
        return close_entry(d, -1);
    }
    return d;
}

static int lock_namespace(void)
{
    const char *p = getenv("TMPDIR");
    if (!geteuid() || getenv("NG_TREE_FD") || !p || strncmp(p, "/tmp/", 5) ||
        !p[5] || strchr(p+5, '/') || !strcmp(p+5,".") || !strcmp(p+5,"..")) {
        errno = EACCES;
        return -1;
    }
    int temp = open("/tmp", O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (temp < 0) return -1;
    int parent = close_entry(temp, private_directory(temp, p+5));
    if (parent < 0) return -1;
    if (mkdirat(parent, ".ng-sem", 0700) < 0 && errno != EEXIST) return close_entry(parent, -1);
    int dir = close_entry(parent, private_directory(parent, ".ng-sem"));
    if (dir >= 0 && flock(dir, LOCK_EX)) return close_entry(dir, -1);
    return dir;
}

static int read_entry(int dir, const char *name, void *p, size_t len)
{
    int fd = openat(dir, name, O_RDONLY | O_NONBLOCK | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) return -1;
    struct stat st;
    if (fstat(fd,&st)) return close_entry(fd,-1);
    if (st.st_uid != geteuid() || !S_ISREG(st.st_mode) || (st.st_mode & 077)
        || st.st_nlink != 1 || st.st_size != (off_t)len) {
        errno = EIO;
        return close_entry(fd,-1);
    }
    ssize_t n = read(fd,p,len);
    if (n >= 0 && n != (ssize_t)len) errno = EIO;
    return close_entry(fd, n == (ssize_t)len ? 0 : -1);
}

static int load(int dir, int id, struct state *s)
{
    char path[48];
    snprintf(path,sizeof(path),"set-%d",id);
    if (read_entry(dir,path,s,sizeof(*s))) return -1;
    if (s->id == id && s->count > 0 && s->count <= MAX_SEMS) {
        if (s->nwait > MAX_WAITERS || s->nops > MAX_QUEUED_OPS) { errno = EIO; return -1; }
        unsigned used = 0;
        for (unsigned i = 0; i < s->nwait; ++i) {
            struct waiter *w = &s->queue[i];
            if (!w->ticket || w->pid <= 0 || w->offset != used || w->count > s->nops - used ||
                (w->result == WAITING) != (w->count != 0) ||
                w->result > WAITING || w->result < -4095) { errno = EIO; return -1; }
            used += w->count;
        }
        if (s->nops != used) { errno = EIO; return -1; }
        for (int i = 0; i < s->count; ++i)
            if ((unsigned)s->value[i] > 32767) { errno = EIO; return -1; }
        return 0;
    }
    errno = EIO;
    return -1;
}

// 保持旧版 glibc 兼容，随机源失败时不复用 ID 或退回可预测名称。
static int random_word(unsigned *value)
{
    unsigned char *p = (unsigned char *)value;
    size_t left = sizeof(*value);
    while (left) {
        ssize_t n = getrandom(p, left, 0);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) return -1;
        if (!n) { errno = EIO; return -1; }
        p += n;
        left -= (size_t)n;
    }
    return 0;
}

/* 持锁写快照后原子替换。进程异常退出留下的草稿不能冒充已提交状态。 */
static int publish(int dir, const char *path, const void *p, size_t len)
{
    char scratch[48];
    unsigned word;
    if (random_word(&word)) return -1;
    snprintf(scratch,sizeof(scratch),".stage-%08x",word);
    int fd = openat(dir,scratch,O_CREAT|O_EXCL|O_WRONLY|O_CLOEXEC|O_NOFOLLOW,0600);
    if (fd < 0) return -1;
    ssize_t n = write(fd,p,len);
    int error = n < 0 ? errno : EIO;
    if (close(fd)) error = errno;
    else if (n == (ssize_t)len) {
        if (!renameat(dir,scratch,dir,path)) return 0;
        error = errno;
    }
    unlinkat(dir,scratch,0);
    errno = error;
    return -1;
}

static int save(int dir, const struct state *s)
{
    char path[48];
    snprintf(path,sizeof(path),"set-%d",s->id);
    return publish(dir,path,s,sizeof(*s));
}

int semget(key_t key, int count, int flags)
{
    if (count < 0 || count > MAX_SEMS) { errno = EINVAL; return -1; }
    int lock = lock_namespace();
    if (lock < 0) return -1;
    struct state s;
    int id, available = 0;
    if (key != IPC_PRIVATE) {
        char link[64];
        snprintf(link, sizeof(link), "key-%08x", (unsigned)key);
        if (!read_entry(lock,link,&id,sizeof(id))) {
            if (!load(lock, id, &s)) {
                if (s.key != key) return fail(lock, EIO);
                if (!s.removed) {
                    if ((flags & (IPC_CREAT | IPC_EXCL)) == (IPC_CREAT | IPC_EXCL)) return fail(lock, EEXIST);
                    if (count > s.count) return fail(lock, EINVAL);
                    return finish(lock, id);
                }
                // 操作已提交，尚未领取的结果不会阻止同 key 重建新集合。
                errno = ENOENT;
            }
        }
        if (errno != ENOENT || !(flags & IPC_CREAT)) return finish(lock, -1);
    }
    if (!count) return fail(lock, EINVAL);
    for (int attempt = 0; attempt < 64; attempt++) {
        unsigned word;
        if (random_word(&word)) return finish(lock, -1);
        id = (int)(word & INT_MAX);
        if (!id) continue;
        if (load(lock, id, &s) < 0) {
            if (errno != ENOENT) return finish(lock, -1);
            available = 1;
            break;
        }
    }
    if (!available) return fail(lock, ENOSPC);
    s = (struct state){ .id = id, .count = count, .key = key, .changed = time(NULL) };
    if (save(lock, &s) < 0) return finish(lock, -1);
    if (key != IPC_PRIVATE) {
        char link[64];
        snprintf(link, sizeof(link), "key-%08x", (unsigned)key);
        if (publish(lock,link,&id,sizeof(id))) {
            int error = errno;
            snprintf(link,sizeof(link),"set-%d",id);
            unlinkat(lock,link,0);
            return fail(lock,error);
        }
    }
    return finish(lock, id);
}

// 成对 P/V 或 SETVAL 抵消了全部调整时，立即释放进程槽。
static void discard_empty(struct undo *u, int count)
{
    for (int i = 0; i < count; ++i)
        if (u->adjustment[i]) return;
    u->pid = 0;
}

// kill(pid, 0) 对尚未被 wait 的僵尸仍然成功。进程退出就应归还 SEM_UNDO，
// 尤其不能让父进程在等待信号量时必须先调用 waitpid 才能继续。
// /proc 被限制时只信任明确的 ESRCH，不将权限拒绝误判为退出。
static int departed(pid_t pid)
{
    if (pid == getpid()) return 0;
    if (kill(pid,0) < 0) return errno == ESRCH;
    char path[48], buf[512];
    snprintf(path,sizeof(path),"/proc/%d/stat",pid);
    int fd = open(path,O_RDONLY|O_CLOEXEC|O_NOFOLLOW);
    if (fd < 0) return 0;
    ssize_t n = read(fd,buf,sizeof(buf)-1);
    close(fd);
    if (n < 1) return 0;
    buf[n] = 0;
    const char *fields = strrchr(buf,')');
    return fields && fields[1] == ' ' && (fields[2] == 'Z' || fields[2] == 'X');
}

static int reap(struct state *s)
{
    int changed = 0;
    for (int i = 0; i < MAX_UNDO; i++) {
        struct undo *u = &s->undo[i];
        if (u->pid <= 0 || !departed(u->pid)) continue;
        for (int j = 0; j < s->count; j++) {
            if (!u->adjustment[j]) continue;
            int64_t value = (int64_t)s->value[j] + u->adjustment[j];
            s->value[j] = value < 0 ? 0 : value > 32767 ? 32767 : value;
            s->last_pid[j] = u->pid;
        }
        *u = (struct undo){0};
        changed = 1;
    }
    return changed;
}

// 被唤醒的进程可能不是提交 V 的进程。对整组操作试算后再提交，
// 避免前半组已修改值和 SEM_UNDO，后半组阻塞而遗留部分操作。
static int apply_ops(struct state *s, const struct sembuf *ops, unsigned count, struct waiter *w)
{
    int values[MAX_SEMS];
    memcpy(values, s->value, sizeof(values));
    struct undo *owner = NULL, proposed = {0};
    for (unsigned i = 0; i < count; i++)
        if (ops[i].sem_num >= s->count) return -EFBIG;
    for (unsigned i = 0; i < count; i++) {
        unsigned number = ops[i].sem_num;
        int delta = ops[i].sem_op;
        int value = values[number] + delta;
        if ((!delta && value) || value < 0) {
            w->blocked = number;
            w->zero = !delta;
            return (ops[i].sem_flg & IPC_NOWAIT) ? -EAGAIN : WAITING;
        }
        if (value > 32767) return -ERANGE;
        if (delta && (ops[i].sem_flg & SEM_UNDO)) {
            if (!owner) {
                for (int j = 0; j < MAX_UNDO; j++) {
                    if (s->undo[j].pid == w->pid) { owner = &s->undo[j]; break; }
                    if (!s->undo[j].pid && !owner) owner = &s->undo[j];
                }
                if (!owner) return -ENOSPC;
                proposed = *owner;
                proposed.pid = w->pid;
            }
            int64_t adjustment = (int64_t)proposed.adjustment[number] - delta;
            if (adjustment < -32767 || adjustment > 32767) return -ERANGE;
            proposed.adjustment[number] = adjustment;
        }
        values[number] = value;
    }
    if (owner) {
        discard_empty(&proposed, s->count);
        *owner = proposed;
    }
    memcpy(s->value, values, sizeof(values));
    for (unsigned i = 0; i < count; i++) s->last_pid[ops[i].sem_num] = w->pid;
    s->operated = time(NULL);
    return 0;
}

static int64_t monotonic_ns(void)
{
    struct timespec now;
    if (clock_gettime(CLOCK_MONOTONIC, &now)) return -1;
    return (int64_t)now.tv_sec * 1000000000 + now.tv_nsec;
}

// 预留队列槽同时用作完成凭据。整组操作、撤销记录及完成状态共用一次
// rename 提交，让紧随 V 的 IPC_RMID 无法撤回已经发给等待者的许可。
static void complete(struct state *s, unsigned index, int result)
{
    struct waiter *w = &s->queue[index];
    unsigned end = w->offset + w->count;
    memmove(s->ops + w->offset, s->ops + end, (s->nops - end) * sizeof(*s->ops));
    s->nops -= w->count;
    for (unsigned j = index+1; j < s->nwait; j++) s->queue[j].offset -= w->count;
    w->count = 0;
    w->result = result;
}

static void drop(struct state *s, unsigned index)
{
    if (s->queue[index].count) complete(s,index,-EINTR);
    s->nwait--;
    memmove(s->queue+index, s->queue+index+1, (s->nwait-index)*sizeof(*s->queue));
}

// 已退出的进程不能再领取许可。只有值发生改变时才重算仍在等候的向量。
// 每次放行后从队首重查，处理 V -> P -> 等零 之类的连续唤醒。
static int dispatch(struct state *s, int64_t now, int changed)
{
    int dirty = changed;
    for (unsigned i = 0; i < s->nwait;) {
        struct waiter *w = &s->queue[i];
        if (departed(w->pid)) {
            drop(s,i);
            dirty = 1;
            continue;
        }
        if (w->result == WAITING && now >= w->deadline) {
            complete(s,i,-EAGAIN);
            dirty = 1;
        }
        ++i;
    }
    if (!changed || s->removed) return dirty;
    for (unsigned i = 0; i < s->nwait;) {
        struct waiter *w = &s->queue[i];
        if (w->result != WAITING) { ++i; continue; }
        int status = apply_ops(s,s->ops+w->offset,w->count,w);
        if (status != WAITING) complete(s,i,status);
        i = status == 0 ? 0 : i+1;
    }
    return dirty;
}

// 删除后的旧集合只保留尚未领取的结果。最后一位领取者仅回收自己的集合，
// 绝不能按 key 删除同一应用已经重新创建的另一代集合。
static int commit(int dir, const struct state *s)
{
    if (!s->removed || s->nwait) return save(dir,s);
    char path[48];
    snprintf(path,sizeof(path),"set-%d",s->id);
    return unlinkat(dir,path,0);
}

int semctl(int id, int number, int command, ...)
{
    int lock = lock_namespace();
    if (lock < 0) return -1;
    struct state s;
    if (load(lock, id, &s) < 0) return fail(lock, errno == ENOENT ? EINVAL : errno);
    if (s.removed) return fail(lock,EINVAL);
    int64_t now = monotonic_ns();
    if (now < 0) return finish(lock,-1);
    int dirty = dispatch(&s,now,reap(&s));
    if (command == IPC_RMID) {
        s.removed = 1;
        for (unsigned i = 0; i < s.nwait; i++)
            if (s.queue[i].result == WAITING) complete(&s,i,-EIDRM);
        if (commit(lock,&s)) return finish(lock,-1);
        if (s.key != IPC_PRIVATE) {
            char path[64];
            snprintf(path,sizeof(path),"key-%08x",(unsigned)s.key);
            unlinkat(lock,path,0);
        }
        return finish(lock,0);
    }
    if (number < 0 || number >= s.count) return fail(lock, EINVAL);
    if (command == SETVAL) {
        va_list args;
        va_start(args, command);
        int value = va_arg(args, int);
        va_end(args);
        if (value < 0 || value > 32767) return fail(lock, ERANGE);
        s.value[number] = value;
        s.last_pid[number] = getpid();
        s.changed = time(NULL);
        for (int i = 0; i < MAX_UNDO; i++) {
            s.undo[i].adjustment[number] = 0;
            discard_empty(&s.undo[i],s.count);
        }
        dispatch(&s,now,1);
        return finish(lock, save(lock, &s));
    }
    if (dirty && save(lock,&s)) return finish(lock,-1);
    if (command == GETVAL) return finish(lock, s.value[number]);
    if (command == GETPID) return finish(lock, s.last_pid[number]);
    if (command == GETNCNT || command == GETZCNT) {
        int n = 0;
        for (unsigned i = 0; i < s.nwait; ++i) {
            struct waiter *w = &s.queue[i];
            if (w->result == WAITING && w->blocked == number && w->zero == (command == GETZCNT)) n++;
        }
        return finish(lock,n);
    }
    return fail(lock, ENOSYS);
}

static int run_ops(int id, const struct sembuf *ops, size_t count, const struct timespec *timeout)
{
    if (!count || count > 500) { errno = count ? E2BIG : EINVAL; return -1; }
    struct waiter request = { .pid = getpid(), .deadline = INT64_MAX, .result = WAITING };
    if (timeout) {
        if (timeout->tv_sec < 0 || timeout->tv_nsec < 0 || timeout->tv_nsec >= 1000000000L) {
            errno = EINVAL;
            return -1;
        }
        int64_t now = monotonic_ns();
        if (now < 0) return -1;
        if (timeout->tv_sec <= (INT64_MAX - now - timeout->tv_nsec) / 1000000000)
            request.deadline = now + (int64_t)timeout->tv_sec * 1000000000 + timeout->tv_nsec;
    }
    int interrupted = 0;
    for (;;) {
        int lock = lock_namespace();
        if (lock < 0) {
            if (request.ticket && errno == EINTR) { interrupted = EINTR; continue; }
            return -1;
        }
        struct state s;
        if (load(lock, id, &s) < 0) {
            if (request.ticket && errno == EINTR) {
                interrupted = EINTR;
                finish(lock,-1);
                continue;
            }
            return fail(lock, errno == ENOENT ? (request.ticket ? EIDRM : EINVAL) : errno);
        }
        int64_t now = monotonic_ns();
        if (now < 0) return finish(lock,-1);
        if (s.removed && !request.ticket) return fail(lock,EINVAL);
        int dirty = dispatch(&s,now,!s.removed && reap(&s));
        if (!request.ticket) {
            int status = apply_ops(&s,ops,count,&request);
            if (!status) {
                dispatch(&s,now,1);
                return finish(lock,save(lock,&s));
            }
            if (status == WAITING && now >= request.deadline) status = -EAGAIN;
            if (status == WAITING && (s.nwait == MAX_WAITERS || count > MAX_QUEUED_OPS-s.nops))
                status = -ENOSPC;
            if (status < 0) {
                if (dirty && save(lock,&s)) return finish(lock,-1);
                return fail(lock,-status);
            }
            request.ticket = ++s.serial;
            if (!request.ticket) request.ticket = ++s.serial;
            request.offset = s.nops;
            request.count = count;
            memcpy(s.ops+s.nops,ops,count*sizeof(*ops));
            s.nops += count;
            s.queue[s.nwait++] = request;
            dirty = 1;
        } else {
            unsigned i = 0;
            while (i < s.nwait && (s.queue[i].ticket != request.ticket ||
                                  s.queue[i].pid != request.pid)) ++i;
            if (i == s.nwait) return fail(lock,EIDRM);
            int status = s.queue[i].result;
            // 信号与 V 并发时，已提交结果优先。仅未放行的请求可因信号取消。
            if (status != WAITING || interrupted) {
                if (status == WAITING) status = -interrupted;
                drop(&s,i);
                if (commit(lock,&s) < 0) {
                    if (errno == EINTR) { interrupted = EINTR; finish(lock,-1); continue; }
                    return finish(lock,-1);
                }
                return status ? fail(lock,-status) : finish(lock,0);
            }
        }
        if (dirty && save(lock,&s)) return finish(lock,-1);
        finish(lock, 0);
        // 这里只轮询领取凭据，资源已经在提交方的锁内分配。
        int64_t remaining = request.deadline - now;
        long ns = remaining < 5000000 ? remaining : 5000000;
        if (ns > 0 && nanosleep(&(struct timespec){ .tv_nsec = ns }, NULL) < 0) interrupted = errno;
    }
}

int semtimedop(int id, struct sembuf *ops, size_t count, const struct timespec *timeout)
{
    return run_ops(id,ops,count,timeout);
}

int semop(int id, struct sembuf *ops, size_t count)
{
    return run_ops(id,ops,count,NULL);
}
