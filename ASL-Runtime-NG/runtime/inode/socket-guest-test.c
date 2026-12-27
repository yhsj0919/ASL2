// Compile dynamically for aarch64. Also runs in minimal images without Python.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>

#define CHECK(expr) do { if (!(expr)) { perror(#expr); return __LINE__; } } while (0)

static int exercise(const char *exe, int padding) {
    struct sockaddr_un addr = {.sun_family = AF_UNIX};
    char *path = addr.sun_path;
    int len = snprintf(path, sizeof(addr.sun_path), "/tmp/ng%ld-%0*d", (long)getpid(), padding, 1);
    CHECK(len > 0 && len < (int)sizeof(addr.sun_path));
    struct stat st;
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    CHECK(fd >= 0 && !bind(fd, (struct sockaddr *)&addr, sizeof(addr)));
    CHECK(!lstat(path, &st) && S_ISSOCK(st.st_mode));
    CHECK(st.st_uid == geteuid() && st.st_gid == getegid());
    CHECK(!listen(fd, 1));
    int client = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    CHECK(client >= 0 && !connect(client, (struct sockaddr *)&addr, sizeof(addr)));
    int server = accept(fd, NULL, NULL);
    char c;
    CHECK(server >= 0 && write(client, "a", 1) == 1 && read(server, &c, 1) == 1 && c == 'a');
    close(server);
    close(client);
    pid_t peer = fork();
    CHECK(peer >= 0);
    if (!peer) {
        setenv("NG_UID", "65533", 1);
        setenv("NG_GID", "65533", 1);
        setenv("NG_GROUPS", "", 1);
        execl(exe, exe, "--peer", path, (char *)NULL);
        _exit(127);
    }
    int status;
    CHECK(waitpid(peer, &status, 0) == peer && WIFEXITED(status) && !WEXITSTATUS(status));
    int dir = open("/tmp", O_RDONLY | O_DIRECTORY);
    CHECK(dir >= 0 && !unlinkat(dir, path + 5, 0));
    close(dir);
    close(fd);
    CHECK(lstat(path, &st) < 0 && errno == ENOENT);
    fd = socket(AF_UNIX, SOCK_STREAM, 0);
    CHECK(fd >= 0 && !bind(fd, (struct sockaddr *)&addr, sizeof(addr)));
    CHECK(!unlink(path));
    close(fd);
    return 0;
}

int main(int argc, char **argv) {
    alarm(15);
    struct stat st;
    if (argc == 3 && !strcmp(argv[1], "--peer")) {
        CHECK(geteuid() == 65533 && !lstat(argv[2], &st) && S_ISSOCK(st.st_mode));
        CHECK(st.st_uid != geteuid() && st.st_uid != 0);
        CHECK(unlink(argv[2]) == -1 && (errno == EPERM || errno == EACCES));
        return 0;
    }
    CHECK(argc == 1 && argv[0][0] == '/' && geteuid() != 0 && geteuid() != 65533);
    CHECK(!stat("/tmp", &st) && (st.st_mode & S_ISVTX));
    CHECK(!exercise(argv[0], 2) && !exercise(argv[0], 80));
    puts("PASS short/long, peer denied, stream data, dirfd unlink, rebind");
    char tmp[] = "/tmp/ng-link-XXXXXX";
    CHECK(mkdtemp(tmp));
    int dir = open(tmp, O_RDONLY | O_DIRECTORY);
    CHECK(dir >= 0);
    int original = openat(dir, "file", O_CREAT | O_EXCL | O_RDWR, 0600);
    CHECK(original >= 0 && write(original, "x", 1) == 1);
    CHECK(!linkat(dir, "file", dir, "alias", AT_SYMLINK_FOLLOW));
    CHECK(!fstat(original, &st) && st.st_nlink == 2);
    CHECK(!unlinkat(dir, "file", 0));
    int alias = openat(dir, "alias", O_RDONLY);
    char data;
    CHECK(alias >= 0 && read(alias, &data, 1) == 1 && data == 'x');
    CHECK(!fstat(alias, &st) && st.st_nlink == 1);
    CHECK(!unlinkat(dir, "alias", 0));
    close(original);
    close(alias);
    close(dir);
    CHECK(!rmdir(tmp));
    puts("PASS relative linkat follow, alias, unlink");
    return 0;
}
