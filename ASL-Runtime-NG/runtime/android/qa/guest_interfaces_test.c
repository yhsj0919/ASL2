// 在客体动态加载器下运行，检查名称、索引、结束哨兵、释放和 FD 生命周期。
#include <net/if.h>
#include <ifaddrs.h>
#include <netinet/in.h>
#include <netpacket/packet.h>
#include <stdio.h>
#include <errno.h>
#include <fcntl.h>
#include <unistd.h>
#include <string.h>

#if defined(NG_TEST_ENTRY) && defined(__ANDROID__)
// 用 NDK 头文件交叉编译时也要读取客体 libc 的 errno。
extern int *__errno_location(void);
#undef errno
#define errno (*__errno_location())
#endif

#define CHECK(expr) do { if (!(expr)) { \
    printf("failed at %d: %s errno=%d\n", __LINE__, #expr, errno); return 1; \
} } while (0)

static int next_fd(void) {
    int fd = open("/dev/null", O_RDONLY | O_CLOEXEC);
    if (fd >= 0) close(fd);
    return fd;
}

static int check_addresses(struct ifaddrs *list) {
    int loop = 0, links = 0, count = 0;
    for (struct ifaddrs *p = list; p; p = p->ifa_next) {
        CHECK(++count <= 65536 && p->ifa_name);
        if (p->ifa_addr && p->ifa_addr->sa_family == AF_PACKET) {
            struct sockaddr_ll *link = (struct sockaddr_ll *)p->ifa_addr;
            CHECK(link->sll_ifindex > 0);
            CHECK((unsigned)link->sll_ifindex == if_nametoindex(p->ifa_name));
            if (!strcmp(p->ifa_name, "lo")) ++links;
        }
        if (!p->ifa_addr || p->ifa_addr->sa_family != AF_INET) continue;
        struct ifaddrs *q = list;
        while (q != p && !(q->ifa_addr && q->ifa_addr->sa_family == AF_PACKET &&
                           !strcmp(q->ifa_name, p->ifa_name))) q = q->ifa_next;
        CHECK(q != p);
        CHECK(p->ifa_netmask && p->ifa_netmask->sa_family == AF_INET);
        if (p->ifa_flags & IFF_POINTOPOINT)
            CHECK(p->ifa_dstaddr && p->ifa_dstaddr->sa_family == AF_INET);
        else if (p->ifa_flags & IFF_BROADCAST)
            CHECK(p->ifa_broadaddr && p->ifa_broadaddr->sa_family == AF_INET);
        if (strcmp(p->ifa_name, "lo")) continue;
        CHECK(p->ifa_flags & IFF_LOOPBACK);
        struct sockaddr_in *addr = (struct sockaddr_in *)p->ifa_addr;
        struct sockaddr_in *mask = (struct sockaddr_in *)p->ifa_netmask;
        if (ntohl(addr->sin_addr.s_addr) == INADDR_LOOPBACK) {
            CHECK(ntohl(mask->sin_addr.s_addr) == 0xff000000u);
            ++loop;
        }
    }
    CHECK(loop == 1 && links == 1);
    return 0;
}

int main(int argc, char **argv) {
    if (argc == 2 && !strcmp(argv[1], "--status")) {
        struct if_nameindex *names = if_nameindex();
        int name_error = names ? 0 : errno;
        if (names) if_freenameindex(names);
        struct ifaddrs *list = NULL;
        int addr_error = getifaddrs(&list) ? errno : 0;
        if (!addr_error) freeifaddrs(list);
        printf("if_nameindex=%d getifaddrs=%d\n", name_error, addr_error);
        return 0;
    }
    int before = next_fd();
    CHECK(before >= 0);
    for (int pass = 0; pass < 300; ++pass) {
        struct if_nameindex *all = if_nameindex();
        CHECK(all != NULL);
        int n = 0, loop = 0;
        for (; all[n].if_index; ++n) {
            char name[IF_NAMESIZE];
            CHECK(all[n].if_name && if_indextoname(all[n].if_index, name) == name);
            CHECK(!strcmp(all[n].if_name, name));
            CHECK(if_nametoindex(name) == all[n].if_index);
            if (!strcmp(name, "lo")) ++loop;
            for (int j = 0; j < n; ++j) CHECK(all[n].if_index != all[j].if_index);
        }
        CHECK(!all[n].if_name && loop == 1);
        if_freenameindex(all);
        struct ifaddrs *first = NULL, *second = NULL;
        CHECK(!getifaddrs(&first) && first);
        CHECK(!getifaddrs(&second) && second && first != second);
        CHECK(!check_addresses(first));
        freeifaddrs(first);
        CHECK(!check_addresses(second));
        freeifaddrs(second);
        CHECK(next_fd() == before);
    }
    char name[IF_NAMESIZE];
    errno = 0;
    CHECK(!if_nametoindex("ng-no-device") && errno == ENODEV);
    errno = 0;
    CHECK(!if_indextoname(0, name) && errno == ENXIO);
    CHECK(next_fd() == before);
    printf("interfaces: 300 rounds, addresses, missing devices and FD reuse OK\n");
    return 0;
}

#ifdef NG_TEST_ENTRY
// 缺少 crt1.o 时，AArch64 下用 -nostdlib -fPIE -pie -DNG_TEST_ENTRY
// -Wl,-e,ng_test_start 显式链接客体 libc.so.6 或 ld-musl-aarch64.so.1。
// 直接调用加载器时，musl 剥离命令行选项后 sp 可能只对齐到 8 字节。
// 从原始栈读 argc/argv，重新对齐 sp，再由 libc 初始化并调用 main。
__asm__(
    ".text\n"
    ".global ng_test_start\n"
    "ng_test_start:\n"
    "mov x29, #0\n"
    "mov x30, #0\n"
    "mov x5, x0\n"
    "mov x6, sp\n"
    "and sp, x6, #-16\n"
    "ldr x1, [x6]\n"
    "add x2, x6, #8\n"
    "mov x3, #0\n"
    "mov x4, #0\n"
    "adrp x0, :got:main\n"
    "ldr x0, [x0, :got_lo12:main]\n"
    "bl __libc_start_main\n"
    "brk #0\n"
);
#endif
