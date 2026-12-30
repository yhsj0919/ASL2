#define _GNU_SOURCE
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <grp.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <utime.h>
#include <unistd.h>

int main(void) {
    gid_t groups[] = {2311, 2411}, out[2];
    assert(!setgroups(2, groups));
    assert(getgroups(0, NULL) == 2);
    assert(getgroups(1, out) == -1 && errno == EINVAL);
    assert(getgroups(2, out) == 2 && !memcmp(groups, out, sizeof(out)));
    char directory[] = "/tmp/ng-io-XXXXXX";
    assert(mkdtemp(directory) && !chdir(directory));
    FILE *file = fopen("a", "wx");
    assert(file && fputs("initial", file) >= 0 && !fclose(file));
    assert(!link("a", "b"));
    file = fopen64("b", "r+");
    assert(file);
    int fd = fileno(file);
    assert(!fchown(fd, 1234, 2311) && !fchmod(fd, 0640));
    struct stat st;
    assert(!stat("a", &st) && st.st_uid == 1234 && st.st_gid == 2311 &&
           (st.st_mode & 0777) == 0640 && st.st_nlink == 2);
    struct timespec times[2] = {{1001, 101}, {1002, 202}};
    assert(!utimensat(AT_FDCWD, "a", times, AT_SYMLINK_NOFOLLOW));
    assert(!stat("b", &st) && st.st_mtim.tv_sec == 1002 && st.st_mtim.tv_nsec == 202);
    struct timeval legacy_times[2] = {{1003, 103}, {1004, 204}};
    assert(!lutimes("a", legacy_times));
    assert(!stat("b", &st) && st.st_mtim.tv_sec == 1004 && st.st_mtim.tv_nsec == 204000);
    struct utimbuf seconds = {.actime=1005, .modtime=1006};
    assert(!utime("a", &seconds));
    assert(!stat("b", &st) && st.st_atim.tv_sec == 1005 && st.st_atim.tv_nsec == 0 &&
           st.st_mtim.tv_sec == 1006 && st.st_mtim.tv_nsec == 0);
    assert(!utime("b", NULL));
    assert(!stat("a", &st) && st.st_mtim.tv_sec > 1006);
    assert(freopen("a", "a", file));
    assert(fputs("-end", file) >= 0 && !fclose(file));
    assert(!fopen("a", "wx") && errno == EEXIST);
    int dir = open(".", O_RDONLY | O_DIRECTORY);
    assert(dir >= 0 && !futimesat(dir, "b", legacy_times));
    assert(!stat("a", &st) && st.st_mtim.tv_sec == 1004 && st.st_mtim.tv_nsec == 204000);
    legacy_times[0].tv_usec = 1000000;
    assert(futimesat(dir, "a", legacy_times) == -1 && errno == EINVAL);
    fd = openat(dir, "b", O_RDONLY);
    char data[32] = {0};
    assert(fd >= 0 && read(fd, data, sizeof(data)) == 11 && !strcmp(data, "initial-end"));
    assert(!unlinkat(dir, "a", 0) && !unlinkat(dir, "b", 0));
    assert(!fstat(fd, &st) && st.st_nlink == 0);
    close(fd);
    close(dir);
    assert(!chdir("/") && !rmdir(directory));
    puts("PASS groups, stdio, FD metadata, openat/unlinkat, shared data");
}
