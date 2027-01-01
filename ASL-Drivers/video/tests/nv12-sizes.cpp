// SPDX-License-Identifier: MIT
// 独立 QA：生成一帧 Y=92 Cb=64 Cr=196 的 AVC，逐尺寸核对真实解码缓冲。
// 仅访问本进程合成的纯色图。生产 resolve 拒绝时只报告描述符，绝不猜布局。
// NDK aarch64-linux-android35-clang++ -std=c++20 -static-libstdc++ nv12-sizes.cpp
//     -lmediandk -landroid -ldl -o qa-sizes
#include <android/hardware_buffer.h>
#include <media/NdkImageReader.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>
#include <linux/dma-buf.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <poll.h>
#include <dlfcn.h>
#include <unistd.h>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <vector>
#include "../../../ASL-Runtime-NG/archive/ASL2/dependencies/media-codec/experiments/p010-gralloc/cutils/native_handle.h"

struct LinearYuvLayout { uint32_t stride, uv_offset, size; };
#include "../qcom-nv12.h"

namespace {
constexpr char mime[] = "video/avc";
constexpr int Y = 92, U = 64, V = 196;
constexpr uint64_t cpu = AHARDWAREBUFFER_USAGE_CPU_READ_RARELY;
constexpr uint64_t usage = cpu | AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE;
using Bytes = std::vector<uint8_t>;

struct Stage {
    AMediaCodec *codec{};
    AImageReader *reader{};
    AImage *image{};
    bool started{};
    ~Stage() {
        if (image) AImage_delete(image);
        if (started) AMediaCodec_stop(codec);
        if (codec) AMediaCodec_delete(codec);
        if (reader) AImageReader_delete(reader);
    }

    bool start(int w, int h, bool encode) {
        ANativeWindow *window{};
        if (!encode && (AImageReader_newWithUsage(w, h, AIMAGE_FORMAT_YUV_420_888,
                usage, 13, &reader) || AImageReader_getWindow(reader, &window))) return false;
        codec = encode ? AMediaCodec_createEncoderByType(mime) : AMediaCodec_createDecoderByType(mime);
        if (!codec) return false;
        AMediaFormat *f = AMediaFormat_new();
        if (!f) return false;
        AMediaFormat_setString(f, "mime", mime);
        AMediaFormat_setInt32(f, "width", w);
        AMediaFormat_setInt32(f, "height", h);
        AMediaFormat_setInt32(f, "color-format", 21);
        if (encode) {
            AMediaFormat_setInt32(f, "bitrate", w*h*4);
            AMediaFormat_setInt32(f, "frame-rate", 30);
            AMediaFormat_setInt32(f, "i-frame-interval", 1);
        }
        auto rc = AMediaCodec_configure(codec, f, window, nullptr,
                                       encode ? AMEDIACODEC_CONFIGURE_FLAG_ENCODE : 0);
        AMediaFormat_delete(f);
        if (!rc) rc = AMediaCodec_start(codec);
        if (rc) { printf("start_error=%d\n", rc); return false; }
        started = true;
        char *name{};
        if (!AMediaCodec_getName(codec, &name) && name) {
            printf("%s=%s\n", encode ? "encoder" : "decoder", name);
            AMediaCodec_releaseName(codec, name);
        }
        return true;
    }

    bool queue(int w, int h, const Bytes *avc) {
        ssize_t i = AMediaCodec_dequeueInputBuffer(codec, 2000000);
        if (i < 0) return false;
        size_t capacity{}, size{};
        uint8_t *p = AMediaCodec_getInputBuffer(codec, i, &capacity);
        if (!p) return false;
        if (avc) {
            size = avc->size();
            if (size > capacity || !size) return false;
            memcpy(p, avc->data(), size);
        } else {
            int32_t stride = 0, rows = 0;
            if (auto f = AMediaCodec_getInputFormat(codec)) {
                AMediaFormat_getInt32(f, "stride", &stride);
                AMediaFormat_getInt32(f, "slice-height", &rows);
                AMediaFormat_delete(f);
            }
            if (!stride) stride = w;
            if (!rows) rows = h;
            printf("input_pitch=%d rows=%d capacity=%zu\n", stride, rows, capacity);
            if (stride < w || rows < h || ((stride | rows) & 1)) return false;
            size_t luma = size_t(stride)*rows;
            size = luma + luma/2;
            if (size > capacity) return false;
            memset(p, Y, luma);
            for (size_t j = luma; j < size; j += 2) { p[j] = U; p[j+1] = V; }
        }
        return !AMediaCodec_queueInputBuffer(codec, i, 0, size, 33333,
                                             AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM);
    }

    bool drain(Bytes *avc) {
        for (int tries = 0; tries < 50; ++tries) {
            AMediaCodecBufferInfo info{};
            ssize_t i = AMediaCodec_dequeueOutputBuffer(codec, &info, 100000);
            if (i == AMEDIACODEC_INFO_TRY_AGAIN_LATER || i == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED ||
                i == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) continue;
            if (i < 0) return false;
            const bool payload = info.size > 0 && !(info.flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG);
            if (avc && info.size > 0) {
                size_t n{};
                auto data = AMediaCodec_getOutputBuffer(codec, i, &n);
                if (!data || info.offset < 0 || size_t(info.offset) > n ||
                    size_t(info.size) > n - info.offset) return false;
                avc->insert(avc->end(), data + info.offset, data + info.offset + info.size);
            }
            if (AMediaCodec_releaseOutputBuffer(codec, i, !avc && payload)) return false;
            if (payload) return true;
            if (info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) return false;
        }
        return false;
    }

