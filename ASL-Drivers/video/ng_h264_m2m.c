/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * H.264 V4L2-to-DRM PRIME output for the optional, reduced NG FFmpeg build.
 * FFmpeg owns packet parsing and Annex B conversion. A held AVFrame keeps
 * its exported DMA-BUF. Lease queues live to the last AVFrame reference.
 */
#define _GNU_SOURCE
#include "config.h"
#include <stdatomic.h>
#include <drm_fourcc.h>
#include "libavutil/hwcontext_drm.h"
#include "libavutil/error.h"
#include "libavutil/mem.h"
#include "libavutil/time.h"
#include "avcodec.h"
#include "codec_internal.h"
#include "decode.h"
#include "m2m-queue.h"

#define NG_FRAME_PROPS 64
typedef struct NgRing {
    atomic_uint available;
    struct ng_capture stream;
    int leases;
} NgRing;
typedef struct NgFrame {
    AVDRMFrameDescriptor desc;
    AVBufferRef *ring;
    unsigned index;
} NgFrame;
typedef struct NgPacket {
    int64_t token;
    AVPacket *props;
} NgPacket;
typedef struct NgDecoder {
    struct ng_capture stream;
    AVBufferRef *ring;
    AVPacket *packet;
    NgPacket pending[NG_FRAME_PROPS];
    int64_t token;
    int draining, eof;
} NgDecoder;

static void release_ring(void *opaque, uint8_t *data)
{
    NgRing *ring = (NgRing *)data;
    /* All AVFrames and the codec have dropped their references. Acknowledge
     * any final frames that had no following receive_frame() to return them.
     * If the transport has gone away the host retires outstanding slots
     * after stopping the codec, without putting them back in service. */
    if (ring->leases) {
        unsigned mask = atomic_exchange(&ring->available, 0);
        for (unsigned i = 0; mask; ++i, mask >>= 1)
            if ((mask & 1) && ng_queue_capture(ring->stream.fd, i))
                break;
    }
    ng_capture_close(&ring->stream);
    av_free(ring);
}

static void release_frame(void *opaque, uint8_t *data)
{
    NgFrame *f = (NgFrame *)data;
    NgRing *ring = (NgRing *)f->ring->data;
    close(f->desc.objects[0].fd);
    atomic_fetch_or(&ring->available, 1U << f->index);
    av_buffer_unref(&f->ring);
    av_free(f);
}

static int receive_buffers(NgDecoder *s)
{
    NgRing *ring = (NgRing *)s->ring->data;
    unsigned mask = atomic_exchange(&ring->available, 0);
    for (unsigned i = 0; mask; ++i, mask >>= 1)
        if ((mask & 1) && ng_queue_capture(s->stream.fd, i))
            return AVERROR(errno);
    return 0;
}

