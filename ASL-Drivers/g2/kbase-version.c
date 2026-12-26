/* SPDX-License-Identifier: MIT
 * NG render provider. Report the kbase CSF ABI actually accepted by this
 * device, never a kernel DRM version, DRM major number or fabricated GPU.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdlib.h>
#include <stdio.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <unistd.h>

int ng_render_version_v1(int fd, int version[3], const char *fields[3])
{
    struct stat supplied, opened;
    struct ng_csf_version { uint16_t major, minor; } abi = {1, 21};
    struct ng_gpu_props { uint64_t buffer; uint32_t size, flags; } query = {0};
    uint32_t flags = 0;
    /* -2 delegates unrelated descriptors to the native ioctl. Once the
     * device matches, preserve actual probe errors instead of retrying. */
    int mode = fcntl(fd, F_GETFL);
    if (mode < 0 || (mode & O_PATH) || fstat(fd, &supplied) ||
        !S_ISCHR(supplied.st_mode) || stat("/dev/mali0", &opened) ||
        supplied.st_rdev != opened.st_rdev)
        return -2;

    /* The CSF handshake and SET_FLAGS change per-open state. Use a fresh
     * descriptor of the same hardware so PanVK keeps the caller's context. */
    int probe = open("/dev/mali0", O_RDWR | O_CLOEXEC | O_NOFOLLOW);
    if (probe < 0)
        return -1;
    int error = 0;
    if (fstat(probe, &opened)) error = errno;
    else if (!S_ISCHR(opened.st_mode) || supplied.st_rdev != opened.st_rdev) error = ENODEV;
    else if (ioctl(probe, _IOWR(0x80, 52, struct ng_csf_version), &abi)) error = errno;
    else if (abi.major != 1) error = EPROTONOSUPPORT;
    else if (ioctl(probe, _IOW(0x80, 1, uint32_t), &flags)) error = errno;
    else {
        int bytes = ioctl(probe, _IOW(0x80, 3, struct ng_gpu_props), &query);
        if (bytes <= 0) error = bytes < 0 ? errno : ENODEV;
    }
    close(probe);
    if (error) {
        errno = error;
        return -1;
    }
    if (getenv("NG_KBASE_LOG"))
        fprintf(stderr, "NG kbase CSF ABI %u.%u verified\n", abi.major, abi.minor);
    version[0] = abi.major;
    version[1] = abi.minor;
    version[2] = 0;
    fields[0] = "kbase";
    fields[1] = "0";
    fields[2] = "Arm Mali CSF ABI";
    return 0;
}
