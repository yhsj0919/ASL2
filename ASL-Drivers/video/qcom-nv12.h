// QCOM gralloc 的 YCbCr_420_SP_VENUS。Mapper 4 上 lockPlanes 有时只返回
// 一个原始平面，native_handle 同时包含像素和元数据，不能直接选 fd[0]。
// 这里只接受有公开布局定义的非压缩格式。参见 README 中的格式与对齐来源。
#pragma once
#include <cerrno>
#include <sys/sysmacros.h>

struct NgNv12Identity {
    uint64_t id;
    dev_t dev;
    ino_t inode;
};

static bool ng_venus_layout(uint32_t width, uint32_t height, const AHardwareBuffer_Desc &d,
                            LinearYuvLayout &layout) {
    constexpr uint32_t nv12Venus = 0x7fa30c04;
    if (d.format != nv12Venus || !width || !height || width > 8192 || height > 8192 ||
        ((width | height | d.width | d.height) & 1) || d.layers != 1 ||
        d.width < width || d.width > ((width + 15) & ~15u) ||
        d.height < height || d.height > ((height + 15) & ~15u) ||
        (d.usage & AHARDWAREBUFFER_USAGE_PROTECTED_CONTENT) ||
        !(d.usage & AHARDWAREBUFFER_USAGE_CPU_READ_MASK) ||
        !(d.usage & AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE)) return false;
    // AVC 的末尾宏块可能在 crop 外，例如 854x480 分配 864x480，
    // 1920x1080 分配 1920x1088。先核对覆盖范围，再用分配尺寸算布局。
    const uint32_t pitch = (d.width + 127) & ~127u;
    const uint32_t rows = (d.height + 31) & ~31u;
    const uint32_t uv_rows = (d.height / 2 + 15) & ~15u;
    if (d.stride != pitch) return false;
    layout = {pitch, pitch * rows, pitch * (rows + uv_rows)};
    return true;
}

// 对新分配只查一次本进程地址映射。绝不把地址或文件名传给客体。
// 映射必须从像素文件零偏移开始，且覆盖两个平面。后续帧仍须复核
// AHB 唯一编号、缓冲尺寸、fd 身份和布局，不能只缓存可重用的 fd 数字。
static bool ng_mapped_pixels(const void *data, size_t required, NgNv12Identity &key) {
    FILE *maps = fopen("/proc/self/maps", "re");
    if (!maps) return false;
    const uintptr_t where = reinterpret_cast<uintptr_t>(data) & UINT64_C(0x00ffffffffffffff);
    char *line = nullptr;
    size_t len = 0;
    bool ok = false;
    while (getline(&line, &len, maps) > 0) {
        unsigned long start, end, offset, inode;
        unsigned hi, lo;
        char mode[5];
        if (sscanf(line, "%lx-%lx %4s %lx %x:%x %lu", &start, &end, mode,
                   &offset, &hi, &lo, &inode) != 7 || start != where) continue;
        if (!offset && inode && mode[0] == 'r' && mode[3] == 's' &&
            end > start && required <= end - start) {
            key.dev = makedev(hi, lo);
            key.inode = inode;
            ok = true;
        }
        break;
    }
    free(line);
    fclose(maps);
    return ok;
}

struct NgNv12Planes {
    NgNv12Identity known[32]{};
    unsigned next = 0;

