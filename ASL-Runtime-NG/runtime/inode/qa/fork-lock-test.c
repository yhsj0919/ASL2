// Linux/Android，在可写的空目录运行。也可加 -DNG_SCOPED_ABI 验证受监督版本。
// cc -O2 -Wall -Wextra -Werror qa/fork-lock-test.c -o fork-lock-test
#define _GNU_SOURCE
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <sys/file.h>
#include <sys/wait.h>
#include <unistd.h>

static pid_t child;
static int notify, inherit_next, interrupt_unlock;

// 确定性重现等待锁时 fork 的顺序。子进程保留待加锁 FD，直到父进程
// 完成操作后才用独立打开的 FD 试锁。全程用非阻塞探测，不靠休眠猜时序。
static int intercept_flock(int fd, int op) {
    if (op == LOCK_UN && interrupt_unlock) {
        interrupt_unlock = 0;
        errno = EINTR;
        return -1;
    }
    if (op != LOCK_UN && inherit_next && !--inherit_next) {
        int saved = errno, signal[2];
        int other = openat(fd, ".", O_DIRECTORY | O_CLOEXEC);
        assert(other >= 0 && !flock(other, LOCK_EX | LOCK_NB));
        assert(flock(fd, op | LOCK_NB) == -1 && errno == EWOULDBLOCK);
        assert(!pipe(signal));
        child = fork();
        assert(child >= 0);
        if (!child) {
            char byte;
            close(signal[1]);
            if (read(signal[0], &byte, 1) || fcntl(fd, F_GETFD) < 0) _exit(2);
            _exit(flock(other, LOCK_EX | LOCK_NB) ? 1 : 0);
        }
        close(signal[0]);
        notify = signal[1];
        assert(!flock(other, LOCK_UN) && !close(other));
        interrupt_unlock = 1;
        errno = saved;
    }
    return flock(fd, op);
}

static void verify_unlocked(void) {
    int status;
    assert(child > 0 && !inherit_next && !close(notify));
    assert(waitpid(child, &status, 0) == child && WIFEXITED(status) && !WEXITSTATUS(status));
    assert(!interrupt_unlock);
    child = 0;
}

#define flock(fd, op) intercept_flock(fd, op)
#include "../store.c"

// 只把客体根和内部系统调用映射到测试目录，直接运行 NG 的事务代码。
static const char *g_ddnatv_root = "", *store_path;
#define rewrite_path(path, buf, len) ((void)(buf), (void)(len), store_path)
#define ng_host_call syscall
#define ng_store_open openat
#define NG_TOKEN ".ng-ref/"
static void ng_release(struct ng_store *s) {
    close(s->names);
    close(s->objects);
}
// 恢复测试只用空索引，不应进入回收孤立对象的分支。
#define ng_reference(dir, id, target) (abort(), 0)
#include "../transaction.c"
#undef flock

int main(void) {
    char tmp[] = "./ng-fork-lock-XXXXXX";
    assert(mkdtemp(tmp));
    int root = open(tmp, O_DIRECTORY | O_CLOEXEC);
    struct ng_store store;
    assert(root >= 0 && !ng_init(&store, root));
    store_path = g_ddnatv_root = tmp;
    struct ng_transaction outer = {.root = -1}, inner = {.root = -1};
    inherit_next = 1;
    assert(!ng_begin(&outer) && !ng_begin(&inner));
    ng_end(&inner);
    assert(flock(root, LOCK_EX | LOCK_NB) == -1 && errno == EWOULDBLOCK);
    ng_end(&outer);
    verify_unlocked();

    // 恢复失败须保留 .pending 和原错误，同时放开根锁。再次恢复时让子进程
    // 继承第二把锁（names），确保恢复扫描同样显式解锁。
    int marker = openat(root, ".pending", O_CREAT | O_EXCL | O_WRONLY, 0600);
    assert(marker >= 0 && !close(marker));
    struct ng_transaction recovery = {.root = -1};
    g_ddnatv_root = "";
    inherit_next = 1;
    assert(ng_begin(&recovery) == -1 && errno == ENOENT);
    verify_unlocked();
    g_ddnatv_root = tmp;
    inherit_next = 2;
    assert(!ng_begin(&recovery) && !ng_finish_transaction(&recovery));
    verify_unlocked();

    inherit_next = 1;
    int data = ng_create(&store, "a", (struct ng_owner){1001, 1001}, 0600, O_RDWR);
    assert(data >= 0);
    verify_unlocked();
    inherit_next = 1;
    assert(ng_open(&store, "missing", O_RDONLY) == -1 && errno == ENOENT);
    verify_unlocked();
    inherit_next = 1;
    assert(!ng_link(&store, "a", "b"));
    verify_unlocked();
    inherit_next = 1;
    assert(!ng_unlink(&store, "a"));
    verify_unlocked();

    // 普通 FD 的 close 不能释放仍由调用方另一个 FD 持有的 flock。
    int other = ng_open(&store, "b", O_RDONLY);
    int duplicate = dup(data);
    assert(other >= 0 && duplicate >= 0 && !flock(data, LOCK_EX | LOCK_NB));
    assert(!ng_finish(duplicate, 0));
    assert(flock(other, LOCK_EX | LOCK_NB) == -1 && errno == EWOULDBLOCK);
    assert(!close(other) && !close(data) && !ng_unlink(&store, "b"));
    ng_release(&store);
    assert(!unlinkat(root, "names", AT_REMOVEDIR) && !unlinkat(root, "objects", AT_REMOVEDIR));
    assert(!close(root) && !rmdir(tmp));
    puts("PASS fork before flock: root, nested, recovery, names, EINTR, errno and guest locks");
    return 0;
}
