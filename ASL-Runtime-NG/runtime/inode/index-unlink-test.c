// Standalone Linux/Android test. Run in a writable scratch directory.
// cc -O2 -Wall -Wextra -Werror index-unlink-test.c -o index-unlink-test
#define _GNU_SOURCE
#include <assert.h>
#include <sys/wait.h>
#include <unistd.h>

static unsigned resolutions;
static ssize_t measured_readlink(int dir, const char *name, char *buf, size_t n) {
    ++resolutions;
    return readlinkat(dir, name, buf, n);
}

#define NG_SCOPED_ABI 1
#define readlinkat measured_readlink
#include "store.c"
#undef readlinkat

static int create(struct ng_store *s, const char *name) {
    int fd = ng_create(s, name, (struct ng_owner){1001, 1001}, 0600, O_RDWR);
    assert(fd >= 0);
    return fd;
}

static void wait_ok(pid_t child) {
    int status;
    assert(child > 0 && waitpid(child, &status, 0) == child);
    assert(WIFEXITED(status) && !WEXITSTATUS(status));
}

static void serial(char key[17], unsigned i) {
    snprintf(key, 17, "%016x", i);
}

int main(void) {
    char tmp[] = "./ng-unlink-XXXXXX";
    assert(mkdtemp(tmp));
    int dir = open(tmp, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    struct ng_store s;
    assert(dir >= 0 && !ng_init(&s, dir));
    const char *base = "abcabcabcabcabc1", *alias = "abcabcabcabcabc2";
    int data = create(&s, base);
    assert(write(data, "X", 1) == 1);
    struct flock lock = {.l_type = F_WRLCK, .l_whence = SEEK_SET, .l_len = 1};
    assert(fcntl(data, F_SETLK, &lock) == 0);

    char key[17];
    for (unsigned i = 0; i < 1328; i++) {
        serial(key, i);
        close(create(&s, key));
    }
    resolutions = 0;
    for (unsigned i = 0; i < 72; i++) {
        serial(key, i);
        assert(!ng_unlink(&s, key));
    }
    printf("72 unlinks in 1329 names, readlinkat=%u\n", resolutions);
    assert(resolutions < 2000);

    // Exercise the size of a populated Plasma space. Populate only the
    // private index with unrelated names, then measure two live unlinks.
    char target[17];
    for (unsigned i = 1328; i < 22619; i++) {
        serial(key, i);
        serial(target, i + 1);
        assert(!symlinkat(target, s.names, key));
    }
    close(create(&s, "large-scan"));
    close(create(&s, "large-hot"));
    assert(!ng_unlink(&s, "large-scan"));
    resolutions = 0;
    assert(!ng_unlink(&s, "large-hot"));
    printf("hot unlink in 22K names, readlinkat=%u\n", resolutions);
    assert(resolutions < 100);
    resolutions = 0;
    assert(ng_count(s.names, "ffffffffffffffff") == 0);
    assert(resolutions < 100);
    // A single supervised writer can retain unrelated entries across
    // links. Simulate inode recycling for both source and destination.
    // Keep these hash buckets outside the dense sequential keys above.
    const char *first = "aaaaaaaaaaaa6311", *second = "aaaaaaaaaaaa6312";
    close(create(&s, first));
    close(create(&s, second));
    assert(!ng_unlink(&s, second));
    uint64_t token;
    struct ng_link_entry *src = ng_link_slot(&ng_links, first, &token);
    struct ng_link_entry *dst = ng_link_slot(&ng_links, second, &token);
    assert(src && src->ino && dst);
    memset(src->id, '0', 16);
    dst->token = token;
    dst->ino = 1;
    memset(dst->id, '0', 16);
    resolutions = 0;
    assert(!ng_link(&s, first, second));
    assert(!memcmp(src->id, dst->id, 16));
    char live[17];
    assert(!ng_resolve(s.names, first, live));
    assert(ng_count(s.names, live) == 2);
    assert(!ng_unlink(&s, second));
    assert(ng_count(s.names, live) == 1);
    assert(!ng_unlink(&s, first));
    printf("link, count and unlink in 22K names, readlinkat=%u\n", resolutions);
    assert(resolutions < 100);
    for (unsigned i = 1328; i < 22619; i++) {
        serial(key, i);
        assert(!unlinkat(s.names, key, 0));
    }

    // Simulate interruption after invalidating the generation. A cold
    // caller must walk the live names again before dropping the object.
    assert(!fremovexattr(s.names, alias_key));
    serial(key, 72);
    resolutions = 0;
    assert(!ng_unlink(&s, key) && resolutions >= 1257);
    pid_t child = fork();
    if (!child) _exit(ng_link(&s, base, alias) != 0);
    wait_ok(child);
    int bogus = 1;
    assert(!fsetxattr(data, count_key, &bogus, sizeof(bogus), 0));
    assert(!ng_unlink(&s, base));
    child = fork();
    if (!child) {
        char ch = 0;
        int fd = ng_open(&s, alias, O_RDWR);
        if (fd < 0 || read(fd, &ch, 1) != 1 || ch != 'X') _exit(1);
        if (fcntl(fd, F_SETLK, &lock) == 0 || (errno != EACCES && errno != EAGAIN)) _exit(2);
        _exit(0);
    }
    wait_ok(child);

    // Legacy arbitrary names must never be mistaken for cached tokens.
    assert(!ng_link(&s, alias, "legacy"));
    assert(!ng_unlink(&s, alias));
    char id[17];
    assert(!ng_resolve(s.names, "legacy", id) && ng_count(s.names, id) == 1);
    assert(!ng_unlink(&s, "legacy"));
    assert(ng_count(s.names, id) == 0);
    char ch;
    assert(pread(data, &ch, 1, 0) == 1 && ch == 'X');
    close(data);

    for (unsigned i = 73; i < 1328; ++i) {
        serial(key, i);
        assert(!ng_unlink(&s, key));
    }
    close(s.names);
    close(s.objects);
    assert(!unlinkat(dir, "names", AT_REMOVEDIR));
    assert(!unlinkat(dir, "objects", AT_REMOVEDIR));
    close(dir);
    assert(!rmdir(tmp));
    puts("PASS invalidation, cross-process links, stale count, record lock, legacy, last unlink");
    return 0;
}