    // AImageReader 已完成生产者的 acquire 等待。只读锁仅用于确认文件
    // 身份，不读取或复制像素，同步解锁完成后才允许对外借出。
    int resolve(AHardwareBuffer *buffer, uint32_t width, uint32_t height,
                LinearYuvLayout &layout) {
        AHardwareBuffer_Desc desc{};
        AHardwareBuffer_describe(buffer, &desc);
        using Handle = buffer_handle_t (*)(const AHardwareBuffer *);
        static const auto handle_of = reinterpret_cast<Handle>(
            dlsym(RTLD_DEFAULT, "AHardwareBuffer_getNativeHandle"));
        if (!handle_of || !ng_venus_layout(width, height, desc, layout)) return -1;
        auto handle = handle_of(buffer);
        if (!handle || handle->numFds < 1 || handle->numFds > 16) return -1;
        NgNv12Identity key{};
        if (AHardwareBuffer_getId(buffer, &key.id) || !key.id) return -1;
        for (const auto &e : known) if (e.id == key.id) { key = e; break; }
        const bool hit = key.inode != 0;
        if (!hit) {
            AHardwareBuffer_Planes planes{};
            if (AHardwareBuffer_lockPlanes(buffer, AHARDWAREBUFFER_USAGE_CPU_READ_RARELY,
                                           -1, nullptr, &planes)) return -1;
            const auto &y = planes.planes[0];
            bool good = planes.planeCount == 1 && y.rowStride == layout.stride && y.data &&
                        ng_mapped_pixels(y.data, layout.size, key);
            if (AHardwareBuffer_unlock(buffer, nullptr)) return -EIO;
            if (!good) return -1;
        }
        int result = -1;
        for (int i = 0; i < handle->numFds; ++i) {
            int fd = handle->data[i];
            struct stat st{};
            if (fstat(fd, &st) || st.st_dev != key.dev || st.st_ino != key.inode) continue;
            if (result >= 0 || st.st_size < layout.size || uint64_t(st.st_size) > UINT32_MAX)
                return -1;
            result = fd;
            layout.size = static_cast<uint32_t>(st.st_size);
        }
        if (result < 0) return -1;
        if (!hit) {
            dma_buf_export_sync_file sync{DMA_BUF_SYNC_READ, -1};
            if (ioctl(result, DMA_BUF_IOCTL_EXPORT_SYNC_FILE, &sync) || sync.fd < 0) return -1;
            close(sync.fd);
            known[next++ % 32] = key;
        }
        return result;
    }
};

// 固定目标只能写原来的文件。若生产者给出标准 YUV_420_888 三平面而非
// VENUS，逐平面检查最后一个可访问像素，允许 I420、NV12 和 NV21。
// 只用于复制，绝不从三个地址相邻推断它们共用某一个 DMA-BUF。
struct NgYuvRead {
    const uint8_t *plane[3]{};
    uint32_t pitch[3]{}, step[3]{};

    bool open(AImage *image, uint32_t width, uint32_t height) {
        int32_t count = 0, format = 0;
        if (AImage_getFormat(image, &format) || format != AIMAGE_FORMAT_YUV_420_888 ||
            AImage_getNumberOfPlanes(image, &count) || count != 3) return false;
        for (int i = 0; i < 3; ++i) {
            uint8_t *data = nullptr;
            int length = 0;
            int32_t row = 0, pixel = 0;
            if (AImage_getPlaneData(image, i, &data, &length) || !data || length <= 0 ||
                AImage_getPlaneRowStride(image, i, &row) || row <= 0 ||
                AImage_getPlanePixelStride(image, i, &pixel) ||
                (pixel != 1 && !(i && pixel == 2))) return false;
            const unsigned w = i ? width / 2 : width, h = i ? height / 2 : height;
            const uint64_t last = uint64_t(w - 1) * pixel + 1;
            if (last > uint32_t(row) || uint64_t(h - 1) * row + last > uint32_t(length))
                return false;
            plane[i] = data;
            pitch[i] = row;
            step[i] = pixel;
        }
        return true;
    }

    void write(uint8_t *dest, uint32_t stride, uint32_t rows, uint32_t w, uint32_t h) const {
        auto copy = [&](const uint8_t *src, uint32_t sourcePitch, uint8_t *out, unsigned n) {
            if (w == stride && w == sourcePitch) memcpy(out, src, size_t(w) * n);
            else for (unsigned y = 0; y < n; ++y)
                memcpy(out + size_t(y) * stride, src + size_t(y) * sourcePitch, w);
        };
        copy(plane[0], pitch[0], dest, h);
        auto *uv = dest + size_t(stride) * rows;
        if (!plane[2]) {
            copy(plane[1], pitch[1], uv, h / 2);
            return;
        }
        for (unsigned y = 0; y < h / 2; ++y) {
            const auto *u = plane[1] + size_t(y) * pitch[1];
            const auto *v = plane[2] + size_t(y) * pitch[2];
            for (unsigned x = 0; x < w / 2; ++x) {
                uv[x * 2] = u[x * step[1]];
                uv[x * 2 + 1] = v[x * step[2]];
            }
            uv += stride;
        }
    }
};
