/* SPDX-License-Identifier: MIT
 * Turnip's guest render node is KGSL. An application querying DRM_VERSION
 * on that fd needs the device driver's own ABI, not the version of msm_drm
 * (a separate display device), Android, the Vulkan ICD or a guessed GPU.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <unistd.h>

#define KGSL_NODE "/dev/kgsl-3d0"

/* LP64 layout checked against Mesa src/freedreno/vulkan/msm_kgsl.h
 * and Android's exported linux/msm_kgsl.h. Keep Android and guest glibc
 * on the same read-only query ABI without depending on vendor headers.
 */
enum { KGSL_PROP_DEVICE_INFO = 0x1, KGSL_PROP_VERSION = 0x8 };
struct kgsl_device_getproperty {
    unsigned int type;
    void *value;
    size_t sizebytes;
};
struct kgsl_version {
    unsigned int drv_major, drv_minor, dev_major, dev_minor;
};
struct kgsl_devinfo {
    unsigned int device_id, chip_id, mmu_enabled;
    unsigned long gmem_gpubaseaddr;
    unsigned int gpu_id;
    size_t gmem_sizebytes;
};
#define IOCTL_KGSL_DEVICE_GETPROPERTY _IOWR(0x09, 0x02, struct kgsl_device_getproperty)
_Static_assert(sizeof(struct kgsl_device_getproperty) == 24 &&
               offsetof(struct kgsl_device_getproperty, value) == 8 &&
               offsetof(struct kgsl_device_getproperty, sizebytes) == 16, "KGSL query ABI");
_Static_assert(sizeof(struct kgsl_version) == 16 && sizeof(struct kgsl_devinfo) == 40 &&
               offsetof(struct kgsl_devinfo, chip_id) == 4 &&
               offsetof(struct kgsl_devinfo, gmem_sizebytes) == 32, "KGSL property ABI");

static int kgsl_get(int fd, unsigned int type, void *value, size_t size)
{
    struct kgsl_device_getproperty q = {.type = type, .value = value, .sizebytes = size};
    int rc;
    do {
        rc = ioctl(fd, IOCTL_KGSL_DEVICE_GETPROPERTY, &q);
    } while (rc < 0 && errno == EINTR);
    if (rc < 0) return -1;
    if (rc || q.sizebytes != size) { errno = EPROTO; return -1; }
    return 0;
}

int ng_render_version_v1(int fd, int version[3], const char *fields[3])
{
    struct stat supplied, device;
    int mode = fcntl(fd, F_GETFL);
    if (mode < 0 || (mode & O_PATH) || fstat(fd, &supplied) || !S_ISCHR(supplied.st_mode) ||
        stat(KGSL_NODE, &device) || !S_ISCHR(device.st_mode) ||
        supplied.st_rdev != device.st_rdev)
        return -2; /* Unrelated descriptors retain their native ioctl. */

    /* Pin the caller's open file description across both queries and check
     * the duplicate again in case another thread closed and reused the fd. */
    int probe = fcntl(fd, F_DUPFD_CLOEXEC, 0);
    if (probe < 0) return -1;
    struct kgsl_version abi = {0};
    struct kgsl_devinfo gpu = {0};
    int error = 0;
    if (fstat(probe, &supplied)) error = errno;
    else if (!S_ISCHR(supplied.st_mode) || supplied.st_rdev != device.st_rdev) error = ENODEV;
    else if (kgsl_get(probe, KGSL_PROP_VERSION, &abi, sizeof(abi)) ||
             kgsl_get(probe, KGSL_PROP_DEVICE_INFO, &gpu, sizeof(gpu))) error = errno;
    else if (!(abi.drv_major | abi.drv_minor) || !gpu.chip_id) error = ENODATA;
    else if (abi.drv_major > INT_MAX || abi.drv_minor > INT_MAX) error = EOVERFLOW;
    close(probe);
    if (error) { errno = error; return -1; }

    /* NG copies the strings after return. A global buffer races on concurrent
     * DRM_VERSION calls. KGSL publishes neither a patch level nor a date. */
    static _Thread_local char description[112];
    int n = snprintf(description, sizeof(description),
                     "Qualcomm Adreno KGSL chip_id=0x%08x device=%u ABI=%u.%u",
                     gpu.chip_id, gpu.device_id, abi.dev_major, abi.dev_minor);
    if (n < 0 || (size_t)n >= sizeof(description)) { errno = EOVERFLOW; return -1; }
    version[0] = (int)abi.drv_major;
    version[1] = (int)abi.drv_minor;
    version[2] = 0;
    fields[0] = "kgsl";
    fields[1] = "";
    fields[2] = description;
    if (getenv("NG_KGSL_LOG"))
        fprintf(stderr, "NG kgsl driver ABI %u.%u verified, %s\n",
                abi.drv_major, abi.drv_minor, description);
    return 0;
}

#ifdef NG_KGSL_QA
int main(void)
{
    int version[3] = {0};
    const char *fields[3] = {0};
    int other = open("/dev/null", O_RDONLY | O_CLOEXEC);
    if (other < 0) { perror("/dev/null"); return 1; }
    int native = ng_render_version_v1(other, version, fields);
    close(other);
    if (native != -2 || ng_render_version_v1(-1, version, fields) != -2) {
        fprintf(stderr, "unrelated descriptor handled as KGSL\n");
        return 1;
    }
    int fd = open(KGSL_NODE, O_RDWR | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) { perror(KGSL_NODE); return 1; }
    int result = ng_render_version_v1(fd, version, fields);
    int error = errno;
    close(fd);
    if (result) {
        fprintf(stderr, "KGSL query rc=%d: %s\n", result,
                result == -2 ? "device identity mismatch" : strerror(error));
        return 1;
    }
    printf("%s driver=%d.%d %s unrelated=delegated\n",
           fields[0], version[0], version[1], fields[2]);
    return 0;
}
#endif
