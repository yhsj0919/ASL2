/* SPDX-License-Identifier: MIT
 * Linux, from repository root:
 * cc -std=gnu11 -Wall -Wextra -Werror -pthread -I ASL-Drivers/g2 \
 *    ASL-Runtime-NG/runtime/qa/gbm-channel.c -ldl -o /tmp/gbm-channel && /tmp/gbm-channel
 * Fake only Mesa and the connection target. Exercise the deployed channel,
 * messages, FD ownership and lease teardown with real SOCK_SEQPACKET pairs.
 */
#define _GNU_SOURCE
#include <assert.h>
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <unistd.h>

#ifdef __BIONIC__
// Native NDK QA only. The deployed guest interposer resolves glibc/musl TLS.
int *__errno_location(void) { return &errno; }
#endif
static int fd_count(void) {
    DIR *dir = opendir("/proc/self/fd");
    assert(dir);
    int count = 0;
    while (readdir(dir)) ++count;
    closedir(dir);
    return count;
}
static int server = -1;
static int qa_connect(int fd, const struct sockaddr *addr, socklen_t len) {
    int pair[2];
    assert(server == -1 && addr->sa_family == AF_UNIX && len > 2);
    assert(!socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, pair));
    assert(dup3(pair[0], fd, O_CLOEXEC) == fd);
    close(pair[0]);
    server = pair[1];
    return 0;
}
static void *qa_symbol(void *, const char *);
#define connect qa_connect
#define dlsym qa_symbol
#include "../android/render_gbm.c"
#undef connect
#undef dlsym

struct gbm_device { int fd; };
struct gbm_bo { int fd, imported; };
enum { MAGIC = 0x42444444, FMT = 0x34325241, BYTES = 64 * 64 * 4 };
static int replace_import;
static int buffer(void) {
    int fd = memfd_create("qa-gbm", MFD_CLOEXEC);
    assert(fd >= 0 && !ftruncate(fd, BYTES));
    return fd;
}
static Device *device(int fd) { Device *d = malloc(sizeof(*d)); assert(d); d->fd = fd; return d; }
static void destroy_device(Device *d) { free(d); }
static int dev_fd(Device *d) { return d->fd; }
static int bo_fd(Bo *b) { return dup(b->fd); }
static int planes(Bo *b) { (void)b; return 1; }
static uint32_t offset(Bo *b, int i) { (void)b; (void)i; return 0; }
static uint32_t stride(Bo *b) { (void)b; return 256; }
static uint32_t format(Bo *b) { (void)b; return FMT; }
static uint32_t side(Bo *b) { (void)b; return 64; }
static uint64_t modifier(Bo *b) { (void)b; return 0; }
static void destroy(Bo *b) { close(b->fd); free(b); }
static Bo *import(Device *d, uint32_t mode, void *data, uint32_t flags) {
    struct import_data *i = data;
    assert(d && mode == IMPORT_FD_MODIFIER && flags == RENDERING && i->num_fds == 1);
    assert(fcntl(i->fds[0], F_GETFD) == FD_CLOEXEC);
    Bo *b = malloc(sizeof(*b));
    assert(b);
    *b = (Bo){replace_import ? buffer() : dup(i->fds[0]), 1};
    return b;
}
static void *qa_symbol(void *scope, const char *name) {
    assert(scope == RTLD_NEXT);
#define MAP(symbol, f) if (!strcmp(name, "gbm_" #symbol)) return f
    MAP(create_device, device); MAP(device_destroy, destroy_device); MAP(device_get_fd, dev_fd);
    MAP(bo_get_fd, bo_fd); MAP(bo_get_plane_count, planes); MAP(bo_get_offset, offset);
    MAP(bo_get_stride, stride); MAP(bo_get_format, format); MAP(bo_get_width, side);
    MAP(bo_get_height, side); MAP(bo_get_modifier, modifier); MAP(bo_import, import);
    MAP(bo_destroy, destroy);
#undef MAP
    abort();
}

