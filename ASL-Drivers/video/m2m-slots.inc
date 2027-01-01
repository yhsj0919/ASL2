// Included inside Decoder. A frame lease owns an AImage until the last
// reader returns it. Unlike a VA or MMAP slot it needs no spare allocation
// unless the decoder actually has to convert an incompatible output.
private:
    struct Capture;
    unsigned ng_slots_ = 0;

    bool ng_prepare_transfer(Capture &slot) {
        if (slot.fd < 0 && ng_slots_) slot.fd = ng_allocate(slot.size);
        return slot.fd >= 0;
    }

    // A pre-exported surface has a stable DMA-BUF. Each new submission
    // arms a reservation fence on it, potentially placing a whole burst
    // of unsignalled waits in front of other GPU work. Give already
    // submitted AVC output a bounded opportunity to make progress first.
    // A peek leaves both the output and its token with receive_pending().
    // A timeout is NOT a reason to reject new input: reordered pictures
    // may need more packets before MediaCodec can return the first frame.
    int ng_drain_ready_avc() {
        if (config_.codec != VENC_H264 || !gpu_) return 0;
        const bool pending = std::any_of(std::begin(captures_), std::end(captures_),
            [](const auto &slot) { return slot.fenced_token != 0; });
        if (!pending) return 0;
        constexpr int64_t kOutputBudgetUs = 4000;
        const auto output = receive(0, true, nullptr, false, kOutputBudgetUs);
        if (output.status < 0 || (output.flags & VDEC_EVENT_EOS)) return -1;
        return (output.flags & VDEC_EVENT_FRAME) ? 1 : 0;
    }

public:
    bool ng_enable_slots(unsigned count) {
        if (!count || count > VDEC_MAX_SURFACES || !surface_ || (!gpu_ && !ng_linear_) ||
            decoder_p010(config_.codec)) return false;
        if (ng_slots_) return ng_slots_ == count;
        for (unsigned i = 0; i < count; ++i)
            if (captures_[i].fd >= 0 || captures_[i].image) return false;
        ng_slots_ = count;
        for (unsigned i = 0; i < count; ++i)
            captures_[i].size = size_t(config_.stride) * config_.rows * 3 / 2;
        return true;
    }

    int ng_staging_fd(unsigned index) const {
        return index < ng_slots_ ? captures_[index].fd : -1;
    }

    static int ng_allocate(size_t size) {
        const int heap = open("/dev/dma_heap/system", O_RDONLY | O_CLOEXEC);
        if (heap < 0) return -1;
        dma_heap_allocation_data a{};
        a.len = size;
        a.fd_flags = O_RDWR | O_CLOEXEC;
        const int result = ioctl(heap, DMA_HEAP_IOCTL_ALLOC, &a);
        const int error = errno;
        close(heap);
        if (result < 0) { errno = error; return -1; }
        return static_cast<int>(a.fd);
    }
