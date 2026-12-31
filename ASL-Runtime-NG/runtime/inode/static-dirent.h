#pragma once

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

#ifdef __ANDROID__
#define NG_DIRENT_RAW syscall
#else
#define NG_DIRENT_RAW call_orig_syscall
#endif
#define NG_DIRENT_CALL(n,a,b,c,d) NG_DIRENT_RAW(SYS_##n, (unsigned long)(a), \
    (unsigned long)(b), (unsigned long)(c), (unsigned long)(d), 0UL, 0UL)
#define NG_DIRENT_DIR(fd,name) NG_DIRENT_CALL(openat, fd, name, O_PATH|O_DIRECTORY|O_NOFOLLOW|O_CLOEXEC, 0)
#define NG_DIRENT_CLOSE(fd) NG_DIRENT_CALL(close, fd, 0, 0, 0)

// O_NOFOLLOW 只保护末级，逐段固定根和索引目录。只读查询不能触发
// ng_init 的建目录逻辑，也不能在静态代理内重入客体路径转换。
static int ng_dirent_index(const char *root) {
    if (!root || *root != '/') return -1;
    int fd = NG_DIRENT_DIR(AT_FDCWD, "/");
    const char *paths[] = {root, "var/lib/ng-inode"};
    for (unsigned i = 0; i < 2; ++i) {
        const char *p = paths[i];
        while (fd >= 0 && *p) {
            if (*p == '/') { ++p; continue; }
            size_t len = strcspn(p, "/");
            char name[NAME_MAX + 1];
            int next = -1;
            if (len <= NAME_MAX && !(len == 2 && !memcmp(p, "..", 2))) {
                memcpy(name, p, len);
                name[len] = 0;
                next = NG_DIRENT_DIR(fd, name);
            }
            NG_DIRENT_CLOSE(fd);
            fd = next;
            p += len;
        }
    }
    return fd;
}

// 一批目录项共享一次索引目录定位。不能跨系统调用缓存，空间恢复或
// 索引替换后旧目录已失效。普通 ABI 的启动变量在进入 main 前已收回。
struct ng_dirent_store { int names, objects; };
static void ng_dirent_release(struct ng_dirent_store *store) {
    if (store->objects >= 0) NG_DIRENT_CLOSE(store->objects);
    if (store->names >= 0) NG_DIRENT_CLOSE(store->names);
}

// 静态程序直接使用 getdents64 的 d_ino。只对本次枚举到的同一条
// .ng-ref- 引用返回真实对象号，普通符号链接和并发替换均保留原条目。
static int ng_dirent_identity(struct ng_dirent_store *store, const char *root, int dir,
                              const char *name, uint64_t link_ino, uint64_t *object_ino) {
    if (dir < 0 || !name || !*name || strchr(name, '/') || !link_ino || !object_ino) return 0;
    int saved = errno, ok = 0;
    int pin = NG_DIRENT_CALL(openat, dir, name, O_PATH|O_NOFOLLOW|O_CLOEXEC, 0);
    struct stat st, obj;
    char ref[25] = {0}, id[17] = {0}, check[17];
    if (pin < 0 || NG_DIRENT_CALL(fstat, pin, &st, 0, 0) ||
        !S_ISLNK(st.st_mode) || st.st_ino != link_ino ||
        NG_DIRENT_CALL(readlinkat, pin, "", ref, sizeof(ref)) != 24 ||
        memcmp(ref, ".ng-ref-", 8) || strspn(ref + 8, "0123456789abcdef") != 16) goto done;
    if (store->names < 0) {
        int index = ng_dirent_index(root);
        if (index < 0) goto done;
        store->names = NG_DIRENT_DIR(index, "names");
        if (store->names >= 0) store->objects = NG_DIRENT_DIR(index, "objects");
        NG_DIRENT_CLOSE(index);
    }
    if (store->names < 0 || store->objects < 0 ||
        NG_DIRENT_CALL(readlinkat, store->names, ref + 8, id, sizeof(id)) != 16 ||
        strspn(id, "0123456789abcdef") != 16) goto done;
    // 不打开数据文件，避免关闭同一 inode 的 FD 时释放进程持有的记录锁。
    if (NG_DIRENT_CALL(newfstatat, store->objects, id, &obj, AT_SYMLINK_NOFOLLOW) ||
        !S_ISREG(obj.st_mode) || !obj.st_ino ||
        NG_DIRENT_CALL(readlinkat, store->names, ref + 8, check, sizeof(check)) != 16 ||
        memcmp(id, check, 16) || NG_DIRENT_CALL(newfstatat, dir, name, &st, AT_SYMLINK_NOFOLLOW) ||
        !S_ISLNK(st.st_mode) || st.st_ino != link_ino) goto done;
    *object_ino = obj.st_ino;
    ok = 1;
done:
    if (pin >= 0) NG_DIRENT_CLOSE(pin);
    errno = saved;
    return ok;
}

#undef NG_DIRENT_CLOSE
#undef NG_DIRENT_DIR
#undef NG_DIRENT_CALL
#undef NG_DIRENT_RAW