    bool sample(int w, int h) {
        // 同步 acquire 等待生产者。resolve 后再次等待读栅栏，再锁定同一文件取样。
        for (int i = 0; i < 2000 && !image; ++i) {
            auto rc = AImageReader_acquireNextImage(reader, &image);
            if (rc == AMEDIA_IMGREADER_NO_BUFFER_AVAILABLE) usleep(1000);
            else if (rc) return false;
        }
        AImageCropRect crop{};
        AHardwareBuffer *buffer{};
        if (!image || AImage_getCropRect(image, &crop) || AImage_getHardwareBuffer(image, &buffer) ||
            !buffer) return false;
        AHardwareBuffer_Desc d{};
        AHardwareBuffer_describe(buffer, &d);
        NgNv12Planes resolver{};
        LinearYuvLayout layout{};
        int fd = resolver.resolve(buffer, w, h, layout);
        printf("crop=%d,%d-%d,%d desc=%ux%u format=%#x usage=%#llx stride=%u resolve=%d pitch=%u uv=%u size=%u\n",
               crop.left, crop.top, crop.right, crop.bottom, d.width, d.height, d.format,
               (unsigned long long)d.usage, d.stride, fd, layout.stride, layout.uv_offset, layout.size);
        if (fd < 0 || crop.left || crop.top || crop.right != w || crop.bottom != h) return false;
        dma_buf_export_sync_file sync{DMA_BUF_SYNC_READ, -1};
        if (ioctl(fd, DMA_BUF_IOCTL_EXPORT_SYNC_FILE, &sync) || sync.fd < 0) return false;
        pollfd p{sync.fd, POLLIN, 0};
        bool ready = poll(&p, 1, 2000) == 1 && p.revents == POLLIN;
        close(sync.fd);
        if (!ready) return false;
        AHardwareBuffer_Planes planes{};
        if (AHardwareBuffer_lockPlanes(buffer, cpu, -1, nullptr, &planes)) return false;
        auto ptr = static_cast<const uint8_t *>(planes.planes[0].data);
        NgNv12Identity key{};
        struct stat st{};
        const size_t end = layout.uv_offset + size_t(h/2-1)*layout.stride + w;
        bool ok = planes.planeCount == 1 && ptr && end <= layout.size &&
                  ng_mapped_pixels(ptr, end, key) && !fstat(fd, &st) &&
                  key.dev == st.st_dev && key.inode == st.st_ino;
        if (ok) {
            for (int i : {0, 1, 2}) {
                int x = ((w-2)*i/2) & ~1, y = ((h-2)*i/2) & ~1;
                int luma = ptr[y*layout.stride+x];
                auto uv = ptr + layout.uv_offset + y/2*layout.stride+x;
                printf("sample[%d,%d]=%d,%u,%u\n", x, y, luma, uv[0], uv[1]);
                if (abs(luma-Y)>10 || abs(uv[0]-U)>10 || abs(uv[1]-V)>10) ok = false;
            }
        }
        return !AHardwareBuffer_unlock(buffer, nullptr) && ok;
    }
};

bool run(int w, int h) {
    Bytes avc;
    {
        Stage enc;
        if (!enc.start(w,h,true) || !enc.queue(w,h,nullptr) || !enc.drain(&avc)) return false;
    }
    printf("avc_bytes=%zu\n", avc.size());
    Stage dec;
    return dec.start(w,h,false) && dec.queue(w,h,&avc) && dec.drain(nullptr) && dec.sample(w,h);
}

bool guards() {
    AHardwareBuffer_Desc d{};
    d.width = 1920;
    d.height = 1088;
    d.layers = 1;
    d.usage = usage;
    d.stride = 1920;
    d.format = 0x7fa30c04;
    LinearYuvLayout l{};
    if (!ng_venus_layout(1920, 1080, d, l) || l.uv_offset != 2088960 ||
        ng_venus_layout(1920, 1072, d, l) || ng_venus_layout(1920, 1081, d, l) ||
        ng_venus_layout(1922, 1080, d, l)) return false;
    d.format = 0x7fa30c06;
    if (ng_venus_layout(1920, 1080, d, l)) return false;
    d.format = 0x7fa30c04;
    d.usage |= AHARDWAREBUFFER_USAGE_PROTECTED_CONTENT;
    if (ng_venus_layout(1920, 1080, d, l)) return false;
    d.usage = usage;
    d.stride = 1918;
    if (ng_venus_layout(1920, 1080, d, l)) return false;

    // 目标留有行尾和底部 padding，同样的 Y、U、V 应写成相同的 NV12。
    uint8_t y[] = {1,2,3,4,0,5,6,7,8,0}, u[] = {9,11}, v[] = {10,12};
    uint8_t uv[] = {9,10,11,12}, vu[] = {10,9,12,11};
    const NgYuvRead inputs[] = {
        {{y,u,v}, {5,2,2}, {1,1,1}}, {{y,vu+1,vu}, {5,4,4}, {1,2,2}},
        {{y,uv,nullptr}, {5,4,0}, {1,2,0}}
    };
    for (auto &view : inputs) {
        uint8_t target[36]{};
        view.write(target, 6, 4, 4, 2);
        if (memcmp(target, y, 4) || memcmp(target+6, y+5, 4) ||
            memcmp(target+24, uv, 4) || target[4] || target[12] || target[28]) return false;
    }
    return true;
}
} // namespace

int main() {
    setvbuf(stdout, nullptr, _IONBF, 0);
    if (!guards()) return 5;
    puts("layout_guards=ok padding_and_chroma=ok");
    int failures = 0;
    const int sizes[][2] = {{1280,720}, {1920,1080}, {854,480}, {3840,2160}};
    for (auto [w,h] : sizes) {
        printf("case=%dx%d\n",w,h);
        bool ok = run(w,h);
        printf("case=%dx%d pass=%d\n",w,h,ok);
        if (!ok) ++failures;
    }
    return failures;
}
