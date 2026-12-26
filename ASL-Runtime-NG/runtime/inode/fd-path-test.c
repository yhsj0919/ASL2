#define _GNU_SOURCE
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

static void check(int ok, const char *operation) {
    if (!ok) {
        fprintf(stderr, "FAIL %s\n", operation);
        exit(1);
    }
}

static void check_link(int fd, const char *expected) {
    char link[64], result[4096];
    snprintf(link, sizeof(link), "/proc/self/fd/%d", fd);
    ssize_t length = readlinkat(AT_FDCWD, link, result, sizeof(result) - 1);
    check(length > 0, "readlinkat");
    result[length] = 0;
    check(strcmp(result, expected) == 0, "guest FD pathname");
    length = readlink(link, result, 2);
    check(length == 2 && !memcmp(result, expected, 2), "short readlink buffer");
}

int main(int argc, char **argv) {
    if (argc == 2) {
        char proc[128], link[8];
        snprintf(proc, sizeof(proc), "/proc/%s/root", argv[1]);
        check(readlink(proc, link, sizeof(link)) == 1 && link[0] == '/', "peer guest root");
        strcat(proc, "/etc/os-release");
        int peer = open(proc, O_RDONLY | O_CLOEXEC);
        check(peer >= 0 && read(peer, link, sizeof(link)) > 0, "peer root data access");
        close(peer);
    }
    char root[] = "/tmp/ng-fd-path-XXXXXX";
    check(mkdtemp(root) != NULL, "mkdtemp");
    int dir = open(root, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    check(dir >= 0, "open directory");
    check_link(dir, root);
    int file = openat(dir, "original", O_RDWR | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
    check(file >= 0, "openat file");
    char expected[160];
    snprintf(expected, sizeof(expected), "%s/original", root);
    check_link(file, expected);
    check(write(file, "abc", 3) == 3, "descriptor write");
    check(!renameat(dir, "original", dir, "renamed"), "renameat file");
    snprintf(expected, sizeof(expected), "%s/renamed", root);
    check_link(file, expected);
    char moved[128];
    snprintf(moved, sizeof(moved), "%s-moved", root);
    check(!rename(root, moved), "rename directory");
    check_link(dir, moved);
    snprintf(expected, sizeof(expected), "%s/renamed", moved);
    check_link(file, expected);
    int reopened = openat(dir, "renamed", O_RDONLY | O_CLOEXEC);
    char payload[3];
    check(reopened >= 0 && read(reopened, payload, sizeof(payload)) == 3
            && !memcmp(payload, "abc", 3), "directory FD read after rename");
    check(pwrite(file, "d", 1, 3) == 1 && pread(reopened, payload, 1, 3) == 1
            && payload[0] == 'd', "open descriptors read and write after rename");
    close(reopened);
    close(file);
    check(!chown(expected, 1234, 2345), "managed inode promotion");
    file = openat(dir, "renamed", O_RDWR | O_CLOEXEC);
    struct stat info;
    check(file >= 0 && !fstat(file, &info) && info.st_uid == 1234 && info.st_gid == 2345,
            "managed descriptor identity");
    check_link(file, expected);
    check(pread(file, payload, 1, 3) == 1 && payload[0] == 'd', "managed descriptor read");
    check(!syscall(SYS_fremovexattr, file, "user.ng.path.v1"), "remove name hint for legacy case");
    check_link(file, expected);
    check(!renameat(dir, "renamed", dir, "managed"), "rename managed file");
    snprintf(expected, sizeof(expected), "%s/managed", moved);
    check_link(file, expected);
    char parent[160];
    snprintf(parent, sizeof(parent), "%s-parent", moved);
    check(!rename(moved, parent), "rename managed file parent");
    snprintf(expected, sizeof(expected), "%s-parent/managed", moved);
    check_link(file, expected);
    check(pwrite(file, "e", 1, 4) == 1 && pread(file, payload, 1, 4) == 1
            && payload[0] == 'e', "managed FD access after parent rename");
    close(file);
    check(!unlinkat(dir, "managed", 0) && !close(dir) && !rmdir(parent), "cleanup");
    puts("PASS peer root, fd path, managed legacy name, parent rename, descriptor read/write");
}
