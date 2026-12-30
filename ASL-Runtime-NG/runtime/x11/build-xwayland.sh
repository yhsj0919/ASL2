#!/usr/bin/env bash
# 在 ARM64 Ubuntu 构建环境使用归档的依赖，输出给 X11 共享组件打包。
# 可用第二个参数指定只读归档副本，供真机离线构建。
# 单独复制本目录时用 ASL_DRIVERS_DIR 指向 ASL-Drivers，或按仓库结构放置。
set -euo pipefail
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
out=${1:?Usage: build-xwayland.sh OUT_DIR [ARCHIVE_DIR]}
archive=${2:-"$here/../../archive/ASL/dependencies/xwayland"}
mkdir -p -- "$out"
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
# Ubuntu 26.04 的 libm 默认导出 remainderf@GLIBC_2.43，直接链接会让
# Debian 13 等空间在启动时就失败。沿用共享驱动的 2.41 符号上限，
# 仅在链接时使用校验过的目标 libm，运行时仍加载各空间的原版数学库。
drivers=${ASL_DRIVERS_DIR:-"$here/../../../ASL-Drivers"}
source "$drivers/toolchain/arm64-abi.sh"
if [[ -z ${ASL_ARM64_ABI_DIR:-} && -f "$drivers/.stage/arm64-abi/target/libm.so.6" ]]; then
    export ASL_ARM64_ABI_DIR="$drivers/.stage/arm64-abi/target"
fi
asl_target_libm "$work/target-libs"
(cd "$archive" && sha256sum -c source.sha256)
mkdir "$work/src"
tar --no-same-owner -xJf "$archive/xwayland-24.1.15.tar.xz" --strip-components=1 -C "$work/src"
# 沿用已验证的补丁顺序，0002 是基准测试开关。0018 只识别融合模式
# 下 X11 客户端在首次映射时设置的模态标志。0019 同时保留窗口装饰请求，
# 避免应用自绘关闭按钮时再叠加一枚。0020 在宿主要求最大化时同步
# 融合主窗的状态，并合并客户端移除最大化标记后的检查。桌面仍由自己的 WM 接管。
for patch in "$archive"/patches/{0001,000{3..9},001{0..7}}-*.patch \
             "$here"/0018-xdg-modal-state.patch "$here"/0019-xdg-dialog-decoration.patch \
             "$here"/0020-xdg-maximized-state.patch; do
    patch --batch --no-backup-if-mismatch -p1 -d "$work/src" < "$patch"
done
meson setup "$work/obj" "$work/src" -Dglamor=true -Ddri3=true -Dmitshm=false
ninja -j "${JOBS:-6}" -C "$work/obj" hw/xwayland/Xwayland
asl_check_glibc "$work/obj/hw/xwayland/Xwayland"
install -s -m 755 "$work/obj/hw/xwayland/Xwayland" "$out/Xwayland"
