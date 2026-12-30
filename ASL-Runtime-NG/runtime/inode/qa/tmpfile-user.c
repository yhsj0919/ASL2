// 普通用户：匿名临时文件缺少安全发布能力时，调用方应能原子替换同目录配置。
// 只使用自己的临时目录，不依赖 Qt 版本或既有用户文件。
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#define CHECK(expr) do { if (!(expr)) { \
    fprintf(stderr, "line %d: %s (%s)\n", __LINE__, #expr, strerror(errno)); return 1; \
} } while (0)

int main(void) {
    CHECK(geteuid() != 0);
    char dir[] = "/tmp/ng-tmpfile-user-XXXXXX";
    CHECK(mkdtemp(dir));
    int parent = open(dir, O_DIRECTORY | O_RDONLY | O_CLOEXEC);
    CHECK(parent >= 0);
    CHECK(open(dir, O_TMPFILE | O_RDWR, 0600) < 0 && errno == EOPNOTSUPP);
    CHECK(openat(parent, ".", O_TMPFILE | O_WRONLY | O_CLOEXEC, 0600) < 0 && errno == EOPNOTSUPP);
    CHECK(openat(parent, "missing", O_TMPFILE | O_RDWR, 0600) < 0 && errno == ENOENT);
    CHECK(open(dir, O_TMPFILE | O_RDONLY, 0600) < 0 && errno == EINVAL);
    CHECK(!chmod(dir, 0500));
    CHECK(open(dir, O_TMPFILE | O_RDWR, 0600) < 0 && errno == EACCES);
    CHECK(!chmod(dir, 0700));
    for (int i = 0; i < 2; ++i) {
        char pattern[128];
        snprintf(pattern, sizeof(pattern), "%s/.temporary-XXXXXX", dir);
        int fd = mkstemp(pattern);
        CHECK(fd >= 0 && write(fd, &i, sizeof(i)) == sizeof(i));
        struct stat a, b;
        CHECK(!fstat(fd, &a) && a.st_uid == geteuid() && a.st_gid == getegid());
        CHECK(!fsync(fd) && !close(fd));
        CHECK(!renameat(AT_FDCWD, pattern, parent, "config"));
        CHECK(!fstatat(parent, "config", &b, 0));
        CHECK(a.st_dev == b.st_dev && a.st_ino == b.st_ino && a.st_uid == b.st_uid &&
              a.st_gid == b.st_gid && (b.st_mode & 0777) == 0600);
        fd = openat(parent, "config", O_RDWR);
        int value = -1;
        CHECK(fd >= 0 && read(fd, &value, sizeof(value)) == sizeof(value) && value == i);
        CHECK(!close(fd));
    }
    CHECK(!unlinkat(parent, "config", 0) && !close(parent) && !rmdir(dir));
    puts("PASS tmpfile-user");
    return 0;
}