static int export_frame(AVCodecContext *ctx, AVFrame *frame, const struct v4l2_buffer *capture)
{
    NgDecoder *s = ctx->priv_data;
    NgRing *ring = (NgRing *)s->ring->data;
    struct ng_frame_export lease;
    uint32_t size = s->stream.frame_size, stride = s->stream.pitch, uv = s->stream.y_size;
    const int64_t token = capture->timestamp.tv_sec * INT64_C(1000000) + capture->timestamp.tv_usec;
    NgPacket *item;
    NgFrame *f;
    AVDRMFrameDescriptor *drm;
    int ret;
    if (token < 1 || capture->index >= s->stream.count ||
        capture->bytesused != s->stream.frame_size || (capture->flags & V4L2_BUF_FLAG_ERROR))
        return AVERROR_INVALIDDATA;
    item = &s->pending[token % NG_FRAME_PROPS];
    if (!item->props || item->token != token)
        return AVERROR_INVALIDDATA;
    f = av_mallocz(sizeof(*f));
    if (!f)
        return AVERROR(ENOMEM);
    f->ring = av_buffer_ref(s->ring);
    if (!f->ring) {
        av_free(f);
        return AVERROR(ENOMEM);
    }
    f->index = capture->index;
    drm = &f->desc;
    drm->nb_objects = 1;
    if (ring->leases) {
        if (ng_export_frame(s->stream.fd, capture, &lease) < 0) {
            drm->objects[0].fd = -1;
        } else {
            size = lease.size;
            stride = lease.stride;
            uv = lease.uv_offset;
            drm->objects[0].fd = lease.fd;
            if (stride < ctx->width || uv < (uint64_t)stride * ctx->height ||
                uv + (uint64_t)stride * ((ctx->height + 1) / 2 - 1) + ctx->width > size) {
                close(lease.fd);
                drm->objects[0].fd = -1;
                errno = EIO;
            }
        }
    } else {
        drm->objects[0].fd = ng_export_capture(s->stream.fd, capture->index);
    }
    if (drm->objects[0].fd < 0) {
        ret = AVERROR(errno);
        av_buffer_unref(&f->ring);
        av_free(f);
        return ret;
    }
    drm->objects[0].size = size;
    drm->objects[0].format_modifier = DRM_FORMAT_MOD_LINEAR;
    drm->nb_layers = 1;
    drm->layers[0].format = DRM_FORMAT_NV12;
    drm->layers[0].nb_planes = 2;
    drm->layers[0].planes[0].pitch = stride;
    drm->layers[0].planes[1].pitch = stride;
    drm->layers[0].planes[1].offset = uv;
    frame->buf[0] = av_buffer_create((uint8_t *)f, sizeof(*drm), release_frame,
                                     NULL, AV_BUFFER_FLAG_READONLY);
    if (!frame->buf[0]) {
        release_frame(NULL, (uint8_t *)f);
        return AVERROR(ENOMEM);
    }
    frame->data[0] = frame->buf[0]->data;
    frame->format = AV_PIX_FMT_DRM_PRIME;
    frame->width = ctx->width;
    frame->height = ctx->height;
    ret = ff_decode_frame_props_from_pkt(ctx, frame, item->props);
    if (ret >= 0)
        ret = ff_decode_frame_props(ctx, frame);
    frame->pts = item->props->pts;
    frame->pkt_dts = item->props->dts;
    frame->duration = item->props->duration;
    if (item->props->flags & AV_PKT_FLAG_KEY)
        frame->flags |= AV_FRAME_FLAG_KEY;
    av_packet_free(&item->props);
    if (ret < 0)
        av_frame_unref(frame);
    return ret;
}

static int start_stream(AVCodecContext *ctx)
{
    NgDecoder *s = ctx->priv_data;
    NgRing *ring = av_mallocz(sizeof(*ring));
    if (!ring)
        return AVERROR(ENOMEM);
    ring->stream.fd = -1;
    s->ring = av_buffer_create((uint8_t *)ring, sizeof(*ring), release_ring, NULL, 0);
    if (!s->ring) {
        av_free(ring);
        return AVERROR(ENOMEM);
    }
    atomic_init(&ring->available, 0);
    if (ng_capture_open(&s->stream, ctx->width, ctx->height, 20)) {
        int ret = AVERROR(errno);
        av_log(ctx, AV_LOG_ERROR, "V4L2 AVC %dx%d: %s\n", ctx->width, ctx->height, av_err2str(ret));
        av_buffer_unref(&s->ring);
        return ret;
    }
    ring->stream = s->stream;
    if (!ng_enable_frame_leases(s->stream.fd)) {
        ring->leases = 1;
    } else if (errno != ENOTTY && errno != EOPNOTSUPP) {
        int ret = AVERROR(errno);
        av_buffer_unref(&s->ring);
        s->stream.fd = -1;
        return ret;
    }
    return 0;
}

static int ng_init(AVCodecContext *ctx)
{
    static const enum AVPixelFormat formats[] = { AV_PIX_FMT_DRM_PRIME, AV_PIX_FMT_NONE };
    NgDecoder *s = ctx->priv_data;
    s->stream.fd = -1;
    if (ctx->width < 16 || ctx->height < 16 || ctx->width > 4096 || ctx->height > 2304 ||
        (ctx->width | ctx->height) & 1)
        return AVERROR(EINVAL);
    ctx->sw_pix_fmt = AV_PIX_FMT_NV12;
    if (ctx->get_format && ctx->get_format(ctx, formats) != AV_PIX_FMT_DRM_PRIME)
        return AVERROR(ENOSYS);
    ctx->pix_fmt = AV_PIX_FMT_DRM_PRIME;
    s->packet = av_packet_alloc();
    return s->packet ? start_stream(ctx) : AVERROR(ENOMEM);
}

