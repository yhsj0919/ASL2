// 在支持 user xattr 的 Linux 临时目录运行，再加 -DNG_SCOPED_ABI 测监督路径。
// cc -O2 -Wall -Wextra -Werror -pthread qa/live-alias-test.c -o live-alias-test
#define _GNU_SOURCE
#include <assert.h>
#include <inttypes.h>
#include <stdio.h>
#include <sys/wait.h>
#include "../../android/tree_alias.h"

// 只统计客体的读链接调用。初始化走监督器的一次完整扫描，不计入稳态。
static unsigned reads;
static ssize_t counted_readlink(int fd, const char *key, char *out, size_t length) {
    ++reads;
    return readlinkat(fd, key, out, length);
}
#define readlinkat counted_readlink
#include "../store.c"
#undef readlinkat

static const char a[] = "abc0000000000001", b[] = "abc0000000000002";
static const char c[] = "abc0000000000003", d[] = "abc0000000000004";
static const char lone[] = "abc0000000000005";

static int make_dir(int parent, const char *name) {
    assert(!mkdirat(parent, name, 0700));
    int fd = openat(parent, name, O_DIRECTORY | O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    assert(fd >= 0);
    return fd;
}

static int create_data(struct ng_store *s, const char *token) {
    int fd = ng_create(s, token, (struct ng_owner){1001, 1001}, 0600, O_RDWR);
    assert(fd >= 0 && write(fd, "A", 1) == 1);
    return fd;
}

static void assert_data(struct ng_store *s, const char *token) {
    char ch;
    int fd = ng_open(s, token, O_RDONLY);
    assert(fd >= 0 && read(fd, &ch, 1) == 1 && ch == 'A');
    assert(!close(fd));
}

static void reopen_store(struct ng_store *s, int root) {
    // 防止 fork 继承的短命候选或进程内位图掩盖了共享索引未命中。
    assert(!close(s->names) && !close(s->objects));
#ifdef NG_SCOPED_ABI
    memset(&ng_links, 0, sizeof(ng_links));
#else
    memset(&ng_batch, 0, sizeof(ng_batch));
#endif
    assert(!ng_init(s, root));
}

static void check_count(struct ng_store *s, const char *token, int expected) {
    int lock = ng_lock(s, LOCK_SH);
    char id[17];
    assert(lock >= 0 && !ng_resolve(s->names, token, id));
    assert(ng_count_locked(s->names, id, NULL, NULL, token) == expected);
    // fstat 没有已解析的 token，必须核对所有存活候选。
    if (expected > 1) assert(ng_count(s->names, id) == expected);
    ng_finish_lock(lock, 0);
}

static void background(int names, int create) {
    char token[17], id[17];
    for (unsigned i = 1; i <= 100000; ++i) {
        snprintf(token, sizeof(token), "%016x", i);
        if (create) {
            // 奇数乘法保留唯一性，避免全是相同的高位干扰位图对照。
            snprintf(id, sizeof(id), "%016" PRIx64, i * UINT64_C(0x9e3779b97f4a7c15));
            assert(!symlinkat(id, names, token));
        } else assert(!unlinkat(names, token, 0));
    }
}

static void bootstrap(const char *base, int names) {
    static uint64_t serial;
    uint64_t gen[] = {1, ++serial};
    assert(!fsetxattr(names, alias_key, gen, sizeof(gen), 0));
    int stopping = 0;
    struct ng_alias_snapshot *snapshot = ng_alias_scan(base, &stopping);
    assert(snapshot);
    ng_alias_snapshot_close(snapshot);
    assert(fgetxattr(names, ng_peers_key, NULL, 0) > 0);
}

static void round_trip(struct ng_store *s, int root) {
    pid_t child = fork();
    assert(child >= 0);
    if (!child) {
        reopen_store(s, root);
        reads = 0;
        assert(!ng_link(s, b, c));
        assert(!ng_link(s, c, d));
        assert(ng_link(s, a, d) == -1 && errno == EEXIST);
        check_count(s, c, 4);
        _exit(reads >= 128);
    }
    int status;
    assert(waitpid(child, &status, 0) == child && WIFEXITED(status) && !WEXITSTATUS(status));
    check_count(s, a, 4);
    assert(!ng_unlink(s, c));
    check_count(s, d, 3);
    assert(!ng_unlink(s, d));
    check_count(s, b, 2);
}

// 模拟旧库撤代后新增引用、迁移中断和短属性。错误的单名提示绝不能让
// unlink 删除另一个进程仍可通过 b 打开的数据对象。
static void check_stale(struct ng_store *s, int root, const char *base, int broken) {
    int fd = create_data(s, a);
    bootstrap(base, s->names);
    int lock = ng_lock(s, LOCK_EX);
    char id[17];
    assert(lock >= 0 && !ng_resolve(s->names, a, id));
    uint64_t next[] = {2, 34};
    if (broken) {
        struct ng_peers table;
        ssize_t size = fgetxattr(s->names, ng_peers_key, &table, sizeof(table));
        assert(size > 1);
        table.check ^= 1;
        assert(!fsetxattr(s->names, ng_peers_key, &table, broken == 1 ? 1 : size, XATTR_REPLACE));
    } else assert(!fsetxattr(s->names, alias_key, next, sizeof(next), XATTR_REPLACE));
    assert(!symlinkat(id, s->names, b));
    ng_finish_lock(lock, 0);
    reopen_store(s, root);
    check_count(s, b, 2);
    assert(!ng_unlink(s, a));
    assert_data(s, b);
    assert(!ng_unlink(s, b) && !close(fd));
}

// 同一对象的候选超过表容量时不能只计入放得下的部分。覆盖冷迁移和
// 增量加入两个入口，也防止误把 xattr 的容量当作 Linux 的硬链接上限。
static void check_overflow(struct ng_store *s, int root, const char *base) {
    enum { more = 132 };
    char token[17];
    assert(!close(create_data(s, a)));
    bootstrap(base, s->names);
    for (unsigned i = 0; i < more; ++i) {
        snprintf(token, sizeof(token), "%016x", i);
        assert(!ng_link(s, a, token));
    }
    reopen_store(s, root);
    check_count(s, a, 1 + more);
    bootstrap(base, s->names);
    reopen_store(s, root);
    check_count(s, a, 1 + more);
    assert(!ng_unlink(s, a));
    for (unsigned i = 0; i < more; ++i) {
        snprintf(token, sizeof(token), "%016x", i);
        if (i == more - 1) assert_data(s, token);
        assert(!ng_unlink(s, token));
    }
}

int main(void) {
    char tmp[] = "./ng-live-alias-XXXXXX";
    assert(mkdtemp(tmp));
    char *base = realpath(tmp, NULL);
    assert(base);
    int dir = open(base, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    assert(dir >= 0);
    int var = make_dir(dir, "var"), lib = make_dir(var, "lib"), root = make_dir(lib, "ng-inode");
    struct ng_store s;
    assert(!ng_init(&s, root));
    int fd = create_data(&s, a);
    assert(!ng_link(&s, a, b));
    assert(!close(create_data(&s, lone)));
    background(s.names, 1);
    bootstrap(base, s.names);
    // 新进程树只核对目录属性，即使另一个进程正持有锁也不等待或重复预扫。
    struct ng_alias_loader loader = {0};
    int lock = ng_lock(&s, LOCK_EX);
    assert(lock >= 0);
    ng_alias_prepare(&loader, base);
    assert(!loader.active && loader.base == base);
    ng_finish_lock(lock, 0);
    ng_alias_stop(&loader);
    reopen_store(&s, root);
    reads = 0;
    check_count(&s, a, 2);
    assert(!ng_unlink(&s, lone));
    for (unsigned i = 0; i < 8; ++i) round_trip(&s, root);
    // 删除前故意在客体可写的对象 FD 上放入错误的链接数。
    int one = 1;
    assert(!fsetxattr(fd, count_key, &one, sizeof(one), 0));
    assert(!ng_unlink(&s, a));
    check_count(&s, b, 1);
    assert_data(&s, b);
    assert(!ng_unlink(&s, b));
    struct stat st;
    char ch;
    assert(!fstat(fd, &st) && !st.st_nlink && pread(fd, &ch, 1, 0) == 1 && ch == 'A');
    assert(!close(fd));
    printf("100K names, 8 peer rounds, parent readlinkat=%u\n", reads);
    assert(reads < 1024);
    background(s.names, 0);
    check_stale(&s, root, base, 0);
    check_stale(&s, root, base, 1);
    check_stale(&s, root, base, 2);
    check_overflow(&s, root, base);
    assert(!close(create_data(&s, a)) && !ng_link(&s, a, "legacy"));
    bootstrap(base, s.names);
    reopen_store(&s, root);
    check_count(&s, a, 2);
    assert(!ng_unlink(&s, a));
    assert_data(&s, "legacy");
    assert(!ng_unlink(&s, "legacy"));
    assert(!close(s.names) && !close(s.objects));
    assert(!unlinkat(root, "names", AT_REMOVEDIR) && !unlinkat(root, "objects", AT_REMOVEDIR));
    assert(!close(root) && !unlinkat(lib, "ng-inode", AT_REMOVEDIR));
    assert(!close(lib) && !unlinkat(var, "lib", AT_REMOVEDIR));
    assert(!close(var) && !unlinkat(dir, "var", AT_REMOVEDIR));
    assert(!close(dir) && !rmdir(base));
    free(base);
    puts("PASS live alias counts, cross-process, stale, corrupt, overflow and legacy entries");
    return 0;
}
