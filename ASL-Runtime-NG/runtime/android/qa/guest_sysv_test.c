// 只在已经装载 NG 库的普通图形测试会话执行，绝不探测宿主 SysV 系统调用。
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/sem.h>
#include <sys/wait.h>
#include <unistd.h>

#define CHECK(test) do { if (!(test)) { \
    fprintf(stderr, "line %d errno=%d %s\n", __LINE__, errno, #test); return 1; \
} } while (0)

// 先观察到已入队，再提交并立即删除、同 key 重建。即使等待者还没被调度，
// 已成功的 P 也必须成功返回，不能把新集合当作旧集合继续等待。
static int queue_test(key_t key, int mode)
{
    int id = semget(key,1,IPC_CREAT|IPC_EXCL|0600);
    CHECK(id > 0);
    int zero = mode == 2;
    if (zero) CHECK(!semctl(id,0,SETVAL,1));
    pid_t child = fork();
    CHECK(child >= 0);
    if (!child) {
        struct sembuf wait = {0,zero ? 0 : -1,SEM_UNDO};
        struct timespec limit = {5,0};
        int r = semtimedop(id,&wait,1,&limit);
        if (mode == 3) _exit(r == -1 && errno == EIDRM ? 0 : 2);
        _exit(!r ? 0 : 3);
    }
    int cmd = zero ? GETZCNT : GETNCNT;
    int n = 0;
    for (int i = 0; i < 2000 && !(n = semctl(id,0,cmd)); ++i) usleep(1000);
    CHECK(n == 1);
    int status;
    if (mode == 4) {
        CHECK(!kill(child,SIGKILL));
        CHECK(waitpid(child,&status,0) == child && WIFSIGNALED(status));
        CHECK(!semctl(id,0,GETNCNT));
        CHECK(!semctl(id,0,IPC_RMID));
        return 0;
    }
    if (mode == 1) {
        CHECK(!semctl(id,0,SETVAL,1));
    } else if (mode != 3) {
        struct sembuf release = {0,zero ? -1 : 1,0};
        CHECK(!semop(id,&release,1));
    }
    if (mode == 5) {
        // 排队 P 的撤销责任属于等待进程，退出后不能挂在提交 V 的进程上。
        CHECK(waitpid(child,&status,0) == child && WIFEXITED(status) && !WEXITSTATUS(status));
        CHECK(semctl(id,0,GETVAL) == 1);
        CHECK(!semctl(id,0,IPC_RMID));
        return 0;
    }
    CHECK(!semctl(id,0,IPC_RMID));
    int next = semget(key,1,IPC_CREAT|IPC_EXCL|0600);
    CHECK(next > 0);
    CHECK(waitpid(child,&status,0) == child && WIFEXITED(status) && !WEXITSTATUS(status));
    CHECK(semget(key,0,0) == next && semctl(next,0,GETVAL) == 0);
    CHECK(!semctl(next,0,IPC_RMID));
    return 0;
}

int main(void)
{
    const int *abi = dlsym(RTLD_DEFAULT, "ng_guest_sysv_abi");
    CHECK(abi && *abi == 2);
    CHECK(getenv("TMPDIR") && geteuid());
    key_t key = ftok(getenv("TMPDIR"), 'T');
    CHECK(key != (key_t)-1 && key != IPC_PRIVATE);
    int id = semget(key, 2, IPC_CREAT | IPC_EXCL | 0600);
    CHECK(id > 0);
    CHECK(semget(key, 0, 0) == id);
    CHECK(semget(key, 1, IPC_CREAT | IPC_EXCL) == -1 && errno == EEXIST);
    CHECK(semctl(id, 0, SETVAL, 1) == 0);
    struct sembuf pair[] = {{0,-1,0}, {1,-1,IPC_NOWAIT}};
    CHECK(semop(id, pair, 2) < 0 && errno == EAGAIN);
    CHECK(semctl(id, 0, GETVAL) == 1);
    struct timespec short_wait = {0, 3000000};
    pair[1].sem_flg = 0;
    CHECK(semtimedop(id, pair, 2, &short_wait) < 0 && errno == EAGAIN);
    CHECK(!semctl(id,1,GETNCNT) && semctl(id,0,GETVAL) == 1);
    pid_t child = fork();
    CHECK(child >= 0);
    if (!child) {
        struct sembuf ops[] = {{0,-1,SEM_UNDO}, {1,1,0}};
        _exit(semget(key, 0, 0) == id && !semop(id, ops, 2) ? 0 : 1);
    }
    struct timespec deadline = {2,0};
    CHECK(semtimedop(id, pair+1, 1, &deadline) == 0);
    int status;
    CHECK(waitpid(child, &status, 0) == child && WIFEXITED(status) && !WEXITSTATUS(status));
    CHECK(semctl(id,0,GETVAL) == 1);
    CHECK(semctl(id,1,GETVAL) == 0);
    CHECK(!semctl(id,0,IPC_RMID));
    CHECK(semget(key,0,0) < 0 && errno == ENOENT);
    for (int i=0; i<24; ++i) CHECK(!queue_test(key,i%6));
    puts("PASS guest_sysv");
    return 0;
}
