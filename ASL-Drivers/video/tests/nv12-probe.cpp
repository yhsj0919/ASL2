// qa-nv12 ng-avc-packets [private|rare|often|rare-gpu|often-gpu|all] [semi|flex|auto]
// 只测解码器能否交出可验证的线性 NV12。没有 GPU 消费者，不读写像素、
// 不发布租约，不把布局通过等同于 GPU 可采样、可直出或显示零拷贝。
#include <android/hardware_buffer.h>
#include <media/NdkImageReader.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>
#include <linux/dma-buf.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <dirent.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <poll.h>
#include <unistd.h>
#include <cerrno>
#include <climits>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <memory>
#include <string>
#include "experiments/p010-gralloc/IMapper.h"
#include "../m2m-protocol.h"

namespace {
// 构建时原样取自归档 venc_server.cpp，许可见 ../DroidDeck-LICENSE。
#include "nv12-layout.inc"
using Clock = std::chrono::steady_clock;
constexpr int width = 1280, height = 720, frames = 16;
constexpr uint64_t sampled = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE;
constexpr uint64_t rare = AHARDWAREBUFFER_USAGE_CPU_READ_RARELY;
constexpr uint64_t often = AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN;
struct Mode { const char *name; int format; uint64_t usage; };
constexpr Mode modes[] = {
    {"private", AIMAGE_FORMAT_PRIVATE, sampled},
    {"rare", AIMAGE_FORMAT_YUV_420_888, rare},
    {"often", AIMAGE_FORMAT_YUV_420_888, often},
    {"rare-gpu", AIMAGE_FORMAT_YUV_420_888, rare | sampled},
    {"often-gpu", AIMAGE_FORMAT_YUV_420_888, often | sampled},
};

bool wait_fence(int fd) {
    pollfd p{fd, POLLIN, 0};
    int ready;
    do { ready = poll(&p, 1, 2000); } while (ready < 0 && errno == EINTR);
    return ready == 1 && p.revents == POLLIN;
}

// 诊断只输出公开的布局字段。厂商私有格式或无法读取的字段不能猜作 NV12。
buffer_handle_t native_handle(AHardwareBuffer *buffer) {
    using Handle = buffer_handle_t (*)(const AHardwareBuffer *);
    static const auto get = reinterpret_cast<Handle>(dlsym(RTLD_DEFAULT, "AHardwareBuffer_getNativeHandle"));
    return get ? get(buffer) : nullptr;
}

void describe(AHardwareBuffer *buffer) {
    AHardwareBuffer_Desc d{};
    AHardwareBuffer_describe(buffer, &d);
    auto handle = native_handle(buffer);
    static auto mapper = load_graphics_mapper();
    printf("ahb=%ux%u format=0x%x stride=%u usage=0x%llx fds=%d mapper_v5=%d\n",
           d.width, d.height, d.format, d.stride, (unsigned long long)d.usage,
           handle ? handle->numFds : -1, mapper != nullptr);
    if (!mapper || !handle) return;
    uint8_t storage[1024];
    MetadataReader r{};
    for (int kind : {7, 8, 10, 15}) {
        uint64_t value = 0;
        const size_t bytes = kind == 7 ? 4 : 8;
        const char *key = kind == 7 ? "fourcc" : kind == 8 ? "modifier" :
                          kind == 10 ? "allocation" : "planes";
        if (read_mapper_metadata(*mapper, handle, kind, storage, sizeof(storage), r) &&
            r.read(&value, bytes) && (kind == 15 || !r.length))
            printf("%s=0x%llx ", key, (unsigned long long)value);
        else printf("%s=unknown ", key);
    }
    PlaneMetadata m{};
    printf("linear_nv12_planes=%d\n", read_linear_planes(mapper, handle, width, height, false, m));
}

struct Plane {
    uintptr_t address{};
    int row{}, pixel{}, length{};
    uint64_t span{}, offset{};
    dev_t dev{};
    ino_t inode{};
};

// 只接受共享文件映射。用实际映射起点与文件偏移换算每个平面的绝对位置。
// 两个 fd 常分别指向像素和附加元数据，不能用 fd 顺序或总数判断。
template<size_t N>
bool file_offsets(Plane (&planes)[N]) {
    FILE *maps = fopen("/proc/self/maps", "re");
    if (!maps) return false;
    char *line = nullptr;
    size_t capacity = 0;
    while (getline(&line, &capacity, maps) > 0) {
        unsigned long start, end, offset, inode;
        unsigned hi, lo;
        char perm[5];
        if (sscanf(line, "%lx-%lx %4s %lx %x:%x %lu",
                   &start, &end, perm, &offset, &hi, &lo, &inode) != 7 ||
            perm[0] != 'r' || perm[3] != 's' || !inode) continue;
        for (auto &p : planes) {
            if (p.address < start || p.address >= end || p.span > end - p.address ||
                p.address - start > UINT64_MAX - offset) continue;
            p.offset = offset + (p.address - start);
            p.dev = makedev(hi, lo);
            p.inode = inode;
        }
    }
    free(line);
    fclose(maps);
    for (const auto &p : planes)
        if (!p.inode || p.inode != planes[0].inode || p.dev != planes[0].dev) return false;
    return true;
}

int match_fd(AHardwareBuffer *buffer, const Plane &y, bool log, uint32_t &size) {
    auto handle = native_handle(buffer);
    if (!y.inode || !handle || handle->numFds < 1 || handle->numFds > 16) return -1;
    int fd = -1;
    for (int i = 0; i < handle->numFds; ++i) {
        struct stat st{};
        if (fstat(handle->data[i], &st)) continue;
        bool matches = st.st_dev == y.dev && st.st_ino == y.inode;
        if (log) printf("handle_slot=%d matches_mapping=%d bytes=%lld\n",
                        i, matches, (long long)st.st_size);
        if (matches && st.st_size > 0 && uint64_t(st.st_size) <= UINT32_MAX) {
            fd = handle->data[i];
            size = uint32_t(st.st_size);
        }
    }
    return fd;
}

int checked_layout(AHardwareBuffer *buffer, Plane (&planes)[3], bool log, LinearYuvLayout &layout) {
    for (int i = 0; i < 3; ++i) {
        auto &p = planes[i];
        if (!p.address || p.row <= 0 || p.pixel <= 0) return -1;
        const int divisor = i ? 2 : 1;
        const uint64_t last = uint64_t(width / divisor - 1) * p.pixel + 1;
        p.span = uint64_t(height / divisor - 1) * p.row + last;
        // lockPlanes 不提供 length。两条路径都要校验 VMA 和底层文件的完整范围。
        if (last > uint64_t(p.row) || (p.length && p.span > uint64_t(p.length))) return -1;
    }
    bool shared = file_offsets(planes);
    const auto &[y,u,v] = planes;
    if (log) printf("shared_inode=%d offsets=%llu,%llu,%llu\n", shared,
                    (unsigned long long)y.offset, (unsigned long long)u.offset, (unsigned long long)v.offset);
    uint32_t size = 0;
    int fd = shared ? match_fd(buffer, y, log, size) : -1;
    if (fd < 0) return -1;
    for (const auto &p : planes)
        if (p.offset >= size || p.span > size - p.offset) return -1;
    // 平面 1 是 Cb，2 是 Cr。NV21 顺序相反，I420 不交错，均不能当 NV12。
    if (y.pixel != 1 || u.pixel != 2 || v.pixel != 2 || y.row < width ||
        y.row != u.row || y.row != v.row || y.offset || u.offset < y.span ||
        u.offset % y.row || v.offset != u.offset + 1) return -1;
    layout = {uint32_t(y.row), uint32_t(u.offset), size};
    return fd;
}

int image_layout(AImage *image, AHardwareBuffer *buffer, bool log, LinearYuvLayout &layout) {
    int32_t format{}, count{};
    if (AImage_getFormat(image, &format) || format != AIMAGE_FORMAT_YUV_420_888 ||
        AImage_getNumberOfPlanes(image, &count) || count != 3) {
        if (log) printf("cpu_format=%d planes=%d unexpected\n", format, count);
        return -1;
    }
    Plane planes[3]{};
    for (int i = 0; i < 3; ++i) {
        auto &p = planes[i];
        uint8_t *data = nullptr;
        auto rc = AImage_getPlaneData(image, i, &data, &p.length);
        if (!rc) rc = AImage_getPlaneRowStride(image, i, &p.row);
        if (!rc) rc = AImage_getPlanePixelStride(image, i, &p.pixel);
        if (log) printf("image_plane=%d row=%d pixel=%d length=%d status=%d\n",
                        i, p.row, p.pixel, p.length, rc);
        if (rc || !data || p.length <= 0) return -1;
        p.address = reinterpret_cast<uintptr_t>(data);
    }
    return checked_layout(buffer, planes, log, layout);
}

bool unlock_and_wait(AHardwareBuffer *buffer) {
    // NDK 契约：传空 fence 指针会同步等待完成，下一次 lock 前不能仍有未决解锁。
    int rc = AHardwareBuffer_unlock(buffer, nullptr);
    if (rc) fprintf(stderr, "blocking unlock failed status=%d\n", rc);
    return !rc;
}

// 私有解码格式的 AImage 可能无法报告三平面，直接询问 gralloc。先完成
// 所有 AHB 检查再读 AImage 平面，后者可能一直持有锁到 AImage_delete。
bool inspect_locks(AImage *image, AHardwareBuffer *buffer, uint64_t usage, bool log,
                   LinearYuvLayout &layout, int &candidate, int &base_fd) {
    AHardwareBuffer_Desc d{};
    AHardwareBuffer_describe(buffer, &d);
    if (!(d.usage & AHARDWAREBUFFER_USAGE_CPU_READ_MASK) ||
        (d.usage & AHARDWAREBUFFER_USAGE_PROTECTED_CONTENT) || d.layers != 1 ||
        d.width < width || d.height < height) {
        if (log) printf("cpu_locks=unsupported\n");
        return true;
    }
    AHardwareBuffer_Planes locked{};
    int rc = AHardwareBuffer_lockPlanes(buffer, usage, -1, nullptr, &locked);
    if (log) printf("lockPlanes=%d count=%u\n", rc, locked.planeCount);
    if (!rc) {
        Plane planes[3]{};
        for (unsigned i = 0; i < locked.planeCount && i < 3; ++i) {
            const auto &p = locked.planes[i];
            if (log) printf("ahb_plane=%u row=%u pixel=%u present=%d\n",
                            i, p.rowStride, p.pixelStride, !!p.data);
            if (p.rowStride <= INT_MAX && p.pixelStride <= INT_MAX)
                planes[i] = {reinterpret_cast<uintptr_t>(p.data), int(p.rowStride), int(p.pixelStride)};
        }
        if (locked.planeCount == 3) candidate = checked_layout(buffer, planes, log, layout);
        if (!unlock_and_wait(buffer)) return false;
    }

    // 起始指针同源只能证明文件身份，不推导 UV 顺序、对齐、压缩或线性布局。
    void *address = nullptr;
    int32_t pixel{}, row{};
    rc = AHardwareBuffer_lockAndGetInfo(buffer, usage, -1, nullptr, &address, &pixel, &row);
    if (log) printf("lockAndGetInfo=%d row=%d pixel=%d\n", rc, row, pixel);
    if (rc) {
        address = nullptr;
        rc = AHardwareBuffer_lock(buffer, usage, -1, nullptr, &address);
        if (log) printf("lock=%d\n", rc);
    }
    if (!rc) {
        Plane base[1]{};
        base[0].address = reinterpret_cast<uintptr_t>(address);
        base[0].span = 1;
        uint32_t size = 0;
        if (address && file_offsets(base)) base_fd = match_fd(buffer, base[0], log, size);
        if (base[0].offset >= size) base_fd = -1;
        if (log) printf("base_matches_file=%d offset=%llu bytes=%u uv=unproven_by_base\n",
                        base_fd >= 0, (unsigned long long)base[0].offset, size);
        if (!unlock_and_wait(buffer)) return false;
    }
    if (candidate < 0) candidate = image_layout(image, buffer, log, layout);
    else if (log) printf("cpu_layout_source=lockPlanes\n");
    return true;
}

struct Decoder {
    AImageReader *reader{};
    AMediaCodec *codec{};
    PlaneCache cache{};
    int received{}, exported{}, mapped{}, acquire_fences{};
    uint64_t cpu_usage{};
    int base_matches{};
    ~Decoder() {
        if (codec) { AMediaCodec_stop(codec); AMediaCodec_delete(codec); }
        if (reader) AImageReader_delete(reader);
    }

