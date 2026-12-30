// cc -O2 -Wall -Wextra -Werror qa/create-unlink.c -o create-unlink
// 在允许 user xattr 的临时目录运行。统计 readlinkat 次数，不依赖机器速度。
#define _GNU_SOURCE
#include <assert.h>
#include <sys/wait.h>
#include <unistd.h>

static unsigned reads;
static ssize_t counted(int dir, const char *name, char *buf, size_t len) {
    ++reads;
    return readlinkat(dir, name, buf, len);
}
#define readlinkat counted
#include "../store.c"
#undef readlinkat

static int create(struct ng_store *s, const char *name) {
    return ng_create(s, name, (struct ng_owner){1001,1001}, 0600, O_RDWR);
}

int main(void) {
    char tmp[] = "./ng-create-unlink-XXXXXX";
    assert(mkdtemp(tmp));
    int root = open(tmp, O_DIRECTORY | O_RDONLY);
    struct ng_store s;
    assert(root >= 0 && !ng_init(&s, root));
    char name[32];
    for (int i = 0; i < 512; ++i) {
        snprintf(name, sizeof(name), "existing%d", i);
        assert(!close(create(&s, name)));
    }
    // rsync 等工具用目录探测与普通文件打开组成两次调用，保留各自的 errno。
    int probe = O_PATH | O_DIRECTORY | O_NOFOLLOW;
    assert(ng_open(&s, "existing0", probe) == -1 && errno == ENOTDIR);
    assert(ng_open(&s, "absent", probe) == -1 && errno == ENOENT);
    assert(!close(ng_open(&s, "existing0", O_RDONLY | O_NOFOLLOW)));
    // 首次需要建立完整索引，其后每次只有目标名字需要查一次。
    reads = 0;
    for (int i = 0; i < 256; ++i) {
        assert(!close(create(&s, "temp")));
        assert(!ng_unlink(&s, "temp"));
    }
    printf("256 alternating create/unlink readlinkat=%u\n", reads);
    assert(reads >= 512 + 256 && reads < 2048);

    // 若冷缓存错误地只记录新对象，删掉旧对象会破坏已有硬链接。
    assert(!ng_link(&s, "existing0", "peer"));
    assert(!close(create(&s, "temp")));
    assert(!ng_unlink(&s, "temp"));
    assert(!ng_unlink(&s, "existing0"));
    assert(!close(ng_open(&s, "peer", O_RDONLY)));
    assert(!ng_unlink(&s, "peer"));

    // 另一进程创建硬链接，随后本进程再次发布新对象，不能把别名失效覆盖掉。
    int data = create(&s, "live");
    assert(data >= 0 && write(data, "Z", 1) == 1);
    pid_t pid = fork();
    if (!pid) _exit(ng_link(&s, "live", "second") != 0);
    int status;
    assert(pid > 0 && waitpid(pid, &status, 0) == pid && status == 0);
    assert(!close(create(&s, "new")));
    assert(create(&s, "new") < 0 && errno == EEXIST);
    assert(!ng_unlink(&s, "live"));
    char ch;
    int remaining = ng_open(&s, "second", O_RDONLY);
    assert(remaining >= 0 && read(remaining, &ch, 1) == 1 && ch == 'Z');
    close(remaining);
    assert(!ng_unlink(&s, "second"));
    assert(pread(data, &ch, 1, 0) == 1 && ch == 'Z');
    close(data);
    assert(!ng_unlink(&s, "new"));

    // 代际属性格式异常时必须逐次完整计数，不能使用上次的单链接判断。
    assert(!ng_link(&s, "existing1", "third"));
    assert(!fsetxattr(s.names, alias_key, "?", 1, XATTR_CREATE));
    reads = 0;
    assert(!ng_unlink(&s, "existing1"));
    assert(!close(ng_open(&s, "third", O_RDONLY)));
    assert(!ng_unlink(&s, "third"));
    assert(reads >= 1023 && !ng_batch.ready);
    assert(!fremovexattr(s.names, alias_key));

    for (int i = 2; i < 512; ++i) {
        snprintf(name, sizeof(name), "existing%d", i);
        assert(!ng_unlink(&s, name));
    }
    close(s.names);
    close(s.objects);
    assert(!unlinkat(root, "names", AT_REMOVEDIR));
    assert(!unlinkat(root, "objects", AT_REMOVEDIR));
    close(root);
    assert(!rmdir(tmp));
    puts("PASS alternating creates, alias invalidation, failed publish, open FD");
    return 0;
}
