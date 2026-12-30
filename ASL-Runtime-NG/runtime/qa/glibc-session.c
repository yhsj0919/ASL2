/* 在安卓应用终端以普通用户运行。run-as 不一定继承应用的系统调用限制，
 * 只从它运行本程序不能覆盖启动器和 fork 后的实际信号处理。 */
#define _GNU_SOURCE
#include <assert.h>
#include <gnu/libc-version.h>
#include <iconv.h>
#include <pthread.h>
#include <spawn.h>
#include <stdio.h>
#include <string.h>
#include <sys/wait.h>
#include <unistd.h>

static void *convert(void *arg) {
    char input[] = "NG", output[8] = {0};
    char *in = input, *out = output;
    size_t count = 2, space = sizeof(output);
    iconv_t codec = iconv_open("UTF-16LE", "UTF-8");
    assert(codec != (iconv_t)-1);
    assert(iconv(codec, &in, &count, &out, &space) == 0);
    assert(count == 0 && space == 4 && !memcmp(output, "N\0G\0", 4));
    assert(!iconv_close(codec));
    return arg;
}

static void join_child(pid_t pid) {
    int status;
    assert(pid > 0 && waitpid(pid, &status, 0) == pid);
    assert(WIFEXITED(status) && WEXITSTATUS(status) == 0);
}

int main(void) {
    assert(getuid() != 0 && getuid() == geteuid());
    for (int i = 0; i < 12; ++i) {
        pthread_t thread;
        assert(!pthread_create(&thread, NULL, convert, NULL));
        assert(!pthread_join(thread, NULL));
        pid_t child = fork();
        if (child == 0) {
            execl("/bin/true", "true", (char *)NULL);
            _exit(127);
        }
        join_child(child);
        char *args[] = {"true", NULL};
        assert(!posix_spawn(&child, "/bin/true", NULL, NULL, args, environ));
        join_child(child);
    }
    printf("glibc %s: pthread, iconv, fork/exec, posix_spawn x12 OK\n",
           gnu_get_libc_version());
    return 0;
}
