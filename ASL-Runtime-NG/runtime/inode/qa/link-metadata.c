// 客体 root 回归用例。在临时目录分别验证常规 link 和包管理器的链接回退。
// 同版本重装时先备份旧文件，再以新文件替换原路径，最后清理备份。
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

static int exercise(int dir, mode_t mode, int relative) {
    int fd = openat(dir, "original", O_CREAT | O_WRONLY | O_EXCL, 0600);
    CHECK(fd >= 0);
    CHECK(write(fd, "old", 3) == 3);
    CHECK(close(fd) == 0);
    CHECK(fchmodat(dir, "original", mode, 0) == 0);
    struct stat initial, src, dst;
    CHECK(fstatat(dir, "original", &initial, 0) == 0);
    CHECK((initial.st_mode & 07777) == mode && initial.st_nlink == 1);
    if (relative) CHECK(linkat(dir, "original", dir, "backup", 0) == 0);
    else CHECK(link("original", "backup") == 0);
    CHECK(fstatat(dir, "original", &src, 0) == 0);
    CHECK(fstatat(dir, "backup", &dst, 0) == 0);
    CHECK(src.st_dev == dst.st_dev && src.st_ino == dst.st_ino);
    CHECK(src.st_nlink == 2 && dst.st_nlink == 2);
    CHECK(src.st_mode == initial.st_mode && dst.st_mode == initial.st_mode);
    CHECK(dst.st_uid == initial.st_uid && dst.st_gid == initial.st_gid);
    // 目录可搜索，普通用户能 stat，读取结果必须仍由客体权限决定。
    // 后端对象取得读权限不能使客体的 0200、0000 也变为可读。
    pid_t child = fork();
    CHECK(child >= 0);
    if (!child) {
        if (setgid(1001) || setuid(1001) || geteuid() != 1001) _exit(2);
        struct stat seen;
        if (fstatat(dir, "backup", &seen, 0) || seen.st_mode != dst.st_mode) _exit(3);
        int file = openat(dir, "backup", O_RDONLY);
        if (mode & S_IROTH) _exit(file < 0 ? 4 : 0);
        _exit(file < 0 && errno == EACCES ? 0 : 5);
    }
    int status;
    CHECK(waitpid(child, &status, 0) == child && WIFEXITED(status) && WEXITSTATUS(status) == 0);
    CHECK(linkat(dir, "original", dir, "backup", 0) == -1 && errno == EEXIST);
    fd = openat(dir, "new", O_CREAT | O_WRONLY | O_EXCL, 0644);
    CHECK(fd >= 0 && write(fd, "new", 3) == 3 && close(fd) == 0);
    CHECK(renameat(dir, "new", dir, "original") == 0);
    CHECK(fstatat(dir, "backup", &dst, 0) == 0);
    CHECK(dst.st_mode == initial.st_mode && dst.st_nlink == 1);
    char buf[4] = {0};
    fd = openat(dir, "backup", O_RDONLY);
    CHECK(fd >= 0 && read(fd, buf, 3) == 3 && close(fd) == 0 && !strcmp(buf, "old"));
    fd = openat(dir, "original", O_RDONLY);
    CHECK(fd >= 0 && read(fd, buf, 3) == 3 && close(fd) == 0 && !strcmp(buf, "new"));
    CHECK(unlinkat(dir, "backup", 0) == 0 && unlinkat(dir, "original", 0) == 0);
    printf("PASS mode=%04o dirfd=%d\n", (unsigned)mode, relative);
    return 0;
}

int main(void) {
    CHECK(!geteuid());
    char path[] = "/tmp/ng-link-XXXXXX";
    CHECK(mkdtemp(path) && !chmod(path, 0755) && !chdir(path));
    int dir = open(".", O_RDONLY | O_DIRECTORY);
    CHECK(dir >= 0);
    mode_t modes[] = {0200, 0000, 0244, 04111};
    for (size_t i = 0; i < sizeof(modes) / sizeof(*modes); i++)
        for (int relative = 0; relative <= 1; relative++)
            CHECK(exercise(dir, modes[i], relative) == 0);
    CHECK(!close(dir) && !chdir("/") && !rmdir(path));
    return 0;
}
