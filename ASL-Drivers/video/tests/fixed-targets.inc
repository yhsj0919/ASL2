// 仅用于独立包。布局相同也可能是两套不相干的文件池。核实原图身份、
// 固定目标及各自重用次序，不保留 fd、图像地址或像素，不改变归还时机。
// 记录当前运行的对应关系，绝不把观察到的顺序当成下次可用的分配协议。
    struct NgTargetAudit {
        struct Entry {
            dev_t dev{};
            ino_t ino{};
            unsigned peer = 0;
            bool changed = false;
        };
        Entry sources[VDEC_MAX_SURFACES]{}, targets[VDEC_MAX_SURFACES]{};
        unsigned frames = 0, verified = 0, matching = 0, same = 0;
        unsigned sourceCount = 0, targetCount = 0, multiSource = 0, multiTarget = 0;

        static unsigned find(Entry *entries, unsigned &count, const struct stat &s) {
            for (unsigned i = 0; i < count; ++i)
                if (entries[i].dev == s.st_dev && entries[i].ino == s.st_ino) return i + 1;
            if (count >= VDEC_MAX_SURFACES) return 0;
            entries[count] = {s.st_dev, s.st_ino};
            return ++count;
        }

        static void observe(Entry &slot, unsigned peer, unsigned &changes) {
            if (!slot.peer) slot.peer = peer;
            if (!slot.changed && slot.peer != peer) {
                slot.changed = true;
                ++changes;
            }
        }

        void record(int source, const LinearYuvLayout &layout, const Capture &dst,
                    const vdec_config &cfg, bool full) {
            ++frames;
            struct stat a{}, b{};
            if (source < 0 || fstat(source, &a) || fstat(dst.fd, &b) ||
                !a.st_ino || !b.st_ino || a.st_size < layout.size ||
                b.st_size < 0 || uint64_t(b.st_size) < dst.size) return;
            const unsigned src = find(sources, sourceCount, a);
            const unsigned target = find(targets, targetCount, b);
            if (!src || !target) return;
            const uint64_t uv = uint64_t(cfg.stride) * cfg.rows;
            if (!verified)
                LOG("NG targets pitch/uv/capacity src=%u/%u/%u dst=%u/%llu/%zu",
                    layout.stride, layout.uv_offset, layout.size,
                    cfg.stride, (unsigned long long)uv, dst.size);
            ++verified;
            if (full && layout.stride == cfg.stride && layout.uv_offset == uv &&
                layout.size == dst.size) ++matching;
            if (a.st_dev == b.st_dev && a.st_ino == b.st_ino) ++same;
            observe(sources[src - 1], target, multiTarget);
            observe(targets[target - 1], src, multiSource);
        }

        void finish() {
            if (frames)
                LOG("NG targets frames=%u verified=%u layoutMatch=%u sameFile=%u sources=%u targets=%u sourceToMany=%u targetToMany=%u",
                    frames, verified, matching, same, sourceCount, targetCount, multiTarget, multiSource);
            *this = {};
        }
    } ng_audit_;
