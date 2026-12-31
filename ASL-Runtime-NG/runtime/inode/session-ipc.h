/* 图形会话里的命名管道服务。服务用 TMPDIR 找同一显示上的端点，
 * 却可能把配套的进程注册锁写进跨显示共用的用户数据目录。
 * 仅按服务显式声明的端点匹配注册锁，保留真实的 O_EXCL、flock、
 * 过期锁清理及同一显示内的互斥。不得分开文档、数据库或资料目录锁。 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

struct ng_pipe_scope {
    char service[256];
    char lease[sizeof("/tmp/ngi.01234567-89ab")];
    char data[PATH_MAX];
};

static void ng_pipe_init(struct ng_pipe_scope *scope, int argc, char **argv,
                         const char *tmp, const char *home) {
    const char *name = NULL;
    for (int i = 1; i < argc; ++i) {
        if (strncmp(argv[i], "--server=", 9)) continue;
        if (name) return;
        name = argv[i] + 9;
    }
    if (!name || !tmp || !home || home[0] != '/' ||
        strlen(tmp) != sizeof(scope->lease)-1 || strncmp(tmp, "/tmp/ngi.", 9) ||
        strspn(tmp+9, "0123456789abcdef") != 8 || tmp[17] != '-' ||
        strspn(tmp+18, "0123456789abcdef") != 4) return;
    size_t len = strlen(name);
    if (len <= 5 || len-5 >= sizeof(scope->service) || strcmp(name+len-5, ".pipe") ||
        strspn(name, "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._-") != len ||
        name[0] == '.' || strstr(name, "..")) return;
    int n = snprintf(scope->data, sizeof(scope->data), "%s/.local/share/", home);
    if (n <= 0 || (size_t)n >= sizeof(scope->data)) return;
    memcpy(scope->lease, tmp, sizeof(scope->lease));
    memcpy(scope->service, name, len-5);
    scope->service[len-5] = 0;
}

static int ng_pipe_lock(const struct ng_pipe_scope *scope, const char *path,
                        const char *root, char *buf, size_t size) {
    size_t base = strlen(scope->data);
    if (!scope->service[0] || !base || strncmp(path, scope->data, base) ||
        !strstr(path+base-1, "/notify/") || strstr(path, "/../")) return 0;
    const char *file = strrchr(path, '/')+1;
    // 命名管道的服务名可以含点。不能按末尾几段匹配其他服务的锁。
    static const char prefix[] = "processlock_";
    if (strncmp(file, prefix, sizeof(prefix)-1)) return 0;
    const char *name = file + sizeof(prefix)-1;
    size_t len = strlen(scope->service);
    if (strncmp(name, scope->service, len)) return 0;
    const char *tail = name + len;
    if (strcmp(tail, ".singleton.lock") && strcmp(tail, ".singleton.lock.rmlock")) return 0;
    int n = snprintf(buf, size, "%s%s/%s", root, scope->lease, file);
    return n > 0 && (size_t)n < size;
}

#ifndef NG_PIPE_SCOPE_TEST
static struct ng_pipe_scope ng_pipe_session;
/* glibc 向构造函数传递本次 exec 的 argv。只解析一次，避免扫描 /proc
 * 或在每次打开文件时读取可变的环境变量。 */
__attribute__((constructor)) static void ng_init_pipe_session(int argc, char **argv, char **env) {
    (void)env;
    ng_pipe_init(&ng_pipe_session, argc, argv, getenv("TMPDIR"), getenv("HOME"));
}
#endif
