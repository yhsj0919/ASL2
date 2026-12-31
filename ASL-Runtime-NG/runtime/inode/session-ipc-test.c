// cc -std=c11 -O2 -Wall -Wextra -Werror session-ipc-test.c -o session-ipc-test
#include <assert.h>
#include <limits.h>
#ifndef PATH_MAX
#define PATH_MAX 4096
#endif
#define NG_PIPE_SCOPE_TEST
#include "session-ipc.h"

#define REG "/home/dev/.local/share/editor/notify/1/"
#define LOCK "processlock_preview.42.singleton.lock"

int main(void) {
    char *args[] = {"helper", "--server=preview.42.pipe", "--server=other.pipe"};
    struct ng_pipe_scope a = {0}, b = {0}, invalid = {0};
    char out[PATH_MAX], other[PATH_MAX];
    const char *tmp = "/tmp/ngi.01234567-abcd";
    ng_pipe_init(&a, 2, args, tmp, "/home/dev");
    ng_pipe_init(&b, 2, args, "/tmp/ngi.76543210-abcd", "/home/dev");
    assert(ng_pipe_lock(&a, REG LOCK, "/guest", out, sizeof out));
    assert(!strcmp(out, "/guest/tmp/ngi.01234567-abcd/" LOCK));
    assert(ng_pipe_lock(&b, REG LOCK, "/guest", other, sizeof other));
    assert(strcmp(out, other));
    assert(ng_pipe_lock(&a, REG LOCK ".rmlock", "/guest", out, sizeof out));
    assert(!strcmp(out, "/guest/tmp/ngi.01234567-abcd/" LOCK ".rmlock"));
    assert(!ng_pipe_lock(&a, REG LOCK, "/guest", out, 10));
    const char *untouched[] = {
        REG "processlock_notpreview.42.singleton.lock", REG LOCK ".bak",
        REG "processlock_alt.preview.42.singleton.lock", REG "preview.42.singleton.lock",
        REG "processlock_preview.420.singleton.lock", REG "SingletonLock",
        REG "../" LOCK, "/home/other/.local/share/editor/notify/1/" LOCK,
        "/home/dev/.local/share/editor/profile/" LOCK, "/home/dev/Documents/" LOCK
    };
    for (size_t i = 0; i < sizeof untouched / sizeof *untouched; i++)
        assert(!ng_pipe_lock(&a, untouched[i], "/guest", out, sizeof out));
    ng_pipe_init(&invalid, 1, args, tmp, "/home/dev");
    assert(!invalid.service[0]);
    ng_pipe_init(&invalid, 3, args, tmp, "/home/dev");
    assert(!invalid.service[0]);
    ng_pipe_init(&invalid, 2, args, "/tmp", "/home/dev");
    assert(!invalid.service[0]);
    args[1] = "--server=../file.pipe";
    ng_pipe_init(&invalid, 2, args, tmp, "/home/dev");
    assert(!invalid.service[0]);
    puts("session-ipc ok");
}
