#!/usr/bin/env bash
# 从设备分支 c6ffbdc5 的固定源码构建。只复用归档中的补丁，不在旧 ASL 中写文件。
# 与 G2 共用 u_trace 策略。Manet 的 kbase 由 Rust 实现，不能套用 G2 的 CSF 补丁。
set -euo pipefail
tools=$(cd "$(dirname "$0")" && pwd)
base="$tools/../../ASL-Runtime-NG/archive/ASL/dependencies"
patches="$base/runtime/gpu/diagnostics"
archive=$(realpath "${1:?Manet c6ffbdc5 source tar.gz}")
cache=$(realpath "${2:?Meson packagecache directory}")
dest=$(realpath -m "${3:?output directory}")
printf '%s  %s\n' 990e8c1478012819b1e1de62e239bf68f78455cd157efa6a1bc5854067ee269e "$archive" | sha256sum -c -
if [[ -e manet ]]; then
    echo "请在没有 manet 子目录的构建目录中运行" >&2
    exit 1
fi
mkdir manet
cd manet
tar --no-same-owner --strip-components=1 -xzf "$archive"
cp -R "$cache" subprojects/packagecache
python3 "$tools/apply-lazy-workers.py" --trace-only .

# 和原驱动保持相同的特性与设备修正，避免把能力变化混入调度对照。
for file in "$base/patches/native/tools/ubuntu/patches/mesa/manet-kbase-disable-msrtss.patch" \
            "$patches"/manet-g2-{robust-query,byte-count,gs-capture,streams}.patch \
            "$patches"/manet-{msrtss,descriptor-heap,integer-functions,maintenance11,bfloat16}.patch \
            "$patches/deferred-sync.patch" "$patches/manet-pipeline-stats.patch"; do
    sed 's/\r$//' "$file" | patch --batch --fuzz=0 -p1
done
meson setup build --wrap-mode=nodownload -Dbuildtype=release -Dvulkan-drivers=panfrost \
    -Dpanfrost-kmds=kbase -Dpanfrost-rust=true -Dgallium-drivers= \
    -Dplatforms=x11,wayland -Dllvm=enabled -Dmesa-clc=enabled \
    -Dprecomp-compiler=enabled -Dgles1=disabled -Dgles2=disabled \
    -Degl=disabled -Dglx=disabled -Dgbm=disabled -Dtools= -Dvideo-codecs=
target=src/panfrost/vulkan/libvulkan_manet.so
ninja -C build -j "${ASL_GPU_BUILD_JOBS:-4}" "$target"
patchelf --remove-rpath "build/$target"
install -Dm644 "build/$target" "$dest/libvulkan_manet.so"
sha256sum "$dest/libvulkan_manet.so"