    bool start(const Mode &mode, int color) {
        ANativeWindow *window{};
        cpu_usage = mode.usage & AHARDWAREBUFFER_USAGE_CPU_READ_MASK;
        auto status = AImageReader_newWithUsage(width, height, mode.format, mode.usage, 13, &reader);
        if (status == AMEDIA_OK) status = AImageReader_getWindow(reader, &window);
        if (status != AMEDIA_OK || !window) {
            fprintf(stderr, "reader/window error=%d\n", status);
            return false;
        }
        for (bool low_latency : {true, false}) {
            codec = AMediaCodec_createDecoderByType("video/avc");
            if (!codec) return false;
            AMediaFormat *f = AMediaFormat_new();
            if (!f) return false;
            AMediaFormat_setString(f, AMEDIAFORMAT_KEY_MIME, "video/avc");
            AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_WIDTH, width);
            AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_HEIGHT, height);
            if (color) AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_COLOR_FORMAT, color);
            AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_MAX_INPUT_SIZE, NG_M2M_MAX_PACKET);
            if (low_latency) {
                AMediaFormat_setInt32(f, "low-latency", 1);
                AMediaFormat_setInt32(f, "vendor.qti-ext-dec-low-latency.enable", 1);
                AMediaFormat_setInt32(f, "vendor.qti-ext-dec-picture-order.enable", 1);
                AMediaFormat_setInt32(f, "priority", 0);
                AMediaFormat_setFloat(f, "operating-rate", 120.f);
            }
            auto rc = AMediaCodec_configure(codec, f, window, nullptr, 0);
            AMediaFormat_delete(f);
            if (rc == AMEDIA_OK) rc = AMediaCodec_start(codec);
            if (rc == AMEDIA_OK) {
                char *name = nullptr;
                if (AMediaCodec_getName(codec, &name) != AMEDIA_OK || !name) return false;
                printf("codec=%s low_latency_request=%d\n", name, low_latency);
                AMediaCodec_releaseName(codec, name);
                return true;
            }
            fprintf(stderr, "codec start/configure failed: %d\n", rc);
            AMediaCodec_delete(codec);
            codec = nullptr;
        }
        return false;
    }

    bool inspect(int64_t presentation_us) {
        AImage *raw{};
        int fence = -1;
        auto until = Clock::now() + std::chrono::seconds(2);
        while (Clock::now() < until) {
            auto rc = AImageReader_acquireNextImageAsync(reader, &raw, &fence);
            if (rc == AMEDIA_OK) break;
            if (rc != AMEDIA_IMGREADER_NO_BUFFER_AVAILABLE) {
                fprintf(stderr, "image acquire error=%d\n", rc);
                return false;
            }
            usleep(500);
        }
        if (!raw) return false;
        if (fence >= 0) {
            ++acquire_fences;
            if (!wait_fence(fence)) {
                AImage_deleteAsync(raw, fence);
                fprintf(stderr, "image acquire fence failed\n");
                return false;
            }
            close(fence);
        }
        std::unique_ptr<AImage, decltype(&AImage_delete)> image(raw, AImage_delete);
        AHardwareBuffer *buffer{};
        AImageCropRect crop{};
        int64_t ts{};
        if (AImage_getHardwareBuffer(raw, &buffer) != AMEDIA_OK || !buffer ||
            AImage_getTimestamp(raw, &ts) != AMEDIA_OK || ts / 1000 != presentation_us ||
            AImage_getCropRect(raw, &crop) != AMEDIA_OK || crop.left || crop.top ||
            crop.right != width || crop.bottom != height) return false;
        if (!received++) describe(buffer);
        LinearYuvLayout layout{};
        int original = linear_yuv_dmabuf(buffer, width, height, false, layout, cache);
        LinearYuvLayout cpu{};
        int candidate = -1, base_fd = -1;
        if (cpu_usage && !inspect_locks(raw, buffer, cpu_usage, received == 1,
                                       cpu, candidate, base_fd)) return false;
        if (candidate >= 0 && original >= 0) {
            struct stat a{}, b{};
            if (fstat(original, &a) || fstat(candidate, &b) || a.st_dev != b.st_dev ||
                a.st_ino != b.st_ino || layout.stride != cpu.stride ||
                layout.uv_offset != cpu.uv_offset || layout.size != cpu.size) {
                fprintf(stderr, "mapper/CPU identity or layout mismatch\n");
                return false;
            }
        }
        int fd = original >= 0 ? original : candidate >= 0 ? candidate : base_fd;
        if (fd < 0) return true;
        int copy = fcntl(fd, F_DUPFD_CLOEXEC, 3);
        if (copy < 0) return false;
        dma_buf_export_sync_file sync{DMA_BUF_SYNC_READ, -1};
        const int rc = ioctl(copy, DMA_BUF_IOCTL_EXPORT_SYNC_FILE, &sync);
        const int error = rc ? errno : 0;
        close(copy);
        if (rc || sync.fd < 0) {
            fprintf(stderr, "DMA-BUF read fence export failed errno=%d\n", error);
            return false;
        }
        if (!wait_fence(sync.fd)) {
            AImage_deleteAsync(image.release(), sync.fd);
            fprintf(stderr, "DMA-BUF read fence failed\n");
            return false;
        }
        close(sync.fd);
        if (base_fd >= 0 && fd == base_fd) ++base_matches;
        if (original >= 0 && !exported++) printf("NV12 pitch=%u uv=%u bytes=%u\n",
                                                 layout.stride, layout.uv_offset, layout.size);
        if (candidate >= 0 && !mapped++) printf("CPU NV12 pitch=%u uv=%u bytes=%u\n",
                                               cpu.stride, cpu.uv_offset, cpu.size);
        return true;
    }

    bool decode(FILE *input) {
        int sent = 0;
        auto until = Clock::now() + std::chrono::seconds(15);
        while (Clock::now() < until) {
            if (sent <= frames) {
                ssize_t slot = AMediaCodec_dequeueInputBuffer(codec, 2000);
                if (slot >= 0) {
                    size_t capacity{};
                    auto data = AMediaCodec_getInputBuffer(codec, slot, &capacity);
                    uint32_t size{};
                    const bool eos = sent == frames;
                    if (!eos && (!data || fread(&size, 4, 1, input) != 1 || !size ||
                        size > NG_M2M_MAX_PACKET || size > capacity ||
                        fread(data, 1, size, input) != size)) return false;
                    if (AMediaCodec_queueInputBuffer(codec, slot, 0, size, (sent + 1) * 1000000LL / 30,
                        eos ? AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM : 0) != AMEDIA_OK) return false;
                    ++sent;
                } else if (slot != AMEDIACODEC_INFO_TRY_AGAIN_LATER) return false;
            }
            AMediaCodecBufferInfo info{};
            ssize_t out = AMediaCodec_dequeueOutputBuffer(codec, &info, 3000);
            if (out == AMEDIACODEC_INFO_TRY_AGAIN_LATER || out == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED ||
                out == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) continue;
            if (out < 0 || AMediaCodec_releaseOutputBuffer(codec, out, info.size > 0) != AMEDIA_OK ||
                (info.size > 0 && !inspect(info.presentationTimeUs))) return false;
            if (info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) return received == frames;
        }
        return false;
    }
};
} // namespace