static int submit_packet(NgDecoder *s)
{
    AVPacket *p = s->packet;
    int64_t token = s->token + 1;
    NgPacket *item = &s->pending[token % NG_FRAME_PROPS];
    int ret;
    if (item->props)
        return AVERROR(ENOBUFS);
    if (p->size <= 0 || p->size > NG_M2M_MAX_PACKET)
        return AVERROR_INVALIDDATA;
    /* MediaCodec carries the token through reordering. Return the original
     * PTS/DTS, including missing, negative or repeated timestamps. */
    if (ng_submit_access_unit(s->stream.fd, p->data, p->size, token))
        return AVERROR(errno);
    item->props = av_packet_alloc();
    if (!item->props)
        return AVERROR(ENOMEM);
    ret = av_packet_copy_props(item->props, p);
    item->token = s->token = token;
    av_packet_unref(p);
    return ret;
}

static int ng_receive(AVCodecContext *ctx, AVFrame *frame)
{
    NgDecoder *s = ctx->priv_data;
    int64_t deadline = av_gettime_relative() + 2000000;
    int ret;
    if (s->eof)
        return AVERROR_EOF;
    if (!s->ring && (ret = start_stream(ctx)) < 0)
        return ret;
    for (;;) {
        struct v4l2_buffer capture;
        ret = receive_buffers(s);
        if (ret < 0)
            return ret;
        if (!ng_receive_capture(s->stream.fd, &capture)) {
            s->eof = !!(capture.flags & V4L2_BUF_FLAG_LAST);
            if (capture.bytesused)
                return export_frame(ctx, frame, &capture);
            return s->eof ? AVERROR_EOF : AVERROR_INVALIDDATA;
        }
        if (errno != EAGAIN)
            return AVERROR(errno);
        if (!s->draining) {
            if (!s->packet->size) {
                ret = ff_decode_get_packet(ctx, s->packet);
                if (ret == AVERROR_EOF)
                    s->draining = 1;
                else if (ret < 0)
                    return ret;
            }
            if (s->draining) {
                if (!ng_capture_drain(s->stream.fd))
                    continue;
                s->draining = 0;
                if (errno != EAGAIN)
                    return AVERROR(errno);
            } else {
                ret = submit_packet(s);
                if (ret >= 0)
                    continue;
                if (ret != AVERROR(EAGAIN))
                    return ret;
            }
        }
        /* EAGAIN from avcodec_receive_frame would ask for more packets.
         * Here the driver needs time, or one of the held frames returned. */
        if (av_gettime_relative() > deadline)
            return AVERROR(ETIMEDOUT);
        av_usleep(1000);
    }
}

static void ng_flush(AVCodecContext *ctx)
{
    NgDecoder *s = ctx->priv_data;
    s->stream.fd = -1;
    av_buffer_unref(&s->ring);
    if (s->packet)
        av_packet_unref(s->packet);
    for (int i = 0; i < NG_FRAME_PROPS; ++i)
        av_packet_free(&s->pending[i].props);
    s->draining = s->eof = s->token = 0;
}

static int ng_close(AVCodecContext *ctx)
{
    NgDecoder *s = ctx->priv_data;
    ng_flush(ctx);
    av_packet_free(&s->packet);
    return 0;
}

const FFCodec ff_h264_v4l2m2m_decoder = {
    .p.name = "h264_v4l2m2m",
    CODEC_LONG_NAME("NG H.264 V4L2 M2M decoder with DMA-BUF export"),
    .p.type = AVMEDIA_TYPE_VIDEO,
    .p.id = AV_CODEC_ID_H264,
    .priv_data_size = sizeof(NgDecoder),
    .init = ng_init,
    FF_CODEC_RECEIVE_FRAME_CB(ng_receive),
    .flush = ng_flush,
    .close = ng_close,
    .bsfs = "h264_mp4toannexb",
    .p.capabilities = AV_CODEC_CAP_HARDWARE | AV_CODEC_CAP_DELAY | AV_CODEC_CAP_AVOID_PROBING,
    .caps_internal = FF_CODEC_CAP_INIT_CLEANUP | FF_CODEC_CAP_SETS_FRAME_PROPS,
    .p.wrapper_name = "v4l2m2m",
    CODEC_PIXFMTS(AV_PIX_FMT_DRM_PRIME),
};
