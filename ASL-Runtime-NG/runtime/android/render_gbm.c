// SPDX-License-Identifier: MIT
// 嵌套合成器自行申请 GBM BO，绕过 Vulkan WSI 的 gralloc 分配入口。这里在
// 首次绘制前替换分配，不改客体程序，不把已有画面复制到另一块缓冲。
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdatomic.h>
#include <sys/stat.h>
#pragma GCC diagnostic push
#pragma GCC diagnostic ignored "-Wsign-compare"
#include "ng_gralloc_socket.h"
#pragma GCC diagnostic pop

// NDK 提供的是 bionic 头文件，客体预加载库使用 glibc/musl 的 TLS。
// EINTR 重试若引用 Android 的 __errno，会使任何桌面程序在装载时直接退出。
#ifdef __BIONIC__
#undef errno
extern int *__errno_location(void);
#define errno (*__errno_location())
#endif

// 双屏 EGL/GBM 合成没有 vkQueuePresentKHR，PanVK 无法按每帧提交数扩展预算。
// G2 默认只允许两笔 GPU 提交，实测两屏同时绘制时提交线程近半时间等待队列。
// 给两路合计四笔，仍由原驱动等待完成，显示队列和释放栅栏保持原义。
// 在客体加载器初始化时限制作用域。KDE 快捷键能从合成器直接启动终端，
// 所以不能把队列参数直接导出给整个桌面。只清理由 NG 添加且未变更的值。
__attribute__((constructor)) static void ng_gbm_output_budget(void) {
    const char *parent = getenv("NG_GBM_DUAL_PARENT");
    if (!parent) return;
    const char *depth = getenv("PANVK_KBASE_MAX_INFLIGHT");
    if (!strcmp(parent, "applied")) {
        if (depth && !strcmp(depth, "4")) unsetenv("PANVK_KBASE_MAX_INFLIGHT");
        unsetenv("NG_GBM_DUAL_PARENT");
        return;
    }
    char pid[24];
    snprintf(pid, sizeof(pid), "%d", (int)getpid());
    if (!strcmp(parent, pid)) return; // wrapper 本身不绘制，保留标记供重启。
    snprintf(pid, sizeof(pid), "%d", (int)getppid());
    const char *icd = getenv("VK_DRIVER_FILES");
    if (!icd) icd = getenv("VK_ICD_FILENAMES");
    const char *gl = getenv("GALLIUM_DRIVER");
    const char *sw = getenv("LIBGL_ALWAYS_SOFTWARE");
    if (!depth && !strcmp(parent, pid) && gl && !strcmp(gl, "zink") &&
        icd && !strcmp(icd, "/opt/ng-graphics/g2.json") && (!sw || !strcmp(sw, "0")) &&
        !setenv("NG_GBM_DUAL_PARENT", "applied", 1) &&
        !setenv("PANVK_KBASE_MAX_INFLIGHT", "4", 0)) return;
    unsetenv("NG_GBM_DUAL_PARENT");
}

// 受监督图形子进程可能在第一次分配前已封根。驱动装载时记录真实的
// 字符设备号，此后只与在用 GBM fd 比对，无需在沙箱内再次查询设备路径。
// 缓存缺失仍需现场核验，不能单靠环境中的节点名确认驱动。
static struct stat render_identity;
static char render_node[64];
__attribute__((constructor)) static void remember_render_identity(void) {
    const char *path = getenv("NG_WAYLAND_RENDER_DEVICE");
    if (path && (!strcmp(path, "/dev/kgsl-3d0") || !strcmp(path, "/dev/mali0")) &&
        !lstat(path, &render_identity) && S_ISCHR(render_identity.st_mode) && render_identity.st_rdev)
        strcpy(render_node, path);
}

// 仅引用 GBM 的公开 ABI，不向客体加载 Android 的 libgbm 或 libc。
struct gbm_device;
struct gbm_bo;
typedef struct gbm_device Device;
typedef struct gbm_bo Bo;
enum { SCANOUT = 1, RENDERING = 4, LINEAR = 16, IMPORT_FD_MODIFIER = 0x5504 };
struct import_data {
    uint32_t width, height, format, num_fds;
    int fds[4], strides[4], offsets[4];
    uint64_t modifier;
};
_Static_assert(sizeof(struct import_data) == 72, "GBM modifier ABI");
_Static_assert(sizeof(struct ng_gralloc_request) == 56, "display buffer ABI");

