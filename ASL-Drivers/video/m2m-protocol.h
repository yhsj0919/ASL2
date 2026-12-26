/* Private, same-machine transport for the leased V4L2 decoder. No pointers,
 * client file descriptors, filesystem operations or generic host ioctls. */
#ifndef NG_M2M_PROTOCOL_H
#define NG_M2M_PROTOCOL_H
#include <stdint.h>
#include <sys/ioctl.h>

#define NG_M2M_NAME "video-ng-dec"
#define NG_M2M_DRIVER "ng-mediacodec"
#define NG_M2M_MAGIC 0x314d324eU
#define NG_M2M_CHUNK 32768U
#define NG_M2M_MAX_PACKET (4U * 1024 * 1024)
#define NG_M2M_MAX_SLOTS 24U
#define NG_M2M_QUEUED 1U
#define NG_M2M_LAST 2U
#define NG_M2M_READY 4U

/* Single-planar H.264 access units in, contiguous NV12 out. "capture"
 * is the output queue of the decoder and never references an input device. */
enum ng_m2m_op {
    NG_CAPS = 1, NG_FORMATS, NG_GET, NG_TRY, NG_SET, NG_ALLOC,
    NG_BUFFER, NG_EXPORT, NG_START, NG_STOP, NG_QUEUE, NG_DEQUEUE,
    NG_DRAIN, NG_FRAME_MODE, NG_FRAME_EXPORT
};
/* Optional, per-open, read-only DRM frame leases. A V4L2 MMAP allocation
 * never changes its identity. Only clients explicitly choosing this queue
 * before the first input can instead request a per-generation descriptor.
 * They must keep the slot dequeued while any reader can still use the FD.
 * A lease may use a different stride from the fixed staging allocation. */
struct ng_frame_export {
    uint32_t index, sequence;
    int32_t fd;
    uint32_t stride, uv_offset, size;
};
#define NG_VIDIOC_FRAME_MODE _IOW('V', 192, uint32_t)
#define NG_VIDIOC_FRAME_EXPORT _IOWR('V', 193, struct ng_frame_export)
struct ng_m2m_io {
    uint32_t magic, op, error, capture;
    uint32_t index, count, width, height;
    uint32_t stride, size, bytes, flags;
    int64_t pts;
    uint32_t sequence, reserved;
};
#endif
