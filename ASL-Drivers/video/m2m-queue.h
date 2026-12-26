/* Shared by the ARM64 guest client and its standalone acceptance test.
 * The only way to get a frame is through the application's own open/ioctl.
 * No IPC outside the descriptor the guest or its broker has just opened. */
#ifndef NG_V4L2_CAPTURE_H
#define NG_V4L2_CAPTURE_H
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>
#include <linux/videodev2.h>
#include "m2m-protocol.h"

#define NG_OUTPUT V4L2_BUF_TYPE_VIDEO_OUTPUT
#define NG_CAPTURE V4L2_BUF_TYPE_VIDEO_CAPTURE
struct ng_capture {
    int fd;
    uint32_t count, pitch, y_size, frame_size;
};

static int ng_queue_capture(int fd, uint32_t slot)
{
    struct v4l2_buffer q = { .type = NG_CAPTURE, .index = slot,
                            .memory = V4L2_MEMORY_MMAP };
    return ioctl(fd, VIDIOC_QBUF, &q);
}

static int ng_export_capture(int fd, uint32_t slot)
{
    struct v4l2_exportbuffer exp = { .type = NG_CAPTURE, .index = slot,
                                     .flags = O_CLOEXEC | O_RDWR, .fd = -1 };
    if (ioctl(fd, VIDIOC_EXPBUF, &exp) < 0)
        return -1;
    return exp.fd;
}

static inline int ng_enable_frame_leases(int fd)
{
    uint32_t enable = 1;
    return ioctl(fd, NG_VIDIOC_FRAME_MODE, &enable);
}

static inline int ng_export_frame(int fd, const struct v4l2_buffer *b,
                                  struct ng_frame_export *frame)
{
    *frame = (struct ng_frame_export){ .index = b->index, .sequence = b->sequence, .fd = -1 };
    return ioctl(fd, NG_VIDIOC_FRAME_EXPORT, frame);
}

static int ng_receive_capture(int fd, struct v4l2_buffer *result)
{
    *result = (struct v4l2_buffer){ .type = NG_CAPTURE, .memory = V4L2_MEMORY_MMAP };
    return ioctl(fd, VIDIOC_DQBUF, result);
}

static int ng_submit_access_unit(int fd, const uint8_t *p, uint32_t length, int64_t us)
{
    struct v4l2_buffer input = {
        .type = NG_OUTPUT, .memory = V4L2_MEMORY_USERPTR,
        .m.userptr = (unsigned long)p, .bytesused = length, .length = length,
        .timestamp = { .tv_sec = us / 1000000, .tv_usec = us % 1000000 }
    };
    if (ioctl(fd, VIDIOC_QBUF, &input) < 0)
        return -1;
    if (ioctl(fd, VIDIOC_DQBUF, &input) < 0 || input.index || input.bytesused != length) {
        /* Once accepted, input must never be submitted a second time. */
        errno = EIO;
        return -1;
    }
    return 0;
}

static int ng_capture_drain(int fd)
{
    struct v4l2_decoder_cmd cmd = { .cmd = V4L2_DEC_CMD_STOP };
    return ioctl(fd, VIDIOC_DECODER_CMD, &cmd);
}

static void ng_capture_close(struct ng_capture *s)
{
    if (s->fd >= 0) {
        int capture = NG_CAPTURE, output = NG_OUTPUT;
        ioctl(s->fd, VIDIOC_STREAMOFF, &capture);
        ioctl(s->fd, VIDIOC_STREAMOFF, &output);
        close(s->fd);
        s->fd = -1;
    }
}

static int ng_capture_open(struct ng_capture *s, uint32_t width, uint32_t height, unsigned count)
{
    struct v4l2_capability cap = {0};
    struct v4l2_format fmt = { .type = NG_OUTPUT };
    struct v4l2_requestbuffers input = { .type = NG_OUTPUT, .count = 1,
                                          .memory = V4L2_MEMORY_USERPTR };
    struct v4l2_requestbuffers frames = { .type = NG_CAPTURE, .count = count,
                                         .memory = V4L2_MEMORY_MMAP };
    int capture = NG_CAPTURE, output = NG_OUTPUT, saved;
    s->fd = open("/dev/" NG_M2M_NAME, O_RDWR | O_CLOEXEC | O_NONBLOCK);
    if (s->fd < 0)
        return -1;
    if (ioctl(s->fd, VIDIOC_QUERYCAP, &cap))
        goto error;
    if (memcmp(cap.driver, NG_M2M_DRIVER, sizeof(NG_M2M_DRIVER)) ||
        !(cap.device_caps & V4L2_CAP_VIDEO_M2M) || !(cap.device_caps & V4L2_CAP_STREAMING)) {
        errno = ENODEV;
        goto error;
    }
    fmt.fmt.pix.width = width;
    fmt.fmt.pix.height = height;
    fmt.fmt.pix.pixelformat = V4L2_PIX_FMT_H264;
    fmt.fmt.pix.sizeimage = NG_M2M_MAX_PACKET;
    if (ioctl(s->fd, VIDIOC_S_FMT, &fmt))
        goto error;
    fmt.type = NG_CAPTURE;
    fmt.fmt.pix.pixelformat = V4L2_PIX_FMT_NV12;
    if (ioctl(s->fd, VIDIOC_S_FMT, &fmt))
        goto error;
    s->pitch = fmt.fmt.pix.bytesperline;
    s->frame_size = fmt.fmt.pix.sizeimage;
    s->y_size = s->frame_size / 3 * 2;
    if (fmt.fmt.pix.width != width || fmt.fmt.pix.height != height ||
        fmt.fmt.pix.pixelformat != V4L2_PIX_FMT_NV12 || !s->pitch ||
        s->pitch < width || s->y_size % s->pitch || s->y_size / s->pitch < height) {
        errno = EINVAL;
        goto error;
    }
    if (ioctl(s->fd, VIDIOC_REQBUFS, &input) || ioctl(s->fd, VIDIOC_REQBUFS, &frames))
        goto error;
    if (!input.count || frames.count < 4 || frames.count > NG_M2M_MAX_SLOTS) {
        errno = ENOBUFS;
        goto error;
    }
    s->count = frames.count;
    for (unsigned i = 0; i < frames.count; i++)
        if (ng_queue_capture(s->fd, i))
            goto error;
    if (ioctl(s->fd, VIDIOC_STREAMON, &output) || ioctl(s->fd, VIDIOC_STREAMON, &capture))
        goto error;
    return 0;
error:
    saved = errno;
    ng_capture_close(s);
    errno = saved;
    return -1;
}
#endif
