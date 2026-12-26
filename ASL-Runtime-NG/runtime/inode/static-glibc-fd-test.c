#define _GNU_SOURCE
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

int main(int argc, char **argv) {
    if (getenv("DDNATV_ROOT") || getenv("LD_PRELOAD") || getenv("DDNATV_BINDS")) return 4;
    static const char path[] = "/tmp/ng-static-glibc-fd-data";
    int fd = open(path, O_CREAT | O_EXCL | O_RDWR | O_CLOEXEC, 0600);
    if (fd < 0) { perror("static glibc open"); return 2; }
    char link[64], result[256];
    int ok = write(fd, "ng", 2) == 2 && pread(fd, result, 2, 0) == 2 && !memcmp(result, "ng", 2);
    snprintf(link, sizeof(link), "/proc/self/fd/%d", fd);
    ssize_t n = readlink(link, result, sizeof(result));
    ok = ok && n == sizeof(path) - 1 && !memcmp(result, path, sizeof(path) - 1);
    close(fd);
    if (unlink(path) || !ok) return 3;
    static char view[65536];
    fd = open("/proc/self/environ", O_RDONLY);
    if (fd < 0) return 5;
    n = read(fd, view, sizeof(view));
    close(fd);
    if (n <= 0 || memmem(view, n, "DDNATV_ROOT=", 12) || !memmem(view, n, "HOME=/root", 10)) return 6;
    fd = open("/proc/self/maps", O_RDONLY);
    if (fd < 0) return 7;
    n = read(fd, view, sizeof(view));
    close(fd);
    if (n <= 0 || memmem(view, n, "/data/user/", 11) || memmem(view, n, "/data/app/", 10)) return 8;
    if (argc == 2) {
        char peer[128];
        snprintf(peer, sizeof(peer), "/proc/%s/environ", argv[1]);
        fd = open(peer, O_RDONLY);
        if (fd < 0) return 9;
        n = read(fd, view, sizeof(view));
        close(fd);
        if (n <= 0 || memmem(view, n, "DDNATV_ROOT=", 12)) return 10;
    }
    puts("PASS static glibc main, descriptor write/read, guest FD path, live env and proc views");
    return 0;
}
