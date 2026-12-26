#include "store.c"
#include <assert.h>
#include <time.h>

int main(int argc, char **argv) {
    assert(argc == 2);
    int root = open("cache/ng-store-probe", O_DIRECTORY | O_RDONLY);
    struct ng_store store;
    assert(root >= 0 && ng_init(&store, root) == 0);
    if (!strcmp(argv[1], "create")) {
        int fd = ng_create(&store, "a", (struct ng_owner){1234, 2345}, 0600, O_RDWR);
        assert(fd >= 0 && write(fd, "old", 3) == 3);
        assert(!ng_link(&store, "a", "b"));
        assert(ng_link(&store, "b", "a") == -1 && errno == EEXIST);
        puts("created");
        return 0;
    }
    assert(!strcmp(argv[1], "verify"));
    int a = ng_open(&store, "a", O_RDWR);
    int b = ng_open(&store, "b", O_RDONLY);
    struct stat first, second;
    assert(!fstat(a, &first) && !fstat(b, &second));
    assert(first.st_ino == second.st_ino && first.st_dev == second.st_dev);
    struct ng_owner owner;
    assert(fgetxattr(b, owner_key, &owner, sizeof(owner)) == sizeof(owner));
    assert(owner.uid == 1234 && owner.gid == 2345);
    char data[4] = {0};
    assert(read(b, data, 3) == 3 && !strcmp(data, "old"));
    assert(write(a, "new", 3) == 3);
    assert(!ng_unlink(&store, "a"));
    assert(pread(b, data, 3, 0) == 3 && !strcmp(data, "new"));
    assert(ng_open(&store, "a", O_RDONLY) < 0 && errno == ENOENT);
    assert(!ng_unlink(&store, "b"));
    int copy = dup(a);
    assert(copy >= 0 && lseek(copy, 0, SEEK_SET) == 0);
    assert(write(a, "end", 3) == 3 && lseek(copy, 0, SEEK_CUR) == 3);
    assert(pread(b, data, 3, 0) == 3 && !strcmp(data, "end"));
    printf("PASS uid=%u gid=%u ino=%ju shared data, unlink, dup offset\n",
            owner.uid, owner.gid, (uintmax_t)first.st_ino);
    return 0;
}
