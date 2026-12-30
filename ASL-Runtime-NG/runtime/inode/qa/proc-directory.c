// 用普通客体用户验证目录相对打开。独立进程跑完即退出，不改父进程属性。
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <unistd.h>

#define CHECK(expr) do { if (!(expr)) { \
    fprintf(stderr, "line %d errno=%d %s\n", __LINE__, errno, #expr); return 1; \
} } while (0)

int main(void) {
    int flags = O_DIRECTORY | O_RDONLY | O_CLOEXEC;
    int proc = open("/proc", flags);
    CHECK(proc >= 0 && getuid() != 0);
    const char *paths[] = { "/proc/self/fd/", "/proc/self/task/", "/proc/self/fd", "/proc/self/task" };
    for (int i = 0; i < 2; ++i) {
        if (i) CHECK(!prctl(PR_SET_DUMPABLE, 0, 0, 0, 0));
        for (unsigned j = 0; j < sizeof(paths)/sizeof(*paths); ++j) {
            int a = open(paths[j], flags);
            int b = openat(proc, paths[j] + sizeof("/proc/") - 1, flags);
            CHECK(a >= 0 && b >= 0);
            struct stat sa, sb;
            CHECK(!fstat(a, &sa) && !fstat(b, &sb));
            CHECK(sa.st_dev == sb.st_dev && sa.st_ino == sb.st_ino && S_ISDIR(sb.st_mode));
            CHECK(fcntl(b, F_GETFD) == FD_CLOEXEC);
            CHECK(!close(b) && !close(a));
        }
    }
    // 相同后缀不能把任意目录 FD 当成 /proc。
    int wrong = open("/usr/bin", flags);
    CHECK(wrong >= 0 && openat(wrong, "self/fd/", flags) < 0);
    CHECK(!close(wrong) && !close(proc));
    puts("PASS proc-directory");
    return 0;
}
