// aarch64-linux-gnu-gcc -static -O2 -Wall -Wextra -Werror qa/static-readdir-test.c -o static-readdir-test
// 只读测试目录，预置托管普通文件 manifest 和真实软链 link。遍历期间目录应保持不变。
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stddef.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

#define CHECK(expr) do { if (!(expr)) { \
    fprintf(stderr, "line %d errno=%d %s\n", __LINE__, errno, #expr); return 1; \
} } while (0)

int main(int argc, char **argv) {
    CHECK(argc == 2);
    int fd = open(argv[1], O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    CHECK(fd >= 0 && !fchdir(fd));
    int alias = dup(fd);
    DIR *independent = opendir(".");
    CHECK(alias >= 0 && independent);
    struct stat file, link;
    CHECK(!lstat("manifest", &file) && S_ISREG(file.st_mode));
    CHECK(!lstat("link", &link) && S_ISLNK(link.st_mode));

    // 静态程序可能直接按 d_type 跳过软链。逐条核对原始系统调用和独立打开的 libc 目录流。
    _Static_assert(offsetof(struct dirent, d_name) == 19, "requires Linux dirent64 layout");
    for (int pass = 0; pass < 2; ++pass) {
        if (pass) {
            CHECK(lseek(alias, 0, SEEK_SET) == 0);
            rewinddir(independent);
        }
        unsigned count = 0, files = 0, links = 0;
        for (;;) {
            int current = count % 2 ? alias : fd;
            struct dirent item;
            // 32 字节刚好容纳 manifest。遇到更长的附加项，按内核对齐粒度扩到恰好一条。
            long n;
            size_t size = 32;
            do {
                n = syscall(SYS_getdents64, current, &item, size);
                if (n >= 0) break;
                CHECK(errno == EINVAL && size + 8 <= sizeof(item));
                size += 8;
            } while (1);
            errno = 0;
            struct dirent *other = readdir(independent);
            if (!n) {
                CHECK(!other && !errno);
                break;
            }
            CHECK(n >= 24 && n == item.d_reclen && (size_t)n <= size);
            CHECK(memchr(item.d_name, 0, n - offsetof(struct dirent, d_name)));
            CHECK(other && !strcmp(item.d_name, other->d_name));
            CHECK(other->d_off == item.d_off && other->d_ino == item.d_ino && other->d_type == item.d_type);
            CHECK(lseek(current == fd ? alias : fd, 0, SEEK_CUR) == item.d_off);
            if (!strcmp(item.d_name, "manifest")) {
                CHECK(item.d_type == DT_REG && item.d_ino == file.st_ino);
                ++files;
            } else if (!strcmp(item.d_name, "link")) {
                CHECK(item.d_type == DT_LNK && item.d_ino == link.st_ino);
                ++links;
            }
            ++count;
        }
        CHECK(files == 1 && links == 1);
        printf("pass=%d entries=%u manifest=%llu link=%llu\n", pass + 1, count,
               (unsigned long long)file.st_ino, (unsigned long long)link.st_ino);
    }
    CHECK(!closedir(independent) && !close(alias) && !close(fd));
    puts("PASS static-readdir");
    return 0;
}
