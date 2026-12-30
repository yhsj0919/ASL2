// 普通 Linux 会话的只读网卡名称和地址接口。Android 允许查询已有地址和设备名，
// 但部分系统拒绝 libc 的 RTM_GETLINK。这时保留正常的 libc ABI，
// 不需要 VPN，也不在隔离域或已有空间网卡视图上叠加宿主接口。
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <ifaddrs.h>
#include <linux/netlink.h>
#include <linux/sockios.h>
#include <net/if.h>
#include <netpacket/packet.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <unistd.h>

extern int *__errno_location(void);
#undef errno
#define errno (*__errno_location())

static int allow_fallback(int error) {
    if (getenv("NG_NETLINK_MODE") || getenv("NG_TUN_ENDPOINT")) return 0;
    if (error == EACCES || error == EPERM) return 1;
    // musl may report ENOBUFS for a denied route-netlink bind. Confirm the
    // actual permission error first; a genuine buffer shortage must propagate.
    if (error != ENOBUFS) return 0;
    int fd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_ROUTE);
    struct sockaddr_nl address = { .nl_family = AF_NETLINK };
    int denied = (fd < 0 || bind(fd, (struct sockaddr *)&address, sizeof(address)) < 0)
            && (errno == EACCES || errno == EPERM);
    if (fd >= 0) close(fd);
    errno = error;
    return denied;
}

static int query(int fd, unsigned long op, void *data) {
    int rc;
    do { rc = ioctl(fd, op, data); } while (rc < 0 && errno == EINTR);
    return rc;
}

static int name_request(unsigned long op, struct ifreq *req) {
    int fd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    int rc = query(fd, op, req), error = errno;
    close(fd);
    errno = error;
    return rc;
}

unsigned if_nametoindex(const char *name) {
    unsigned (*original)(const char *) = dlsym(RTLD_NEXT, "if_nametoindex");
    if (!original) { errno = ENOSYS; return 0; }
    unsigned id = original(name);
    if (id || !allow_fallback(errno)) return id;
    size_t n = strnlen(name, IFNAMSIZ);
    if (!n || n == IFNAMSIZ) { errno = ENODEV; return 0; }
    struct ifreq req = {0};
    memcpy(req.ifr_name, name, n);
    return name_request(SIOCGIFINDEX, &req) ? 0 : (unsigned)req.ifr_ifindex;
}

char *if_indextoname(unsigned id, char *name) {
    char *(*original)(unsigned, char *) = dlsym(RTLD_NEXT, "if_indextoname");
    if (!original) { errno = ENOSYS; return NULL; }
    char *result = original(id, name);
    if (result || !allow_fallback(errno)) return result;
    struct ifreq req = {0};
    req.ifr_ifindex = id;
    if (name_request(SIOCGIFNAME, &req)) {
        if (errno == ENODEV) errno = ENXIO;
        return NULL;
    }
    memcpy(name, req.ifr_name, IFNAMSIZ);
    return name;
}

// glibc 和 musl 对名称的分配方式不同。所有返回值都统一为单块内存，
// 原生成功的列表立即交还给原 libc，避免混用两个分配约定。
static struct if_nameindex *allocate_list(size_t n) {
    if (n > 65536) { errno = ENOBUFS; return NULL; }
    return calloc(1, (n + 1) * sizeof(struct if_nameindex) + n * IFNAMSIZ);
}

void if_freenameindex(struct if_nameindex *items) {
    free(items);
}

// SIOCGIFCONF 只返回配置了 IPv4 地址的接口。同一设备可有多个地址，只有
// if_nameindex 需要去重。多留一个 ifreq，避免把内核截断的结果当成完整列表。
static int read_addresses(int fd, struct ifreq **entries) {
    struct ifconf conf = {0};
    for (int capacity = 16; capacity <= 65536; capacity *= 2) {
        int bytes = capacity * sizeof(struct ifreq);
        struct ifreq *next = realloc(*entries, bytes);
        if (!next) return -1;
        *entries = next;
        conf.ifc_req = next;
        conf.ifc_len = bytes;
        if (query(fd, SIOCGIFCONF, &conf)) return -1;
        if (conf.ifc_len < 0 || conf.ifc_len > bytes || conf.ifc_len % sizeof(struct ifreq)) {
            errno = EIO;
            return -1;
        }
        if (bytes - conf.ifc_len >= (int)sizeof(struct ifreq))
            return conf.ifc_len / sizeof(struct ifreq);
    }
    errno = ENOBUFS;
    return -1;
}

struct if_nameindex *if_nameindex(void) {
    struct if_nameindex *(*original)(void) = dlsym(RTLD_NEXT, "if_nameindex");
    void (*release)(struct if_nameindex *) = dlsym(RTLD_NEXT, "if_freenameindex");
    if (!original || !release) { errno = ENOSYS; return NULL; }
    struct if_nameindex *native = original();
    if (native) {
        size_t n = 0;
        while (native[n].if_index) ++n;
        struct if_nameindex *out = allocate_list(n);
        if (out) {
            char *names = (char *)(out + n + 1);
            for (size_t i = 0; i < n; ++i) {
                out[i].if_index = native[i].if_index;
                out[i].if_name = names + i * IFNAMSIZ;
                memcpy(out[i].if_name, native[i].if_name, strnlen(native[i].if_name, IFNAMSIZ - 1));
            }
        }
        int error = errno;
        release(native);
        errno = error;
        return out;
    }
    if (!allow_fallback(errno)) return NULL;
    int fd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return NULL;
    struct ifreq *entries = NULL;
    struct if_nameindex *out = NULL;
    int count = read_addresses(fd, &entries);
    if (count < 0) goto finish;
    size_t n = count, used = 0;
    out = allocate_list(n);
    if (!out) goto finish;
    char *names = (char *)(out + n + 1);
    for (size_t i = 0; i < n; ++i) {
        struct ifreq req = entries[i];
        if (query(fd, SIOCGIFINDEX, &req)) {
            if (errno == ENODEV || errno == ENXIO) continue; // 网络切换期间设备已消失
            free(out);
            out = NULL;
            goto finish;
        }
        unsigned index = req.ifr_ifindex;
        size_t j = 0;
        while (j < used && out[j].if_index != index) ++j;
        if (!index || j != used) continue;
        out[used].if_index = index;
        out[used].if_name = names + used * IFNAMSIZ;
        memcpy(out[used].if_name, req.ifr_name, IFNAMSIZ - 1);
        ++used;
    }
finish: {
        int error = errno;
        free(entries);
        close(fd);
        errno = error;
        return out;
    }
}

