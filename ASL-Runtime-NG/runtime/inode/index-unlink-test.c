// Standalone Linux/Android test. Run in a writable scratch directory.
// cc -O2 -Wall -Wextra -Werror index-unlink-test.c -o index-unlink-test
#define _GNU_SOURCE
#include <assert.h>
#include <errno.h>
#include <sys/wait.h>
#include <unistd.h>

static unsigned resolutions;
static ssize_t measured_readlink(int dir, const char *name, char *buf, size_t n) {
    ++resolutions;
    return readlinkat(dir, name, buf, n);
}

// 模拟名字已删除但对象删除失败，检查回滚不会把仍存活的别名误判成单名。
static int fail_objects = -1;
static int test_unlinkat(int dir, const char *name, int flags) {
    if (dir == fail_objects) {
        fail_objects = -1;
        errno = EIO;
        return -1;
    }
    return unlinkat(dir, name, flags);
}

#define NG_SCOPED_ABI 1
#define readlinkat measured_readlink
#define unlinkat test_unlinkat
#include "store.c"
#undef unlinkat
#undef readlinkat

static int create(struct ng_store *s, const char *name) {
    int fd = ng_create(s, name, (struct ng_owner){1001, 1001}, 0600, O_RDWR);
    assert(fd >= 0);
    return fd;
}

static void wait_ok(pid_t child) {
    int status;
    assert(child > 0 && waitpid(child, &status, 0) == child);
    assert(WIFEXITED(status) && !WEXITSTATUS(status));
}

static void serial(char key[17], unsigned i) {
    snprintf(key, 17, "%016x", i);
}

static const char a[] = "ffbbccdd00000001", b[] = "ffbbccdd00000002", c[] = "ffbbccdd00000003";

static void transient_pair(struct ng_store *s) {
    // 模拟刚启动的进程，排除旧表或监督器已知道唯一名字的情况。
    assert(!fremovexattr(s->names, alias_key));
    resolutions = 0;
    int data = create(s, a);
    assert(!ng_links.removals.ready);
    assert(!ng_link(s, a, b));
    char id[17];
    assert(!ng_resolve(s->names, a, id));
    assert(ng_count_locked(s->names, id, NULL, NULL, a) == 2);
    assert(ng_count(s->names, id) == 2);
    assert(!ng_unlink(s, b));
    assert(ng_count(s->names, id) == 1);
    fail_objects = s->objects;
    assert(ng_unlink(s, a) == -1 && errno == EIO && fail_objects == -1);
    assert(ng_count(s->names, id) == 1);
    assert(!ng_unlink(s, a));
    struct stat st;
    assert(!fstat(data, &st) && !st.st_nlink);
    close(data);
    printf("100K+ names, link, stat, fstat, unlink and rollback readlinkat=%u\n", resolutions);
    assert(resolutions < 20 && !ng_links.removals.ready);
}

static void pair_invalidation(struct ng_store *s) {
    // 本进程换代时保留大表，其他进程换代则需要重建。两种情形都要看见第三名。
    char id[17];
    for (int remote = 0; remote <= 1; ++remote) {
        close(create(s, a));
        assert(!ng_resolve(s->names, a, id));
        assert(!ng_link(s, a, b));
        if (remote) {
            pid_t child = fork();
            if (!child) _exit(ng_link(s, b, c) != 0);
            wait_ok(child);
        } else assert(!ng_link(s, b, c));
        assert(ng_count(s->names, id) == 3);
        assert(!ng_unlink(s, a) && !ng_unlink(s, b));
        assert(ng_count(s->names, id) == 1);
        assert(!close(ng_open(s, c, O_RDONLY)));
        assert(!ng_unlink(s, c));
    }
    // 删除不会换代。父进程不能仅凭旧记录假定两个名字都还活着。
    close(create(s, a));
    assert(!ng_resolve(s->names, a, id));
    assert(!ng_link(s, a, b));
    pid_t child = fork();
    if (!child) _exit(ng_unlink(s, a) != 0);
    wait_ok(child);
    assert(ng_count(s->names, id) == 1);
    assert(!ng_link(s, b, c));
    // 发布失败时，旧代已撤销。必须重查，不能使用未提交的候选。
    assert(ng_link(s, b, c) == -1 && errno == EEXIST);
    resolutions = 0;
    assert(ng_count(s->names, id) == 2 && resolutions > 100);
    assert(!ng_unlink(s, b) && !ng_unlink(s, c));
}

