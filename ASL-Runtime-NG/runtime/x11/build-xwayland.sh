#!/usr/bin/env bash
# 在 ARM64 Ubuntu 构建环境使用归档的依赖，输出给 X11 共享组件打包。
# 可用第二个参数指定只读归档副本，供真机离线构建。
set -euo pipefail
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
out=${1:?Usage: build-xwayland.sh OUT_DIR [ARCHIVE_DIR]}
archive=${2:-"$here/../../archive/ASL/dependencies/xwayland"}
mkdir -p -- "$out"
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
(cd "$archive" && sha256sum -c source.sha256)
mkdir "$work/src"
tar --no-same-owner -xJf "$archive/xwayland-24.1.15.tar.xz" --strip-components=1 -C "$work/src"
# 沿用已验证的补丁顺序，0002 是基准测试开关。0018 只识别融合模式
# 下 X11 客户端在首次映射时设置的模态标志。0019 同时保留窗口装饰请求，
# 避免应用自绘关闭按钮时再叠加一枚。普通 KDE 会话保持原样。
for patch in "$archive"/patches/{0001,000{3..9},001{0..7}}-*.patch \
             "$here"/0018-xdg-modal-state.patch "$here"/0019-xdg-dialog-decoration.patch; do
    patch --batch --no-backup-if-mismatch -p1 -d "$work/src" < "$patch"
done
meson setup "$work/obj" "$work/src" -Dglamor=true -Ddri3=true -Dmitshm=false
ninja -j "${JOBS:-6}" -C "$work/obj" hw/xwayland/Xwayland
install -s -m 755 "$work/obj/hw/xwayland/Xwayland" "$out/Xwayland"
