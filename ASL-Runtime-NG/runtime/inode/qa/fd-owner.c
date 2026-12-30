// FD-OWNER：在普通 NG 空间以客体 root 执行。模拟安装脚本先改临时文件
// 的属主、再替换普通用户配置的流程，不依赖发行版的 sed 实现或实际用户文件。
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

#define CHECK(expr) do { if (!(expr)) { \
    fprintf(stderr, "line %d: %s (%s)\n", __LINE__, #expr, strerror(errno)); return 1; \
} } while (0)

static int check_owner(int fd, const char *path, uid_t uid, gid_t gid) {
    struct stat a, b;
    CHECK(!fstat(fd, &a) && !stat(path, &b));
    CHECK(a.st_dev == b.st_dev && a.st_ino == b.st_ino);
    CHECK(a.st_uid == uid && a.st_gid == gid && b.st_uid == uid && b.st_gid == gid);
    CHECK((a.st_mode & 07777) == 0600 && a.st_mode == b.st_mode);
    return 0;
}

int main(void) {
    CHECK(!geteuid());
    char dir[] = "/tmp/ng-fd-owner-XXXXXX";
    CHECK(mkdtemp(dir) && !chdir(dir));
    int old = open("target", O_CREAT | O_EXCL | O_WRONLY, 0600);
    CHECK(old >= 0 && !close(old) && !chown("target", 1001, 1002));
    int fd = open("temporary", O_CREAT | O_EXCL | O_WRONLY, 0600);
    CHECK(fd >= 0 && write(fd, "abc", 3) == 3);
    // setgid 目录下文件可以继承非零 GID，-1 应保留创建时实际的 GID。
    struct stat initial;
    CHECK(!fstat(fd, &initial));
    CHECK(!rename("temporary", "renamed"));
    struct flock lock = {.l_type = F_WRLCK, .l_whence = SEEK_SET};
    CHECK(!fcntl(fd, F_SETLK, &lock));
    CHECK(!fchown(fd, 1001, (gid_t)-1));
    CHECK(!check_owner(fd, "renamed", 1001, initial.st_gid));
    CHECK(!fchown(fd, (uid_t)-1, 1002));
    CHECK(!check_owner(fd, "renamed", 1001, 1002));
    CHECK(!rename("renamed", "target"));
    CHECK(!check_owner(fd, "target", 1001, 1002));
    // 已有名字上的排他创建必须在打开数据 FD 前失败。保留下方子进程
    // 的 F_GETLK 跨进程检查，父进程自身无法查询到自己的记录锁。
    CHECK(open("target", O_CREAT | O_EXCL | O_WRONLY | O_TRUNC, 0600) < 0 && errno == EEXIST);
    int dirfd = open(".", O_DIRECTORY | O_RDONLY | O_CLOEXEC);
    CHECK(dirfd >= 0);
    CHECK(openat(dirfd, "target", O_CREAT | O_EXCL | O_RDWR | O_NOFOLLOW, 0600) < 0 && errno == EEXIST);
    CHECK(!close(dirfd));
    // 父进程对原 FD 的锁不能因内部额外开关同一 inode 的数据描述符而消失。
    pid_t child = fork();
    CHECK(child >= 0);
    if (!child) {
        if (fcntl(fd, F_GETLK, &lock) || lock.l_type != F_WRLCK) _exit(2);
        if (setgid(1001) || setuid(1001)) _exit(3);
        if (!fchown(fd, 1234, 1234) || errno != EPERM) _exit(4);
        _exit(0);
    }
    int status;
    CHECK(waitpid(child, &status, 0) == child && WIFEXITED(status) && !WEXITSTATUS(status));
    CHECK(write(fd, "d", 1) == 1 && !close(fd));
    fd = open("target", O_RDONLY);
    char buf[5] = {0};
    CHECK(fd >= 0 && !check_owner(fd, "target", 1001, 1002));
    CHECK(read(fd, buf, 4) == 4 && !strcmp(buf, "abcd"));
    CHECK(!close(fd) && !unlink("target") && !chdir("/") && !rmdir(dir));
    puts("PASS fd-owner");
    return 0;
}