// 只跟踪本库替代的 BO。不能占用 gbm_bo_set_user_data，调用程序可能也使用它。
// 每个 BO 的分配租约活到 BO 销毁。Wayland 端匹配后独立持有 AHB，仍由
// SurfaceControl 消费端的释放栅栏决定何时允许 wl_buffer.release。
struct channel {
    Device *device;
    pid_t owner;
    int fd, busy;
    unsigned refs;
    struct stat identity;
    struct channel *next;
};
static struct channel *channels;
struct lease {
    Bo *bo;
    int peer;
    struct channel *channel;
    uint64_t id;
    struct lease *next;
};
static struct lease *leases;
static atomic_flag lease_lock = ATOMIC_FLAG_INIT;
static _Thread_local unsigned depth;

static void lock_leases(void) {
    while (atomic_flag_test_and_set_explicit(&lease_lock, memory_order_acquire)) {}
}
static void unlock_leases(void) {
    atomic_flag_clear_explicit(&lease_lock, memory_order_release);
}

// Mesa 的 EGL 插件也可能通过 RTLD_LOCAL 加载 GBM，不能为此新加载第二份库。
static void *gbm_symbol(const char *name) {
    void *fn = dlsym(RTLD_NEXT, name);
    if (!fn) {
        void *loaded = dlopen("libgbm.so.1", RTLD_LAZY | RTLD_NOLOAD);
        if (loaded) {
            fn = dlsym(loaded, name);
            dlclose(loaded);
        }
    }
    return fn;
}

// 部分受监督的 GPU 客户端只在打开 GBM 设备时建立显示连接。此后只用
// 本设备和本进程持有的分配通道。没有设备租约时保留原 BO，不另建连接。
// 同一顺序包连接至多有一笔等待回复的 ALLOC。FREE 无回复，按 id 归还。
static int channel_valid(const struct channel *c) {
    struct stat st;
    return c->owner == getpid() && !fstat(c->fd, &st) && S_ISSOCK(st.st_mode) &&
        st.st_dev == c->identity.st_dev && st.st_ino == c->identity.st_ino;
}

static void channel_unref(struct channel *c) {
    lock_leases();
    int last = --c->refs == 0;
    unlock_leases();
    if (last) {
        if (channel_valid(c)) close(c->fd);
        free(c);
    }
}

static struct channel *channel_acquire(Device *dev) {
    pid_t pid = getpid();
    lock_leases();
    struct channel *c = channels;
    while (c && (c->device != dev || c->owner != pid)) c = c->next;
    if (c && !c->busy) {
        c->busy = 1;
        ++c->refs;
    } else c = NULL;
    unlock_leases();
    if (c && !channel_valid(c)) {
        channel_unref(c);
        return NULL;
    }
    return c;
}

Device *gbm_create_device(int fd) {
    __typeof__(&gbm_create_device) next = gbm_symbol("gbm_create_device");
    if (!next) return NULL;
    Device *dev = next(fd);
    const char *dir = getenv("NG_WAYLAND_GRALLOC_DIR");
    struct stat st;
    if (!dev || !getenv("NG_GBM_DEVICE_CHANNEL") || !dir || strcmp(dir, "/run/ng-display") ||
        !render_node[0] || fstat(fd, &st) || !S_ISCHR(st.st_mode) ||
        st.st_rdev != render_identity.st_rdev) return dev;
    int peer = ng_gralloc_connect(dir);
    if (peer < 0) return dev;
    struct channel *c = calloc(1, sizeof(*c));
    if (!c || fstat(peer, &c->identity) || !S_ISSOCK(c->identity.st_mode)) {
        close(peer);
        free(c);
        return dev;
    }
    c->device = dev;
    c->owner = getpid();
    c->fd = peer;
    c->refs = 1;
    lock_leases();
    c->next = channels;
    channels = c;
    unlock_leases();
    return dev;
}

void gbm_device_destroy(Device *dev) {
    __typeof__(&gbm_device_destroy) next = gbm_symbol("gbm_device_destroy");
    if (!next) return;
    pid_t pid = getpid();
    lock_leases();
    struct channel **p = &channels;
    while (*p && ((*p)->device != dev || (*p)->owner != pid)) p = &(*p)->next;
    struct channel *c = *p;
    if (c) *p = c->next;
    unlock_leases();
    next(dev);
    if (c) channel_unref(c);
}

static int send_request(int peer, const struct ng_gralloc_request *q) {
    ssize_t n;
    do { n = send(peer, q, sizeof(*q), MSG_NOSIGNAL); } while (n < 0 && errno == EINTR);
    return n == sizeof(*q);
}

