/* Optional ARM64 glibc companion for quota-controlled BuildKit tmpfs.
 * Only the NG broker owns quota decisions. The userfaultfd must be created
 * in the address space which owns the VMA. */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/userfaultfd.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <unistd.h>

#define NG_PAGE_REQUEST 0x4e470001
struct watch {
    uintptr_t base;
    size_t length, page;
    off_t offset;
    int uffd, file;
};

static void dispose(struct watch *w) {
    if (w->uffd >= 0) close(w->uffd);
    if (w->file >= 0) close(w->file);
    free(w);
}

static void *faults(void *arg) {
    struct watch *w = arg;
    struct uffd_msg m;
    for (;;) {
        ssize_t n = read(w->uffd, &m, sizeof(m));
        if (n < 0 && errno == EINTR) continue;
        if (n != (ssize_t)sizeof(m)) _exit(125);
        if (m.event == UFFD_EVENT_UNMAP) {
            if (m.arg.remove.start <= w->base &&
                m.arg.remove.end >= w->base + w->length) break;
            continue;
        }
        if (m.event != UFFD_EVENT_PAGEFAULT) continue;
        uintptr_t addr = m.arg.pagefault.address & ~(w->page - 1);
        if (addr < w->base || addr - w->base >= w->length) _exit(125);
        if (syscall(SYS_fallocate, w->file, NG_PAGE_REQUEST,
                    w->offset + (addr - w->base), w->page) < 0) {
            struct uffdio_poison poison = {.range = { addr, w->page }};
            if (ioctl(w->uffd, UFFDIO_POISON, &poison) < 0 && errno != ENOENT)
                _exit(125);
            continue;
        }
        struct uffdio_writeprotect wp = {.range = { addr, w->page }};
        if (ioctl(w->uffd, UFFDIO_WRITEPROTECT, &wp) < 0 && errno != ENOENT)
            _exit(125);
    }
    dispose(w);
    return NULL;
}

void *mmap(void *hint, size_t length, int prot, int flags, int fd, off_t offset) {
    if (!(flags & MAP_SHARED) || !(prot & PROT_WRITE) ||
        (flags & (MAP_ANONYMOUS | MAP_FIXED | MAP_POPULATE)) ||
        fd < 0 || !length || syscall(SYS_fallocate, fd, NG_PAGE_REQUEST, 0, 0))
        goto ordinary;
    struct watch *w = calloc(1,sizeof(*w));
    if (!w) goto ordinary;
    w->page = getpagesize();
    w->length = length;
    w->offset = offset;
    w->file = fcntl(fd,F_DUPFD_CLOEXEC,3);
    w->uffd = syscall(SYS_userfaultfd, O_CLOEXEC | UFFD_USER_MODE_ONLY);
    uint64_t features = UFFD_FEATURE_PAGEFAULT_FLAG_WP | UFFD_FEATURE_WP_HUGETLBFS_SHMEM |
                        UFFD_FEATURE_EVENT_UNMAP | UFFD_FEATURE_WP_UNPOPULATED | UFFD_FEATURE_POISON;
    struct uffdio_api api = {.api=UFFD_API,.features=features};
    if (w->file < 0 || w->uffd < 0 || ioctl(w->uffd,UFFDIO_API,&api) ||
        (api.features & features) != features) goto fallback;
    void *base = (void *)syscall(SYS_mmap,hint,length,prot & ~PROT_WRITE,flags,fd,offset);
    if (base == MAP_FAILED) goto fallback;
    w->base = (uintptr_t)base;
    size_t rounded = (length + w->page - 1) & ~(w->page - 1);
    struct uffdio_register reg = {.range={w->base,rounded},.mode=UFFDIO_REGISTER_MODE_WP};
    struct uffdio_writeprotect wp = {.range=reg.range,.mode=UFFDIO_WRITEPROTECT_MODE_WP};
    pthread_t thread;
    if (!ioctl(w->uffd,UFFDIO_REGISTER,&reg) &&
        (reg.ioctls & (1ULL << _UFFDIO_POISON)) &&
        !ioctl(w->uffd,UFFDIO_WRITEPROTECT,&wp) &&
        !mprotect(base,rounded,prot) &&
        !pthread_create(&thread,NULL,faults,w)) {
        pthread_detach(thread);
        return base;
    }
    // An unmap event waits for a reader; no worker exists on this path.
    close(w->uffd);
    w->uffd=-1;
    munmap(base,length);
fallback:
    dispose(w);
ordinary:
    return (void *)syscall(SYS_mmap,hint,length,prot,flags,fd,offset);
}
extern __typeof(mmap) mmap64 __attribute__((alias("mmap")));
