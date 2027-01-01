#!/bin/bash
# Ubuntu ARM64. Build one Gallium for real G2/Zink presentation and for
# isolated processes that may only import an already supplied DMA-BUF.
set -euo pipefail
repo=$(cd -- "$(dirname -- "$0")/../.." && pwd)
archive=${1:-"$repo/ASL-Runtime-NG/archive"}
archive=$(realpath "$archive")
out=${2:?provide the output directory}
mkdir -p "$out"
out=$(realpath "$out")
gpu="$archive/ASL2/dependencies/gpu"
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
source "$repo/ASL-Drivers/toolchain/arm64-abi.sh"
asl_target_libm "$work/target-libs"
cd "$archive/inputs"
sha256sum --check <<'DIGESTS'
a517285df253e605b5f5cb3ed600c2b2d44540e32ce46aa118d244bec89b103d  mesa-26.3.2.tar.xz
ec4c8f74942d6dff7ace8b4ce4764f0ef9ff618a935d974ea77edee2ad240b14  wayland-protocols-1.49.tar.xz
DIGESTS
tar -xf mesa-26.3.2.tar.xz --no-same-owner -C "$work"
src="$work/mesa-26.3.2"
tar -xf wayland-protocols-1.49.tar.xz --no-same-owner -C "$src/subprojects"
cd "$src"
# DRI/Zink compatibility changes used by the G2 lease.
# No changes to the ICD, WSI synchronization or llvmpipe.
# The PanVK MSRTSS workaround (0009) is present upstream in 26.3.2.
grep -A1 'case VK_DRIVER_ID_MESA_PANVK:' src/gallium/drivers/zink/zink_screen.c |
    grep -F 'screen->info.have_EXT_multisampled_render_to_single_sampled = false;'
for p in "$gpu"/mesa/00{04,08}-*.patch \
    "$gpu"/venus/mesa-26.3.1-zink-{preserve-dmabuf-modifier,va-carrier-no-kms}.patch \
    "$gpu"/mesa/001{2,3}-*.patch \
    "$repo/ASL-Drivers/g2/zink-render-only.patch" \
    "$repo/ASL-Drivers/g2/zink-g2-transfer.patch" \
    "$repo/ASL-Drivers/g2/zink-buffer-ref.patch"; do
    sed 's/\r$//' "$p" | patch --batch --fuzz=0 -p1
done
if command -v llvm-config-21 >/dev/null; then
    export LLVM_CONFIG=$(command -v llvm-config-21)
fi
meson setup build --prefix=/usr --libdir=lib/aarch64-linux-gnu --wrap-mode=nodownload \
    --buildtype=release -Db_ndebug=true -Doptimization=2 -Dvulkan-drivers= \
    -Dgallium-drivers=zink,llvmpipe -Dplatforms=x11,wayland -Dllvm=enabled \
    -Dglx=dri -Degl=enabled -Dgbm=enabled -Dgles1=enabled -Dgles2=enabled \
    -Dglvnd=enabled -Dvideo-codecs= -Dvulkan-layers= -Dtools= -Dbuild-tests=false \
    -Dvalgrind=disabled -Dlibunwind=disabled -Dzstd=enabled -Dshared-glapi=disabled \
    -Ddisplay-info=disabled
so=libgallium-26.3.2.so
ninja -C build -j"${JOBS:-5}" "src/gallium/targets/dri/$so"
strip --strip-unneeded -o "$out/$so" "build/src/gallium/targets/dri/$so"
asl_check_glibc "$out/$so"
bash "$repo/ASL-Drivers/g2/build-egl-stream.sh" "$out"
asl_check_glibc "$out/libEGL.so.1"
for flag in ZINK_SYNC_CACHE LP_NUM_THREADS; do grep -aFq "$flag" "$out/$so"; done
readelf -d "$out/$so" | grep -E 'SONAME|NEEDED'
sha256sum "$out/$so"
