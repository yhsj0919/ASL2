// cc -O2 -Wall -Wextra -Werror qa/peer-unlink.c -o peer-unlink
// 在支持 user xattr 的 Linux 临时目录运行。默认 500 项，--large 测 40960 项。
#define _GNU_SOURCE
#include <assert.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

static unsigned reads;
static ssize_t counted(int dir, const char *name, char *buf, size_t len) {
    ++reads;
    return readlinkat(dir, name, buf, len);
}
#define readlinkat counted
#include "../store.c"
#undef readlinkat

enum { rounds = 64 };

static void create(struct ng_store *s, const char *name, const char *data) {
    int fd = ng_create(s, name, (struct ng_owner){1001, 1001}, 0600, O_RDWR);
    assert(fd >= 0);
    if (data) assert(write(fd, data, 1) == 1);
    assert(!close(fd));
}

static void check_alias(struct ng_store *s, const char *name, char expected) {
    char ch;
    int fd = ng_open(s, name, O_RDONLY);
    assert(fd >= 0 && read(fd, &ch, 1) == 1 && ch == expected);
    assert(!close(fd));
    assert(!ng_unlink(s, name));
}

// 管道严格交替，保证每次重新取得 names 锁时，另一进程都已改过目录。
// 同时删除对方的新文件和自己的一份旧文件，只缓存本进程新建的 ID 也会退化。
static void turn(struct ng_store *s, int child, int i) {
    char name[32];
    snprintf(name, sizeof(name), "existing%d", 2 * i + child);
    create(s, child ? "child" : "parent", NULL);
    assert(!ng_unlink(s, name));
    if (child || i) assert(!ng_unlink(s, child ? "parent" : "child"));
}

static void notify(int fd) {
    assert(write(fd, "+", 1) == 1);
}

static void await_peer(int fd) {
    char ch;
    assert(read(fd, &ch, 1) == 1 && ch == '+');
}

int main(int argc, char **argv) {
    assert(argc == 1 || (argc == 2 && !strcmp(argv[1], "--large")));
    int entries = argc == 1 ? 500 : 40960;
    char tmp[] = "./ng-peer-unlink-XXXXXX";
    assert(mkdtemp(tmp));
    int root = open(tmp, O_DIRECTORY | O_RDONLY);
    struct ng_store s;
    assert(root >= 0 && !ng_init(&s, root));
    char name[32];
    for (int i = 0; i < entries; ++i) {
        snprintf(name, sizeof(name), "existing%d", i);
        create(&s, name, NULL);
    }
    create(&s, "early", "A");
    assert(!ng_link(&s, "early", "early-peer"));
    create(&s, "late", "B");

    int request[2], reply[2];
    assert(!pipe(request) && !pipe(reply));
    reads = 0;
    struct timespec start, end;
    assert(!clock_gettime(CLOCK_MONOTONIC, &start));
    pid_t pid = fork();
    assert(pid >= 0);
    if (!pid) {
        close(request[1]);
        close(reply[0]);
        for (int i = 0; i < rounds; ++i) {
            await_peer(request[0]);
            turn(&s, 1, i);
            notify(reply[1]);
        }
        assert(write(reply[1], &reads, sizeof(reads)) == sizeof(reads));
        // 等父进程热身完毕再为旧对象新增别名，验证跨进程失效。
        await_peer(request[0]);
        assert(!ng_link(&s, "late", "late-peer"));
        _exit(0);
    }
    close(request[0]);
    close(reply[1]);
    for (int i = 0; i < rounds; ++i) {
        turn(&s, 0, i);
        notify(request[1]);
        await_peer(reply[0]);
    }
    assert(!ng_unlink(&s, "child"));
    unsigned peer_reads;
    assert(read(reply[0], &peer_reads, sizeof(peer_reads)) == sizeof(peer_reads));
    assert(!clock_gettime(CLOCK_MONOTONIC, &end));
    unsigned parent_reads = reads;
    printf("%d names, %d unlinks, readlinkat parent=%u child=%u, %.1f ms\n",
           entries, 4 * rounds, parent_reads, peer_reads,
           (end.tv_sec - start.tv_sec) * 1000.0 + (end.tv_nsec - start.tv_nsec) / 1e6);

    assert(!ng_unlink(&s, "early"));
    check_alias(&s, "early-peer", 'A');
    notify(request[1]);
    int status;
    assert(waitpid(pid, &status, 0) == pid && WIFEXITED(status) && !WEXITSTATUS(status));
    close(request[1]);
    close(reply[0]);
    assert(!ng_unlink(&s, "late"));
    check_alias(&s, "late-peer", 'B');

    // 其余只用作背景数据，逐项清理已知的单链接，避免大目录清理触发额外扫描。
    for (int i = 2 * rounds; i < entries; ++i) {
        char id[17];
        snprintf(name, sizeof(name), "existing%d", i);
        assert(!ng_resolve(s.names, name, id));
        assert(!unlinkat(s.names, name, 0));
        assert(!unlinkat(s.objects, id, 0));
    }
    close(s.names);
    close(s.objects);
    assert(!unlinkat(root, "names", AT_REMOVEDIR));
    assert(!unlinkat(root, "objects", AT_REMOVEDIR));
    close(root);
    assert(!rmdir(tmp));

    // 以调用次数判定，避免 CPU 频率和闪存速度影响。允许首轮建索引和哈希碰撞回退。
    unsigned limit = rounds * entries / 2;
    assert(parent_reads >= 2 * rounds && parent_reads < limit);
    assert(peer_reads >= 2 * rounds && peer_reads < limit);
    puts("PASS alternating peer deletion, pre-existing and newly linked aliases");
    return 0;
}