static void overflow_index(struct ng_store *s) {
    // 超出 65536 个槽。只添加无关的索引项，用真实对象做删除、加链接与回滚。
    enum { begin = 1328, end = begin + 100000 };
    char key[17], target[17];
    for (unsigned i = begin; i < end; ++i) {
        serial(key, i);
        serial(target, i + 1);
        assert(!symlinkat(target, s->names, key));
    }
    close(create(s, "cold"));
    close(create(s, "rollback"));
    int data = create(s, "held");
    assert(write(data, "K", 1) == 1);
    assert(!ng_link(s, "held", "before-scan"));
    assert(!fremovexattr(s->names, alias_key));
    assert(!symlinkat("invalid", s->names, "broken"));
    assert(ng_unlink(s, "cold") == -1 && errno == EIO);
    assert(!ng_links.removals.ready && !ng_links_busy);
    assert(!unlinkat(s->names, "broken", 0));
    resolutions = 0;
    assert(!ng_unlink(s, "cold"));
    unsigned cold = resolutions;
    assert(cold >= end - begin && ng_links.removals.ready);

    resolutions = 0;
    for (unsigned i = 0; i < 32; ++i) {
        close(create(s, "hot"));
        assert(!ng_unlink(s, "hot"));
    }
    printf("100K+ names, cold readlinkat=%u, 32 hot unlinks=%u\n", cold, resolutions);
    assert(resolutions == 32);
    fail_objects = s->objects;
    assert(ng_unlink(s, "rollback") == -1 && errno == EIO && fail_objects == -1);
    assert(!close(ng_open(s, "rollback", O_RDONLY)));
    assert(!ng_unlink(s, "rollback"));

    // 首次扫描前加入的别名必须被位图覆盖。错误的用户计数不可影响删除。
    int bogus = 1;
    assert(!fsetxattr(data, count_key, &bogus, sizeof(bogus), 0));
    assert(!ng_unlink(s, "held"));
    assert(!ng_resolve(s->names, "before-scan", target));
    resolutions = 0;
    assert(ng_count(s->names, target) == 1);
    assert(resolutions >= end - begin - NG_LINK_SLOTS);
    assert(!ng_unlink(s, "before-scan"));
    char ch;
    assert(pread(data, &ch, 1, 0) == 1 && ch == 'K');
    close(data);
    transient_pair(s);
    for (unsigned i = begin; i < end; ++i) {
        serial(key, i);
        assert(!unlinkat(s->names, key, 0));
    }
}