static int request_fd(int peer, const struct ng_gralloc_request *q, uint64_t *id, uint32_t *hint, int *valid) {
    *valid = 0;
    if (!send_request(peer, q)) return -1;
    struct ng_gralloc_reply reply = {0};
    union { struct cmsghdr align; char bytes[CMSG_SPACE(sizeof(int))]; } control;
    struct iovec iov = { &reply, sizeof(reply) };
    struct msghdr msg = { .msg_iov = &iov, .msg_iovlen = 1,
        .msg_control = control.bytes, .msg_controllen = sizeof(control.bytes) };
    ssize_t n;
    do { n = recvmsg(peer, &msg, MSG_CMSG_CLOEXEC); } while (n < 0 && errno == EINTR);
    if (n < 0) return -1;
    int fd = -1, count = 0;
    // ARM64 的单 FD 控制区最多放一个头，但对齐填充还能放第二个 FD。
    // 全部关闭多出的 FD，同时免去对 glibc 私有 __cmsg_nxthdr 符号的依赖。
    _Static_assert(CMSG_SPACE(sizeof(int)) < 2 * CMSG_LEN(0), "one control header");
    struct cmsghdr *c = CMSG_FIRSTHDR(&msg);
    if (c && c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS &&
        c->cmsg_len >= CMSG_LEN(0) && c->cmsg_len <= sizeof(control.bytes)) {
        size_t length = c->cmsg_len - CMSG_LEN(0);
        for (size_t i = 0; i + sizeof(int) <= length; i += sizeof(int)) {
            int candidate;
            memcpy(&candidate, CMSG_DATA(c) + i, sizeof(int));
            if (count++) close(candidate);
            else fd = candidate;
        }
    }
    if (n == sizeof(reply) && !(msg.msg_flags & (MSG_TRUNC | MSG_CTRUNC)) && reply.magic == q->magic) {
        if (reply.status == 0 && reply.id) {
            *id = reply.id;
            if (reply.size >= q->size && count == 1) {
                *valid = 1;
                return fd;
            }
        } else if (reply.status == 1 && !count && !reply.id) {
            // 只有本次布局不支持，后续同设备的窗口仍可协商其他尺寸。
            *valid = 1;
        } else if (reply.status == NG_GRALLOC_RETRY_STRIDE && hint && !count && !reply.id &&
                   q->id == NG_GRALLOC_ALLOW_STRIDE && reply.size >= (uint64_t)q->width * 4 &&
                   reply.size <= 16384u * 4 && reply.size % 4 == 0 && reply.size != q->stride) {
            *hint = (uint32_t)reply.size;
            *valid = 1;
        }
    }
    if (fd >= 0) close(fd);
    return -1;
}

// 导入失败时还没有把 BO 交给调用方。明确退回这次 ALLOC 的引用，避免
// 被宿主当成等待 wl_buffer 首次转交的候选。成功路径仍由正常显示栅栏回收。
static void release_alloc(int peer, uint64_t id, struct channel *c) {
    if (peer < 0) return;
    if (id && (!c || channel_valid(c))) {
        struct ng_gralloc_request q = { .magic = 0x42444444, .version = 1, .operation = 2, .id = id };
        send_request(peer, &q);
    }
    if (c) channel_unref(c);
    else close(peer);
}

static int supported_format(uint32_t format) {
    // 只协商宿主当前允许直出的 XR24、AR24、XB24、AB24。保留 HDR 原路径。
    return format == 0x34325258 || format == 0x34325241 ||
           format == 0x34324258 || format == 0x34324241;
}