struct interface_address {
    struct ifaddrs link, item;
    struct sockaddr_ll packet;
    char name[IFNAMSIZ];
    struct sockaddr addr, mask, peer;
};

// 原生列表可能包含 IPv6、链路地址和长度不定的 ifa_data，直接交还原 libc。
// 只登记回退分配的块，不能读取原生指针前的内存，也不占用公开字段做标记。
struct address_block {
    struct address_block *next;
    struct interface_address rows[];
};
static struct address_block *blocks;
static atomic_int lock_pid;

static void lock_blocks(void) {
    // fork 后子进程可以接管父进程遗留的锁。锁内只更改链表指针。
    int pid = getpid(), expected = 0;
    while (!atomic_compare_exchange_strong(&lock_pid, &expected, pid))
        if (expected == pid) expected = 0;
}

void freeifaddrs(struct ifaddrs *list) {
    if (!list) return;
    int saved = errno;
    lock_blocks();
    struct address_block **link = &blocks;
    while (*link && &(*link)->rows[0].link != list) link = &(*link)->next;
    struct address_block *owned = *link;
    if (owned) *link = owned->next;
    atomic_store(&lock_pid, 0);
    if (owned) free(owned);
    else {
        void (*release)(struct ifaddrs *) = dlsym(RTLD_NEXT, "freeifaddrs");
        if (release) release(list);
    }
    errno = saved;
}

static int fill_address(int fd, struct ifreq req, struct interface_address *row) {
    struct ifaddrs *item = &row->item;
    memcpy(row->name, req.ifr_name, IFNAMSIZ - 1);
    item->ifa_name = row->name;
    row->addr = req.ifr_addr;
    item->ifa_addr = &row->addr;
    if (query(fd, SIOCGIFFLAGS, &req)) return -1;
    item->ifa_flags = (unsigned short)req.ifr_flags;
    if (query(fd, SIOCGIFINDEX, &req)) return -1;
    // Qt 先用 AF_PACKET 的索引建立接口，再匹配 IPv4 地址。没有读取到
    // 硬件地址时 sll_halen 保持为零，不虚构 MAC 或设备类型。
    row->packet.sll_family = AF_PACKET;
    row->packet.sll_ifindex = req.ifr_ifindex;
    row->link.ifa_name = row->name;
    row->link.ifa_flags = item->ifa_flags;
    row->link.ifa_addr = (struct sockaddr *)&row->packet;
    if (query(fd, SIOCGIFNETMASK, &req)) return -1;
    row->mask = req.ifr_netmask;
    item->ifa_netmask = &row->mask;
    if (item->ifa_flags & IFF_POINTOPOINT) {
        if (query(fd, SIOCGIFDSTADDR, &req)) return -1;
        row->peer = req.ifr_dstaddr;
        item->ifa_dstaddr = &row->peer;
    } else if (item->ifa_flags & IFF_BROADCAST) {
        if (query(fd, SIOCGIFBRDADDR, &req)) return -1;
        row->peer = req.ifr_broadaddr;
        item->ifa_broadaddr = &row->peer;
    }
    return 0;
}

int getifaddrs(struct ifaddrs **list) {
    int (*original)(struct ifaddrs **) = dlsym(RTLD_NEXT, "getifaddrs");
    if (!original) { errno = ENOSYS; return -1; }
    int rc = original(list);
    if (!rc || !allow_fallback(errno)) return rc;
    int fd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    struct ifreq *entries = NULL;
    struct address_block *block = NULL;
    int count = read_addresses(fd, &entries);
    if (count < 0) goto finish;
    block = calloc(1, sizeof(*block) + count * sizeof(*block->rows));
    if (!block) goto finish;
    int used = 0;
    struct ifaddrs *first = NULL, **tail = &first;
    for (int i = 0; i < count; ++i) {
        if (entries[i].ifr_addr.sa_family != AF_INET) continue;
        struct interface_address *row = &block->rows[used];
        if (fill_address(fd, entries[i], row)) {
            if (errno == ENODEV || errno == ENXIO || errno == EADDRNOTAVAIL) continue;
            goto finish;
        }
        int j = 0;
        while (j < used && block->rows[j].packet.sll_ifindex != row->packet.sll_ifindex) ++j;
        if (j == used) {
            *tail = &row->link;
            tail = &row->link.ifa_next;
        }
        *tail = &row->item;
        tail = &row->item.ifa_next;
        ++used;
    }
    if (used) {
        lock_blocks();
        block->next = blocks;
        blocks = block;
        atomic_store(&lock_pid, 0);
        *list = first;
        block = NULL;
    } else *list = NULL;
    rc = 0;
finish: {
        int error = errno;
        free(block);
        free(entries);
        close(fd);
        errno = error;
        return rc;
    }
}
