#!/bin/sh
# 从固定归档重建 Linux ICD。原归档已含 ASL 的导入及硬件修正；
# 直接覆盖整棵上游树会丢失本地的 gralloc、已完成栅栏和按需线程处理。
set -eu
tools=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
archive=${1:?pass panvk-g2-079c7bf-asl.tar.gz}
if [ -e driver ]; then
    echo "请在没有 driver 子目录的构建目录中运行" >&2
    exit 1
fi
printf '%s  %s\n' d3bd093696e4b9fd3f156c8edf71e57b93664b7bd196d12354bcb2efcdd08926 "$archive" | sha256sum -c -
tar --no-same-owner -xzf "$archive"
# 归档混用 CRLF 和 LF。只规范要打补丁的源码，避免 GNU patch 拒绝整组改动。
sed -i 's/\r$//' driver/src/panfrost/vulkan/panvk_host_copy.c \
    driver/src/panfrost/vulkan/panvk_mempool.[ch] driver/src/panfrost/vulkan/panvk_vX_blend.c \
    driver/src/panfrost/lib/kmod/kbase_kmod.[ch] driver/src/panfrost/vulkan/csf/panvk_vX_gpu_queue.c \
    driver/src/vulkan/runtime/vk_pipeline.c
python3 "$tools/apply-gralloc-wsi.py" driver
python3 "$tools/apply-lazy-workers.py" driver
python3 "$tools/apply-completed-fences.py" driver

# freefrank/mali-g2-panvk Preview 3/5/6。禁止模糊匹配和套用到不同的 KMD。
# 外来同步文件支持 GPU 等待，但保留 CPU 回退。缓存仅省略可重建的 NIR。
# 放弃录制时仍清理整块写回缓存，正常提交只刷新使用的区间。
for part in correctness compiler throughput; do
    patch --batch --forward --fuzz=0 -d driver -p1 < "$tools/patches/g2-preview-$part.patch"
done