static Bo *try_display(Device *dev, Bo *orig, uint32_t w, uint32_t h, uint32_t fmt, uint32_t flags) {
    int trace = getenv("NG_GBM_TRACE") != NULL;
    if (!orig || !w || !h || !(flags & (SCANOUT | RENDERING)) ||
        (flags & ~(SCANOUT | RENDERING | LINEAR)) || !supported_format(fmt)) {
        if (trace) dprintf(2, "NG-GBM skip %ux%u fmt=%x flags=%x original=%d\n", w, h, fmt, flags, !!orig);
        return orig;
    }
    const char *node = getenv("NG_WAYLAND_RENDER_DEVICE");
    const char *dir = getenv("NG_WAYLAND_GRALLOC_DIR");
    // KGSL 和 kbase 都能通过 DMA-BUF 共享线性输出。UBWC 等有修改符的布局
    // 仍走原始 BO；不能把压缩帧当作 Android 分配的线性缓冲导入。
    if (!node || (strcmp(node, "/dev/mali0") && strcmp(node, "/dev/kgsl-3d0")) ||
        !dir || dir[0] != '/') return orig;
    int (*device_fd)(Device *) = gbm_symbol("gbm_device_get_fd");
    int (*bo_fd)(Bo *) = gbm_symbol("gbm_bo_get_fd");
    int (*planes)(Bo *) = gbm_symbol("gbm_bo_get_plane_count");
    uint32_t (*offset)(Bo *, int) = gbm_symbol("gbm_bo_get_offset");
    uint32_t (*pitch)(Bo *) = gbm_symbol("gbm_bo_get_stride");
    uint32_t (*format)(Bo *) = gbm_symbol("gbm_bo_get_format");
    uint32_t (*width)(Bo *) = gbm_symbol("gbm_bo_get_width");
    uint32_t (*height)(Bo *) = gbm_symbol("gbm_bo_get_height");
    uint64_t (*modifier)(Bo *) = gbm_symbol("gbm_bo_get_modifier");
    Bo *(*import_bo)(Device *, uint32_t, void *, uint32_t) = gbm_symbol("gbm_bo_import");
    void (*destroy)(Bo *) = gbm_symbol("gbm_bo_destroy");
    if (!device_fd || !bo_fd || !planes || !offset || !pitch || !modifier || !import_bo || !destroy ||
        !format || !width || !height)
        return orig;
    struct stat actual, expected;
    int gpu = device_fd(dev);
    uint32_t stride = pitch(orig);
    uint64_t mod = modifier(orig);
    if (trace) dprintf(2, "NG-GBM request pid=%d %ux%u fmt=%x flags=%x stride=%u mod=%llx gpu=%d\n",
                       getpid(), w, h, fmt, flags, stride, (unsigned long long)mod, gpu);
    if (!strcmp(node, render_node)) expected = render_identity;
    else if (lstat(node, &expected)) {
        if (trace) dprintf(2, "NG-GBM node lookup unavailable errno=%d\n", errno);
        return orig;
    }
    if (gpu < 0 || !expected.st_rdev || fstat(gpu, &actual) ||
        !S_ISCHR(expected.st_mode) || !S_ISCHR(actual.st_mode) || expected.st_rdev != actual.st_rdev) {
        if (trace) dprintf(2, "NG-GBM device mismatch node=%s gpu=%d\n", node, gpu);
        return orig;
    }
    if (mod || planes(orig) != 1 || offset(orig, 0) || stride < (uint64_t)w * 4 ||
        stride > INT32_MAX || stride % 4 || format(orig) != fmt || width(orig) != w || height(orig) != h) {
        if (trace) dprintf(2, "NG-GBM incompatible layout %ux%u fmt=%x planes=%d mod=%llx\n",
                           width(orig), height(orig), format(orig), planes(orig), (unsigned long long)mod);
        return orig;
    }
    int original = bo_fd(orig);
    if (original < 0) return orig;
    off_t size = lseek(original, 0, SEEK_END);
    if (size > 0) lseek(original, 0, SEEK_SET);
    close(original);
    if (size <= 0 || (uint64_t)size < (uint64_t)stride * h) return orig;
    struct ng_gralloc_request q = { .magic = 0x42444444, .version = 1, .operation = 1,
        .width = w, .height = h, .format = fmt, .stride = stride, .size = size,
        .id = NG_GRALLOC_ALLOW_STRIDE };
    int scoped = getenv("NG_GBM_DEVICE_CHANNEL") != NULL;
    if (scoped && (w == 1 || h == 1)) return orig;
    struct channel *channel = scoped ? channel_acquire(dev) : NULL;
    if (scoped && !channel) return orig;
    int peer = channel ? channel->fd : ng_gralloc_connect(dir);
    uint64_t id = 0;
    uint32_t hint = 0;
    int valid = 0;
    int fd = peer < 0 ? -1 : request_fd(peer, &q, &id, &hint, &valid);
    if (fd < 0 && hint) {
        // 仅在原布局无法精确匹配时重试一次。新 BO 仍须实际导入、重新导出
        // 并证明格式、宽高、单平面、偏移、步长和 DMA-BUF 身份全部一致。
        if (trace) dprintf(2, "NG-GBM retry %ux%u pitch=%u gralloc=%u\n", w, h, stride, hint);
        q.id = 0;
        q.stride = stride = hint;
        if (q.size < (uint64_t)stride * h) q.size = (uint64_t)stride * h;
        fd = request_fd(peer, &q, &id, NULL, &valid);
    }
    if (channel) {
        // 超时或异常回复后停用此通道，避免把迟到的 fd 错配给下一个 BO。
        lock_leases();
        channel->busy = !valid;
        unlock_leases();
    }
    if (fd < 0) {
        if (trace) dprintf(2, "NG-GBM allocation fallback peer=%d size=%lld errno=%d\n", peer, (long long)size, errno);
        release_alloc(peer, id, channel);
        return orig;
    }
    struct import_data data = { .width = w, .height = h, .format = fmt,
        .num_fds = 1, .fds = {fd}, .strides = {(int)stride} };
    Bo *bo = import_bo(dev, IMPORT_FD_MODIFIER, &data, flags);
    // 重新导出必须还是同一 DMA-BUF；有的驱动导入后会另行分配或重排。
    int exported = bo ? bo_fd(bo) : -1;
    int same = exported >= 0 && !fstat(fd, &expected) && !fstat(exported, &actual) &&
               expected.st_dev == actual.st_dev && expected.st_ino == actual.st_ino &&
               planes(bo) == 1 && !offset(bo, 0) && !modifier(bo) && pitch(bo) == stride &&
               format(bo) == fmt && width(bo) == w && height(bo) == h;
    if (trace) dprintf(2, "NG-GBM import pid=%d %ux%u bo=%p fd=%d same=%d inode=%llu\n",
                       getpid(), w, h, bo, exported, same, same ? (unsigned long long)actual.st_ino : 0ULL);
    close(fd);
    if (exported >= 0) close(exported);
    struct lease *entry = same ? malloc(sizeof(*entry)) : NULL;
    if (!entry) {
        if (bo) destroy(bo);
        release_alloc(peer, id, channel);
        return orig;
    }
    lock_leases();
    *entry = (struct lease){bo, peer, channel, id, leases};
    leases = entry;
    unlock_leases();
    destroy(orig);
    return bo;
}