int main(int argc, char **argv) {
    const char *select = argc >= 3 ? argv[2] : "private";
    const char *hint = argc >= 4 ? argv[3] : "semi";
    int color = !strcmp(hint, "semi") ? 21 : !strcmp(hint, "flex") ? 0x7f420888 :
                !strcmp(hint, "auto") ? 0 : -1;
    bool all = !strcmp(select, "all"), valid = all;
    for (const auto &mode : modes) if (!strcmp(select, mode.name)) valid = true;
    if (argc < 2 || argc > 4 || !valid || color < 0) {
        fprintf(stderr, "usage: qa-nv12 ng-avc-packets [private|rare|often|rare-gpu|often-gpu|all] [semi|flex|auto]\n");
        return 1;
    }
    FILE *input = fopen(argv[1], "rb");
    if (!input) { perror("ng-avc-packets"); return 1; }
    setvbuf(stdout, nullptr, _IONBF, 0);
    int result = 1;
    for (const auto &mode : modes) {
        if (!all && strcmp(select, mode.name)) continue;
        if (fseek(input, 0, SEEK_SET)) { result = 1; break; }
        printf("case=%s format=0x%x usage=0x%llx color=%s\n",
               mode.name, mode.format, (unsigned long long)mode.usage, hint);
        Decoder test;
        bool ok = test.start(mode, color) && test.decode(input);
        printf("case=%s decoded=%d acquire_fences=%d verified_linear_fd=%d cpu_nv12_fd=%d base_file_fd=%d complete=%d gpu_sampling=untested\n",
               mode.name, test.received, test.acquire_fences, test.exported, test.mapped, test.base_matches, ok);
        // all 表示寻找至少一种可行的布局。每组状态单列，CPU 候选不冒充原桥验收。
        if (ok && result) result = test.exported == frames || test.mapped == frames ? 0 : 2;
    }
    fclose(input);
    return result;
}