int main(void) {
    char tmp[] = "./ng-unlink-XXXXXX";
    assert(mkdtemp(tmp));
    int dir = open(tmp, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    struct ng_store s;
    assert(dir >= 0 && !ng_init(&s, dir));
    const char *base = "abcabcabcabcabc1", *alias = "abcabcabcabcabc2";
    int data = create(&s, base);
    assert(write(data, "X", 1) == 1);
    struct flock lock = {.l_type = F_WRLCK, .l_whence = SEEK_SET, .l_len = 1};
    assert(fcntl(data, F_SETLK, &lock) == 0);

    char key[17];
    for (unsigned i = 0; i < 1328; i++) {
        serial(key, i);
        close(create(&s, key));
    }
    resolutions = 0;
    for (unsigned i = 0; i < 72; i++) {
        serial(key, i);
        assert(!ng_unlink(&s, key));
    }
    printf("72 unlinks in 1329 names, readlinkat=%u\n", resolutions);
    assert(resolutions < 2000);

    // Exercise the size of a populated Plasma space. Populate only the
    // private index with unrelated names, then measure two live unlinks.
    char target[17];
    for (unsigned i = 1328; i < 22619; i++) {
        serial(key, i);
        serial(target, i + 1);
        assert(!symlinkat(target, s.names, key));
    }
    close(create(&s, "large-scan"));
    close(create(&s, "large-hot"));
    // 上面直接写了索引。撤销旧代，确保本轮确实在 22K 个名字上建表。
    assert(!fremovexattr(s.names, alias_key));
    assert(!ng_unlink(&s, "large-scan"));
    resolutions = 0;
    assert(!ng_unlink(&s, "large-hot"));
    printf("hot unlink in 22K names, readlinkat=%u\n", resolutions);
    assert(resolutions < 100);
    resolutions = 0;
    assert(ng_count(s.names, "ffffffffffffffff") == 0);
    assert(resolutions < 100);
    // A single supervised writer can retain unrelated entries across
    // links. Simulate inode recycling for both source and destination.
    // Keep these hash buckets outside the dense sequential keys above.
    const char *first = "aaaaaaaaaaaa6311", *second = "aaaaaaaaaaaa6312";
    close(create(&s, first));
    close(create(&s, second));
    // 单名快删不再枚举旁边的 first。先做一次精确查询，构造两个可复用的旧槽。
    assert(ng_count(s.names, "ffffffffffffffff") == 0);
    assert(!ng_unlink(&s, second));
    uint64_t token;
    struct ng_link_entry *src = ng_link_slot(&ng_links, first, &token);
    struct ng_link_entry *dst = ng_link_slot(&ng_links, second, &token);
    assert(src && src->ino && dst);
    memset(src->id, '0', 16);
    dst->token = token;
    dst->ino = 1;
    memset(dst->id, '0', 16);
    resolutions = 0;
    assert(!ng_link(&s, first, second));
    assert(!memcmp(src->id, dst->id, 16));
    char live[17];
    assert(!ng_resolve(s.names, first, live));
    assert(ng_count(s.names, live) == 2);
    assert(!ng_unlink(&s, second));
    assert(ng_count(s.names, live) == 1);
    assert(!ng_unlink(&s, first));
    printf("link, count and unlink in 22K names, readlinkat=%u\n", resolutions);
    assert(resolutions < 100);
    for (unsigned i = 1328; i < 22619; i++) {
        serial(key, i);
        assert(!unlinkat(s.names, key, 0));
    }
    overflow_index(&s);
    pair_invalidation(&s);

    // Simulate interruption after invalidating the generation. A cold
    // caller must walk the live names again before dropping the object.
    assert(!fremovexattr(s.names, alias_key));
    serial(key, 72);
    resolutions = 0;
    assert(!ng_unlink(&s, key) && resolutions >= 1257);
    pid_t child = fork();
    if (!child) _exit(ng_link(&s, base, alias) != 0);
    wait_ok(child);
    int bogus = 1;
    assert(!fsetxattr(data, count_key, &bogus, sizeof(bogus), 0));
    assert(!ng_unlink(&s, base));
    child = fork();
    if (!child) {
        char ch = 0;
        int fd = ng_open(&s, alias, O_RDWR);
        if (fd < 0 || read(fd, &ch, 1) != 1 || ch != 'X') _exit(1);
        if (fcntl(fd, F_SETLK, &lock) == 0 || (errno != EACCES && errno != EAGAIN)) _exit(2);
        _exit(0);
    }
    wait_ok(child);

    // Legacy arbitrary names must never be mistaken for cached tokens.
    assert(!ng_link(&s, alias, "legacy"));
    assert(!ng_unlink(&s, alias));
    char id[17];
    assert(!ng_resolve(s.names, "legacy", id) && ng_count(s.names, id) == 1);
    assert(!ng_unlink(&s, "legacy"));
    assert(ng_count(s.names, id) == 0);
    char ch;
    assert(pread(data, &ch, 1, 0) == 1 && ch == 'X');
    close(data);

    for (unsigned i = 73; i < 1328; ++i) {
        serial(key, i);
        assert(!ng_unlink(&s, key));
    }
    close(s.names);
    close(s.objects);
    assert(!unlinkat(dir, "names", AT_REMOVEDIR));
    assert(!unlinkat(dir, "objects", AT_REMOVEDIR));
    close(dir);
    assert(!rmdir(tmp));
    puts("PASS invalidation, cross-process links, stale count, record lock, legacy, last unlink");
    return 0;
}