static Bo *allocate(Device *d, int imported) {
    Bo *original = calloc(1, sizeof(*original));
    assert(original);
    original->fd = buffer();
    Bo *b = try_display(d, original, 64, 64, FMT, RENDERING);
    assert(b && b->imported == imported);
    return b;
}
static void *compete(void *d) { gbm_bo_destroy(allocate(d, 0)); return NULL; }
static void expect(unsigned op, uint64_t id) {
    struct ng_gralloc_request q;
    assert(recv(server, &q, sizeof(q), MSG_DONTWAIT) == sizeof(q));
    assert(q.magic == MAGIC && q.operation == op && q.id == id);
}
static void idle(int fd) {
    char c;
    assert(recv(fd, &c, 1, MSG_DONTWAIT) == -1 && errno == EAGAIN);
}
static void reply(unsigned magic, unsigned status, uint64_t id) {
    struct ng_gralloc_reply r = {magic, status, id, id ? BYTES : 0};
    struct iovec io = {&r, sizeof(r)};
    union { struct cmsghdr c; char data[CMSG_SPACE(sizeof(int))]; } control = {0};
    struct msghdr m = {.msg_iov=&io, .msg_iovlen=1};
    int fd = -1;
    if (id) {
        fd = buffer();
        m.msg_control = control.data; m.msg_controllen = sizeof(control);
        control.c.cmsg_level = SOL_SOCKET; control.c.cmsg_type = SCM_RIGHTS;
        control.c.cmsg_len = CMSG_LEN(sizeof(int));
        memcpy(CMSG_DATA(&control.c), &fd, sizeof(fd));
    }
    assert(sendmsg(server, &m, MSG_NOSIGNAL) == sizeof(r));
    if (fd >= 0) close(fd);
}

int main(void) {
    alarm(8);
    int gpu = open("/dev/null", O_RDWR);
    assert(gpu >= 0 && !fstat(gpu, &render_identity));
    strcpy(render_node, "/dev/kgsl-3d0");
    setenv("NG_WAYLAND_RENDER_DEVICE", render_node, 1);
    setenv("NG_WAYLAND_GRALLOC_DIR", "/run/ng-display", 1);
    setenv("NG_GBM_DEVICE_CHANNEL", "1", 1);
    Device *d = gbm_create_device(gpu);
    assert(channels && channels->refs == 1);
    struct channel *busy = channel_acquire(d);
    assert(busy);
    pthread_t thread;
    assert(!pthread_create(&thread, NULL, compete, d));
    assert(!pthread_join(thread, NULL));
    idle(server);
    busy->busy = 0;
    channel_unref(busy);

    // A well-formed refusal consumes its reply. A bad import returns its ID.
    reply(MAGIC, 1, 0); gbm_bo_destroy(allocate(d, 0)); expect(1, NG_GRALLOC_ALLOW_STRIDE);
    replace_import = 1;
    reply(MAGIC, 0, 31); gbm_bo_destroy(allocate(d, 0)); expect(1, NG_GRALLOC_ALLOW_STRIDE);
    expect(2, 31);
    replace_import = 0;
    reply(MAGIC, 0, 32); Bo *a = allocate(d, 1); expect(1, NG_GRALLOC_ALLOW_STRIDE);
    reply(MAGIC, 0, 33); Bo *b = allocate(d, 1); expect(1, NG_GRALLOC_ALLOW_STRIDE);
    assert(channels->refs == 3);
    gbm_bo_destroy(b); expect(2, 33); idle(server);
    int held = fd_count();
    reply(MAGIC ^ 1, 0, 34); gbm_bo_destroy(allocate(d, 0)); expect(1, NG_GRALLOC_ALLOW_STRIDE);
    assert(fd_count() == held);
    gbm_bo_destroy(allocate(d, 0)); idle(server); // malformed response retires channel
    gbm_device_destroy(d); idle(server); // outstanding BO still owns its connection
    gbm_bo_destroy(a); expect(2, 32);
    char byte;
    assert(!channels && !leases && recv(server, &byte, 1, MSG_DONTWAIT) == 0);
    close(server); server = -1;

    // Reusing a numeric fd must not redirect FREE or close another socket.
    d = gbm_create_device(gpu);
    reply(MAGIC, 0, 35); a = allocate(d, 1); expect(1, NG_GRALLOC_ALLOW_STRIDE);
    int other[2], slot = channels->fd;
    assert(!socketpair(AF_UNIX, SOCK_SEQPACKET, 0, other));
    assert(dup2(other[0], slot) == slot);
    close(other[0]);
    gbm_bo_destroy(allocate(d, 0));
    gbm_bo_destroy(a); gbm_device_destroy(d);
    assert(!channels && !leases);
    idle(other[1]);
    close(slot); close(other[1]); close(server); close(gpu);
    puts("GBM channel tests passed");
    return 0;
}
