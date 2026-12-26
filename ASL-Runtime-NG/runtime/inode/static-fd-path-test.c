#include <asm/unistd.h>

static long call(long number, long a, long b, long c, long d) {
    register long x0 __asm__("x0") = a;
    register long x1 __asm__("x1") = b;
    register long x2 __asm__("x2") = c;
    register long x3 __asm__("x3") = d;
    register long x8 __asm__("x8") = number;
    __asm__ volatile("svc 0" : "+r"(x0) : "r"(x1), "r"(x2), "r"(x3), "r"(x8) : "memory");
    return x0;
}

static char *append(char *out, const char *text) {
    while (*text) *out++ = *text++;
    return out;
}

static char *decimal(char *out, unsigned number) {
    char digits[12];
    unsigned used = 0;
    do { digits[used++] = '0' + number % 10; number /= 10; } while (number);
    while (used) *out++ = digits[--used];
    return out;
}

static long readlink(const char *path, char *out, unsigned cap) {
    return call(__NR_readlinkat, -100, (long)path, (long)out, cap);
}

int trial(long *stack) {
    if (stack[0] != 2) return 1;
    const char *peer = (const char *)stack[2];
    long fd = call(__NR_openat, -100, (long)"/etc/passwd", 0, 0);
    if (fd < 0) return 2;
    char path[128], value[256];
    *decimal(append(path, "/proc/self/fd/"), (unsigned)fd) = 0;
    long len = readlink(path, value, sizeof(value));
    if (len != 11) return 3;
    for (int i = 0; i < 11; ++i) if (value[i] != "/etc/passwd"[i]) return 3;
    *append(append(append(path, "/proc/"), peer), "/root") = 0;
    if (readlink(path, value, 1) != 1 || value[0] != '/') return 4;
    if (readlink("/proc/self/root", value, 1) != 1 || value[0] != '/') return 5;
    if (call(__NR_read, fd, (long)value, sizeof(value), 0) <= 0) return 6;
    call(__NR_close, fd, 0, 0, 0);
    static const char message[] = "PASS static readlinkat, child fd, peer and self root, descriptor read\n";
    call(__NR_write, 1, (long)message, sizeof(message) - 1, 0);
    return 0;
}

__asm__(".global _start\n_start:\nmov x0, sp\nbl trial\nmov x8, #93\nsvc 0\n");
