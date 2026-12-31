// Linux 或 Android NDK ARM64，在可写临时目录执行。
// cc -O2 -Wall -Wextra -Werror qa/static-dirent.c -o static-dirent
#define _GNU_SOURCE
#include <assert.h>
#include <stdio.h>
#include <unistd.h>

#ifndef __ANDROID__
static long call_orig_syscall(long n, unsigned long a, unsigned long b, unsigned long c,
                              unsigned long d, unsigned long e, unsigned long f) {
    return syscall(n, a, b, c, d, e, f);
}
#endif
#include "../static-dirent.h"

static int lookup(int dir, const char *name, uint64_t ino, uint64_t *out) {
    struct ng_dirent_store store = {-1, -1};
    int found = ng_dirent_identity(&store, getenv("DDNATV_ROOT"), dir, name, ino, out);
    ng_dirent_release(&store);
    return found;
}

#define INDEX "var/lib/ng-inode"
#define TOKEN "abcdef0123456789"
#define ID "1234567890abcdef"
#define MAPPING INDEX "/names/" TOKEN
#define OBJECT INDEX "/objects/" ID

static void miss(int dir, const char *name, uint64_t ino) {
    uint64_t result = 123;
    errno = ENOTTY;
    assert(!lookup(dir, name, ino, &result));
    assert(result == 123 && errno == ENOTTY);
}

int main(void) {
    char tmp[] = "./ng-dirent-XXXXXX", root[PATH_MAX];
    assert(mkdtemp(tmp) && !chdir(tmp) && getcwd(root, sizeof(root)));
    assert(!setenv("DDNATV_ROOT", root, 1));
    int dir = open(".", O_RDONLY|O_DIRECTORY|O_CLOEXEC);
    struct stat ref, obj;
    assert(dir >= 0 && !symlink(".ng-ref-" TOKEN, "ref") && !lstat("ref", &ref));
    miss(dir, "ref", ref.st_ino);
    assert(!mkdir("var", 0700) && !mkdir("var/lib", 0700) && !mkdir(INDEX, 0700));
    assert(!mkdir(INDEX "/names", 0700) && !mkdir(INDEX "/objects", 0700));
    assert(!symlink(ID, MAPPING));
    miss(dir, "ref", ref.st_ino);
    assert(!close(open(OBJECT, O_CREAT|O_EXCL|O_WRONLY, 0600)) && !stat(OBJECT, &obj));
    uint64_t ino;
    errno = ENOTTY;
    assert(lookup(dir, "ref", ref.st_ino, &ino) && ino == obj.st_ino && errno == ENOTTY);
    miss(dir, "ref", ref.st_ino + 1);
    miss(dir, "./ref", ref.st_ino);
    assert(!symlink(".ng-ref-" TOKEN "0", "long") && !lstat("long", &obj));
    miss(dir, "long", obj.st_ino);
    assert(!unlink("long") && !rename("var/lib", "var/original") && !symlink("original", "var/lib"));
    miss(dir, "ref", ref.st_ino);
    assert(!unlink("var/lib") && !rename("var/original", "var/lib"));
    assert(!unlink(MAPPING) && !symlink(ID "1", MAPPING));
    miss(dir, "ref", ref.st_ino);
    assert(!unlink(MAPPING) && !symlink(ID, MAPPING));
    assert(!rename(OBJECT, "data") && !symlink("../../../../data", OBJECT));
    miss(dir, "ref", ref.st_ino);
    assert(!unlink(OBJECT) && !unlink("data") && !unlink(MAPPING) && !unlink("ref"));
    assert(!rmdir(INDEX "/objects") && !rmdir(INDEX "/names") && !rmdir(INDEX));
    assert(!rmdir("var/lib") && !rmdir("var") && !close(dir) && !chdir("..") && !rmdir(tmp));
    puts("PASS static dirent identity, stale link, malformed index and no symlink traversal");
    return 0;
}
