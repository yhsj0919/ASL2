// 在支持 user xattr 的 Linux 临时目录中运行。
// cc -O2 -Wall -Wextra -Werror qa/session-alias-test.c -o session-alias-test
#define _GNU_SOURCE
#include <assert.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <sys/xattr.h>
#include <sys/wait.h>
#include <unistd.h>
#include "../../android/tree_alias.h"

static struct ng_alias_snapshot *active;
static int fast;

static int probe_single(int names, const char *id) {
    struct stat st;
    assert(!fstat(names, &st));
    int single = ng_alias_unique(active, st.st_dev, st.st_ino, strtoull(id, NULL, 16));
    fast += single;
    return single;
}

#define NG_SCOPED_ABI 1
#define NG_STORE_SINGLE probe_single
#include "../store.c"

static const char generation_key[] = "user.ng.alias.v1";
static const char single[] = "fedcba9876543210";
static const char paired[] = "0123456789abcdef";
static const char token[] = "0000000000000001";

static int make_dir(int parent, const char *name) {
    assert(!mkdirat(parent, name, 0700));
    int fd = openat(parent, name, O_DIRECTORY | O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
    assert(fd >= 0);
    return fd;
}

// 与实际删除端一致，先持有 names 排他锁并解析当前名字。位图的负命中
// 只说明已找到的对象没有其他名字，不能拿它判断一个 ID 是否存在。
static int unique_locked(struct ng_alias_snapshot *snapshot, int names, const char *key) {
    struct stat st;
    char id[17];
    assert(!fstat(names, &st));
    assert(readlinkat(names, key, id, sizeof(id)) == 16);
    id[16] = 0;
    assert(strspn(id, "0123456789abcdef") == 16);
    return ng_alias_unique(snapshot, st.st_dev, st.st_ino, strtoull(id, NULL, 16));
}

int main(void) {
    char tmp[] = "./ng-session-alias-XXXXXX";
    assert(mkdtemp(tmp));
    char *base = realpath(tmp, NULL);
    assert(base);
    int root = open(base, O_DIRECTORY | O_RDONLY | O_CLOEXEC);
    assert(root >= 0);
    int var = make_dir(root, "var"), lib = make_dir(var, "lib");
    int store = make_dir(lib, "ng-inode"), names = make_dir(store, "names");
    assert(!symlinkat(single, names, "legacy"));
    assert(!symlinkat(paired, names, "legacy-peer"));
    assert(!symlinkat(paired, names, token));

    uint64_t generation[2] = {0};
    assert(!ng_alias_snapshot_open(base));
    assert(!fsetxattr(names, generation_key, generation, sizeof(generation), XATTR_CREATE));
    assert(!ng_alias_snapshot_open(base));
    generation[0] = 17;
    assert(!fsetxattr(names, generation_key, generation, 1, XATTR_REPLACE));
    assert(!ng_alias_snapshot_open(base));
    assert(!fsetxattr(names, generation_key, generation, sizeof(generation), XATTR_REPLACE));
    assert(!flock(names, LOCK_EX | LOCK_NB));
    assert(!ng_alias_snapshot_open(base));
    assert(!flock(names, LOCK_UN));

    struct ng_alias_snapshot *s = ng_alias_snapshot_open(base);
    assert(s && !flock(names, LOCK_EX | LOCK_NB));
    assert(unique_locked(s, names, "legacy") == 1);
    assert(!unique_locked(s, names, token) && !unique_locked(s, names, "legacy-peer"));
    assert(!symlinkat("aabbccddeeff0022", names, "fresh"));
    assert(unique_locked(s, names, "fresh") == 1);
    assert(!unlinkat(names, token, 0));
    assert(!unique_locked(s, names, "legacy-peer")); // 旧快照仍保守回退。

    // 发布已有对象的别名前先撤销代际。中断以及下一代都不能沿用旧结论。
    assert(!fremovexattr(names, generation_key));
    assert(!unique_locked(s, names, "legacy"));
    assert(!symlinkat(single, names, token));
    generation[1]++;
    assert(!fsetxattr(names, generation_key, generation, sizeof(generation), XATTR_CREATE));
    assert(!unique_locked(s, names, "legacy"));
    assert(!flock(names, LOCK_UN));
    ng_alias_snapshot_close(s);

    s = ng_alias_snapshot_open(base);
    assert(s && !flock(names, LOCK_EX | LOCK_NB));
    assert(!unique_locked(s, names, token));
    assert(unique_locked(s, names, "legacy-peer") == 1);
    // 替换整个 names，即使复制代际值，也必须核对实际目录的设备号和 inode。
    assert(!renameat(store, "names", store, "previous"));
    int replacement = make_dir(store, "names");
    assert(!flock(replacement, LOCK_EX | LOCK_NB));
    assert(!fsetxattr(replacement, generation_key, generation, sizeof(generation), XATTR_CREATE));
    assert(!symlinkat(paired, replacement, token));
    assert(!symlinkat(paired, replacement, "alias"));
    assert(!unique_locked(s, replacement, token));
    assert(!flock(replacement, LOCK_UN));
    ng_alias_snapshot_close(s);

    // 读取错误、目标过长或不是十六进制时，禁止发布部分扫描的结果。
    const char *bad[] = {"0123456789abcdef0", "0123456789abcdeg", "1234"};
    for (size_t i = 0; i < sizeof(bad) / sizeof(bad[0]); i++) {
        assert(!symlinkat(bad[i], replacement, "broken"));
        assert(!ng_alias_snapshot_open(base));
        assert(!unlinkat(replacement, "broken", 0));
    }
    assert(!mkdirat(replacement, "broken", 0700));
    assert(!ng_alias_snapshot_open(base));
    assert(!unlinkat(replacement, "broken", AT_REMOVEDIR));
    assert(!unlinkat(replacement, token, 0) && !unlinkat(replacement, "alias", 0));
    // 让实际的 ng_link 在子进程中撤销代际，再让父进程删除旧名字。
    // 即使数据 FD 上残留错误的单名计数，也不能丢失另一条硬链接。
    struct ng_store live;
    assert(!ng_init(&live, store));
    active = ng_alias_snapshot_open(base);
    assert(active);
    struct ng_owner owner = {1001, 1001};
    assert(!close(ng_create(&live, "temporary", owner, 0600, O_RDWR)));
    assert(!ng_unlink(&live, "temporary") && fast == 1);
    int data = ng_create(&live, "first", owner, 0600, O_RDWR);
    assert(data >= 0 && write(data, "K", 1) == 1);
    pid_t child = fork();
    if (!child) _exit(ng_link(&live, "first", "peer") != 0);
    int status;
    assert(child > 0 && waitpid(child, &status, 0) == child && status == 0);
    int bogus = 1;
    assert(!fsetxattr(data, count_key, &bogus, sizeof(bogus), 0));
    assert(!ng_unlink(&live, "first") && fast == 1);
    char value;
    int peer = ng_open(&live, "peer", O_RDONLY);
    assert(peer >= 0 && read(peer, &value, 1) == 1 && value == 'K');
    assert(!close(peer) && !ng_unlink(&live, "peer") && fast == 1);
    assert(pread(data, &value, 1, 0) == 1 && value == 'K' && !close(data));
    ng_alias_snapshot_close(active);
    assert(!close(live.names) && !close(live.objects));
    assert(!unlinkat(store, "objects", AT_REMOVEDIR));
    assert(!unlinkat(names, token, 0) && !unlinkat(names, "fresh", 0));
    assert(!unlinkat(names, "legacy", 0) && !unlinkat(names, "legacy-peer", 0));
    assert(!close(replacement) && !close(names));
    assert(!unlinkat(store, "names", AT_REMOVEDIR) && !unlinkat(store, "previous", AT_REMOVEDIR));
    assert(!close(store) && !unlinkat(lib, "ng-inode", AT_REMOVEDIR));
    assert(!close(lib) && !unlinkat(var, "lib", AT_REMOVEDIR));
    assert(!close(var) && !unlinkat(root, "var", AT_REMOVEDIR));
    assert(!close(root) && !rmdir(base));
    free(base);
    puts("PASS session alias snapshot, fallback, generation and directory identity");
    return 0;
}
