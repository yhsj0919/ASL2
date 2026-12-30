// SPDX-License-Identifier: MIT
// Wayland 的 linux-dmabuf 反馈提供 dev_t，libdrm 只枚举 /dev/dri。
// 使用 kbase 的设备仍有真实的渲染节点，GBM 后端可直接打开该节点。
// 只补设备发现。绝不把 0:0、未知设备或不可访问的节点当成 GPU，
// 不接管 ioctl、设备授权、缓冲分配、同步或客户端请求的软件渲染。
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

// 兼容 libdrm 2 的 drmDevice / drmPlatformBusInfo 布局。用一次分配保存节点
// 数组和路径，让客体原版 drmDevicesEqual 和 drmFreeDevice 负责比较和回收。
// 不链接宿主 libdrm 或 bionic。仅发布 render 节点，不提供显示控制节点。
enum { NODE_RENDER = 2, BUS_PLATFORM = 2 };
struct device {
    char **nodes;
    int available_nodes, bustype;
    void *businfo, *deviceinfo;
};
struct platform_render {
    struct device header;
    char *nodes[3];
    char fullname[512];
    char path[128];
};
_Static_assert(sizeof(struct device) == 32 && sizeof(dev_t) == 8, "arm64 drm ABI");

static int lookup_render(dev_t id, struct device **result, int rc) {
    const char *node = getenv("NG_WAYLAND_RENDER_DEVICE");
    if (!node || strcmp(node, "/dev/mali0")) return rc;
    struct stat st;
    if (stat(node, &st) || !S_ISCHR(st.st_mode) || !st.st_rdev || (id && st.st_rdev != id)) return rc;
    id = st.st_rdev;
    int fd = open(node, O_RDWR | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return rc;
    int match = !fstat(fd, &st) && S_ISCHR(st.st_mode) && st.st_rdev == id;
    close(fd);
    if (!match) return rc;
    if (!result) return 1;
    struct platform_render *p = calloc(1, sizeof(*p));
    if (!p) return -ENOMEM;
    memcpy(p->path, node, strlen(node) + 1);
    memcpy(p->fullname, p->path, strlen(p->path) + 1);
    p->nodes[NODE_RENDER] = p->path;
    p->header.nodes = p->nodes;
    p->header.available_nodes = 1 << NODE_RENDER;
    p->header.bustype = BUS_PLATFORM;
    p->header.businfo = p->fullname;
    *result = &p->header;
    return 1;
}

int drmGetDeviceFromDevId(dev_t id, unsigned flags, struct device **result) {
    typedef int (*query_fn)(dev_t, unsigned, struct device **);
    query_fn next = (query_fn)dlsym(RTLD_NEXT, "drmGetDeviceFromDevId");
    int rc = next ? next(id, flags, result) : -ENODEV;
    if ((rc != -ENODEV && rc != -ENOENT && rc != -EINVAL) || !id || !result || (flags & ~1u)) return rc;
    int n = lookup_render(id, result, rc);
    return n == 1 ? 0 : n;
}

// 有些 libdrm 在库内直接调用按设备号查询的实现。只接管 dev_t 入口会造成
// 同一个设备在 Wayland 反馈可见，按 GBM 的 fd 查询却消失。
int drmGetDevice2(int fd, unsigned flags, struct device **result) {
    typedef int (*query_fn)(int, unsigned, struct device **);
    query_fn next = (query_fn)dlsym(RTLD_NEXT, "drmGetDevice2");
    int rc = next ? next(fd, flags, result) : -ENODEV;
    if ((rc != -ENODEV && rc != -ENOENT && rc != -EINVAL) || !result || (flags & ~1u)) return rc;
    struct stat st;
    if (fstat(fd, &st) || !S_ISCHR(st.st_mode) || !st.st_rdev) return rc;
    int n = lookup_render(st.st_rdev, result, rc);
    return n == 1 ? 0 : n;
}

int drmGetDevice(int fd, struct device **result) {
    return drmGetDevice2(fd, 1, result);
}

// 新合成器会用两次枚举建立设备兼容表。即使收到正确的 dev_t，枚举为空
// 仍会回退到 CPU。已有原生 DRM 设备时保留原有枚举和顺序。
int drmGetDevices2(unsigned flags, struct device **results, int capacity) {
    typedef int (*list_fn)(unsigned, struct device **, int);
    list_fn next = (list_fn)dlsym(RTLD_NEXT, "drmGetDevices2");
    int rc = next ? next(flags, results, capacity) : -ENODEV;
    if (rc > 0 || (flags & ~1u) || capacity < 0 || (results && !capacity)) return rc;
    // Android 上枚举 /dev/dri 可能得到 EACCES。只检查独立授权的 kbase
    // 节点，不能打开它时保留原始错误，不替客体访问 /dev/dri。
    if (rc && rc != -ENODEV && rc != -ENOENT && rc != -EACCES) return rc;
    return lookup_render(0, results, rc);
}

int drmGetDevices(struct device **results, int capacity) {
    return drmGetDevices2(1, results, capacity);
}
