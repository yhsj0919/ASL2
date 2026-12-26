#define _GNU_SOURCE
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static void check(int ok, const char *operation) {
    if (!ok) { fprintf(stderr, "FAIL %s\n", operation); exit(1); }
}

static size_t read_all(int fd, char *buffer, size_t cap) {
    check(fd >= 0, "proc open");
    size_t count = 0;
    ssize_t n;
    while (count < cap && (n = read(fd, buffer + count, cap - count)) > 0) count += n;
    check(count < cap && n == 0, "proc read");
    close(fd);
    return count;
}

int main(int argc, char **argv, char **environment) {
    check(argc == 2, "peer PID");
    char path[128], value[4096];
    static char data[2 * 1024 * 1024];
    snprintf(path, sizeof(path), "/proc/%s/cwd", argv[1]);
    ssize_t len = readlink(path, value, sizeof(value) - 1);
    check(len == 5 && !memcmp(value, "/root", 5), "peer cwd");
    snprintf(path, sizeof(path), "/proc/%s/exe", argv[1]);
    len = readlink(path, value, sizeof(value) - 1);
    check(len > 0, "peer exe readlink");
    value[len] = 0;
    check(!strcmp(value, "/usr/bin/bash") || !strcmp(value, "/bin/bash"), "peer exe guest path");
    snprintf(path, sizeof(path), "/proc/%s", argv[1]);
    int dir = open(path, O_RDONLY | O_DIRECTORY);
    check(dir >= 0, "peer proc directory");
    size_t size = read_all(openat(dir, "environ", O_RDONLY), data, sizeof(data));
    check(size && data[size - 1] == 0, "environ NUL records");
    check(!memmem(data, size, "DDNATV_", 7) && !memmem(data, size, "/data/user/", 11)
            && memmem(data, size, "HOME=/root", 10), "peer environment projection");
    snprintf(path, sizeof(path), "/proc/%s/maps", argv[1]);
    FILE *maps = fopen(path, "r");
    check(maps != NULL, "peer maps fopen");
    size = fread(data, 1, sizeof(data), maps);
    check(size > 0 && !ferror(maps) && size < sizeof(data), "peer maps read");
    fclose(maps);
    check(!memmem(data, size, "/data/user/", 11) && !memmem(data, size, "/data/app/", 10)
            && memmem(data, size, "/usr/bin/bash", 13), "peer maps projection");
    size = read_all(open("/proc/self/environ", O_RDONLY), data, sizeof(data));
    check(!memmem(data, size, "DDNATV_ROOT=", 12), "self proc startup variables");
    check(getenv("HOME") && !strcmp(getenv("HOME"), "/root"), "ordinary environment");
    check(!getenv("DDNATV_ROOT") && !getenv("DDNATV_EXEC") && !getenv("DDNATV_REAL_EXE")
            && !getenv("DDNATV_BINDS") && !getenv("DDNATV_LIBRARY_PATH"), "live startup variables");
    for (char **entry = environment; *entry; ++entry) {
        check(!strstr(*entry, "/data/user/") && !strstr(*entry, "/data/app/"), "live host path");
    }
    close(dir);
    puts("PASS peer cwd/exe/maps/environ, self proc environ, live env and getenv");
    return 0;
}
