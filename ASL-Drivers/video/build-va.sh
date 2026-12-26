#!/bin/bash
# 在 ARM64 构建目录中使用配套的服务端和客户端协议，保留发行版系统库。
set -euo pipefail
here=$(cd -- "$(dirname -- "$0")" && pwd)
archive=$(realpath "${1:-$here/../../ASL-Runtime-NG/archive}")
out=$(realpath "${2:-$here/assets/ng-video}")
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
cd "$work"
tar -xf "$archive/upstream/libva224-710eb465c627.tar"
src=$archive/ASL2/dependencies/media-codec
cp -r "$src"/{libva,va,build-venus-va.sh,venc_proto.h} .
sed -i 's/\r$//' build-venus-va.sh
cp "$here/0004-retain-verified-carrier.patch" libva/
bash build-venus-va.sh libva224 "$out/libva.so.2"
cp venus/{asl_drv_video.so,libva-drm.so.2} "$out/"
sha256sum "$out"/{asl_drv_video.so,libva-drm.so.2}