// 有些 GBM 版本的旧入口调用新入口，仅在最外层替换一次。
Bo *gbm_bo_create(Device *d, uint32_t w, uint32_t h, uint32_t fmt, uint32_t flags) {
    __typeof__(&gbm_bo_create) next = gbm_symbol("gbm_bo_create");
    if (!next) return NULL;
    ++depth;
    Bo *bo = next(d, w, h, fmt, flags);
    if (depth == 1) bo = try_display(d, bo, w, h, fmt, flags);
    --depth;
    return bo;
}

Bo *gbm_bo_create_with_modifiers(Device *d, uint32_t w, uint32_t h, uint32_t fmt,
                                 const uint64_t *mods, unsigned count) {
    __typeof__(&gbm_bo_create_with_modifiers) next = gbm_symbol("gbm_bo_create_with_modifiers");
    if (!next) return NULL;
    ++depth;
    Bo *bo = next(d, w, h, fmt, mods, count);
    if (depth == 1) bo = try_display(d, bo, w, h, fmt, RENDERING);
    --depth;
    return bo;
}

Bo *gbm_bo_create_with_modifiers2(Device *d, uint32_t w, uint32_t h, uint32_t fmt,
                                  const uint64_t *mods, unsigned count, uint32_t flags) {
    __typeof__(&gbm_bo_create_with_modifiers2) next = gbm_symbol("gbm_bo_create_with_modifiers2");
    if (!next) return NULL;
    ++depth;
    Bo *bo = next(d, w, h, fmt, mods, count, flags);
    if (depth == 1) bo = try_display(d, bo, w, h, fmt, flags);
    --depth;
    return bo;
}

void gbm_bo_destroy(Bo *bo) {
    __typeof__(&gbm_bo_destroy) next = gbm_symbol("gbm_bo_destroy");
    if (!next) return;
    lock_leases();
    struct lease **p = &leases;
    while (*p && (*p)->bo != bo) p = &(*p)->next;
    struct lease *owned = *p;
    if (owned) *p = owned->next;
    unlock_leases();
    next(bo);
    if (owned) {
        // 旧的一连接一 BO 路径需保留断开后的 Wayland 交接语义。
        release_alloc(owned->peer, owned->channel ? owned->id : 0, owned->channel);
        free(owned);
    }
}
