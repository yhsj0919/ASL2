// Included in Decoder after Capture. Account only for completed picture writes.
// A previously exported VA surface or MMAP buffer keeps its original DMA-BUF.
// Replacing the local fd cannot change an import already cached by the client.
    uint64_t ng_byte_frames_ = 0, ng_contiguous_ = 0, ng_byte_count_ = 0;
    bool ng_linear_ = false;
    uint64_t ng_linear_bytes_ = 0;
    NgNv12Planes ng_planes_{};
#ifdef NG_VIDEO_AUDIT_TARGETS
#include "tests/fixed-targets.inc"
#endif

    // The private Surface in this codec reports no public YUV plane count.
    // Ask for an uncompressed, CPU-readable surface. ByteBuffer would already
    // have staged the decoder result in an anonymous mapping on these devices.
    void ng_open_linear(const vdec_config &c) {
        if (c.width > 8192 || c.height > 8192 || ((c.width | c.height | c.stride | c.rows) & 1) ||
            uint64_t(c.stride) * c.rows > UINT32_MAX / 3 * 2 ||
            access("/dev/kgsl-3d0", R_OK | W_OK)) return;
        const uint64_t usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
                               AHARDWAREBUFFER_USAGE_CPU_READ_RARELY;
        nv12_capacity_ = uint64_t(c.stride) * c.rows <= 1920u * 1088u ?
                         kTranscodeLeaseLimit : kNv12DirectLeaseLimit;
        if (AImageReader_newWithUsage(c.width, c.height, AIMAGE_FORMAT_YUV_420_888,
                usage, nv12_capacity_ + 1, &reader_) == AMEDIA_OK &&
            AImageReader_getWindow(reader_, &surface_) == AMEDIA_OK && surface_) {
            codec_ = create(c, true);
            if (!codec_) codec_ = create(c, false);
            if (codec_) {
                char *component = nullptr;
                if (!AMediaCodec_getName(codec_, &component) && component) {
                    ng_linear_ = !strncmp(component, "c2.qti.", 7);
                    AMediaCodec_releaseName(codec_, component);
                }
                if (ng_linear_) return;
                AMediaCodec_stop(codec_);
                AMediaCodec_delete(codec_);
                codec_ = nullptr;
            }
        }
        release_surface();
    }

    // A producer image cannot replace an existing allocation observed by
    // another process. Only a negotiated frame lease transfers this image.
    // Fixed targets and reader pressure use the existing destination fence.
    bool ng_deliver_linear(AImage *image, const AMediaCodecBufferInfo &info,
                           Capture &capture, bool keep) {
        if (!image) return false;
        std::unique_ptr<AImage, decltype(&AImage_delete)> owned(image, AImage_delete);
        AHardwareBuffer *buffer = nullptr;
        AImageCropRect crop{};
        int64_t timestamp = 0;
        if (AImage_getHardwareBuffer(image, &buffer) || !buffer ||
            AImage_getTimestamp(image, &timestamp) || timestamp / 1000 != info.presentationTimeUs ||
            AImage_getCropRect(image, &crop) || crop.left || crop.top ||
            crop.right <= 0 || crop.bottom <= 0 || ((crop.right | crop.bottom) & 1) ||
            crop.right > int32_t(config_.width) || crop.bottom > int32_t(config_.height)) return false;
        // 1080 行视频可能有 1088 行编码表面。按实际分配算 UV 起点，
        // 只复制可见区域，未覆盖完整协商尺寸的图像不能作为整帧借出。
        const uint32_t w = crop.right, h = crop.bottom;
        const bool full = w == config_.width && h == config_.height;
        AHardwareBuffer_Desc d{};
        AHardwareBuffer_describe(buffer, &d);
        if (d.width < w || d.height < h || d.layers != 1 ||
            !(d.usage & AHARDWAREBUFFER_USAGE_CPU_READ_MASK) ||
            d.usage & AHARDWAREBUFFER_USAGE_PROTECTED_CONTENT) return false;
        LinearYuvLayout layout{};
        int fd = ng_planes_.resolve(buffer, w, h, layout);
        if (fd == -EIO) return false;
#ifdef NG_VIDEO_AUDIT_TARGETS
        if (keep) ng_audit_.record(fd, layout, capture, config_, full);
#endif
        if (fd >= 0 && !raw_started_) {
            LOG("NG verified gralloc NV12 %ux%u pitch=%u uv=%u size=%u",
                w,h,layout.stride,layout.uv_offset,layout.size);
            raw_started_ = true;
        }
        if (fd >= 0 && full && ng_slots_ && !keep && !capture.image && held_images_ < nv12_capacity_) {
            capture.raw_fd = fd;
            capture.layout = layout;
            capture.image = owned.release();
            ++direct_frames_;
            peak_held_images_ = std::max(peak_held_images_, ++held_images_);
            return true;
        }
        if (!ng_prepare_transfer(capture) || capture.size < uint64_t(config_.stride)*config_.rows*3/2)
            return false;
        if (!capture.data) {
            auto p = mmap(nullptr, capture.size, PROT_READ | PROT_WRITE, MAP_SHARED, capture.fd, 0);
            if (p == MAP_FAILED) return false;
            capture.data = static_cast<uint8_t *>(p);
        }
        NgYuvRead view{};
        if (fd >= 0) {
            AHardwareBuffer_Planes planes{};
            if (AHardwareBuffer_lockPlanes(buffer, AHARDWAREBUFFER_USAGE_CPU_READ_RARELY, -1, nullptr, &planes))
                return false;
            if (planes.planeCount != 1 || !planes.planes[0].data ||
                planes.planes[0].rowStride != layout.stride) {
                AHardwareBuffer_unlock(buffer, nullptr);
                return false;
            }
            view.plane[0] = static_cast<const uint8_t *>(planes.planes[0].data);
            view.plane[1] = view.plane[0] + layout.uv_offset;
            view.pitch[0] = view.pitch[1] = layout.stride;
        } else if (!view.open(image, w, h)) {
            LOG("NG linear output rejected: no verified DMA-BUF or readable YUV planes");
            return false;
        }
        DmaBufSync sync{kDmaBufSyncStart | kDmaBufSyncWrite};
        bool ok = capture.cpu_write || sync_capture(capture.fd, sync);
        if (ok) {
            view.write(capture.data, config_.stride, config_.rows, w, h);
            sync.flags = kDmaBufSyncEnd | kDmaBufSyncWrite;
            ok = capture.cpu_write || sync_capture(capture.fd, sync);
        }
        if (fd >= 0 && AHardwareBuffer_unlock(buffer, nullptr)) return false;
        if (!ok) return false;
        ++transferred_frames_;
        ng_linear_bytes_ += uint64_t(w) * h * 3 / 2;
        if (keep) ++transfer_reason_.keep;
        else if (capture.image) ++transfer_reason_.busy;
        else if (ng_slots_ && full && fd >= 0) {
            if (!transfer_reason_.limit++) first_saturated_limit_ = nv12_capacity_;
        } else ++transfer_reason_.layout;
        return true;
    }

    bool ng_byte_output(const uint8_t *src, size_t size, const Capture &cap, bool retained) {
        if (!cap.data || !copy(src, size, cap)) return false;
        ++ng_byte_frames_;
        ++transferred_frames_;
        if (retained) ++transfer_reason_.keep;
        const uint64_t unit = src_p010_ ? 2 : 1;
        const auto width = std::min<uint64_t>(src_width_, config_.stride / unit);
        const auto height = std::min<uint64_t>(src_height_, config_.rows);
        ng_byte_count_ += unit * (width * height + (width & ~uint64_t{1}) * (height / 2));
        return true;
    }

    void ng_output_summary() {
#ifdef NG_VIDEO_AUDIT_TARGETS
        ng_audit_.finish();
#endif
        if (ng_linear_)
            LOG("NG gralloc output written=%llu", (unsigned long long)ng_linear_bytes_);
        ng_linear_bytes_ = 0;
        if (ng_byte_frames_)
            LOG("NG byte output frames=%llu retained=%u contiguous=%llu written=%llu",
                (unsigned long long)ng_byte_frames_, transfer_reason_.keep,
                (unsigned long long)ng_contiguous_, (unsigned long long)ng_byte_count_);
        ng_byte_frames_ = ng_contiguous_ = ng_byte_count_ = 0;
        ng_linear_ = false;
        ng_planes_ = {};
    }
