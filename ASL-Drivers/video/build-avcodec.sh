#!/bin/bash
# Rebuild the optional shared H.264 client libraries without installing
# packages into the guest root or modifying the archived FFmpeg source.
set -euo pipefail
here=$(cd -- "$(dirname -- "$0")" && pwd)
source_tar=${1:-"$here/../../ASL-Runtime-NG/archive/ASL/dependencies/runtime/codec/experiments/ffmpeg-asl-eof/source/ffmpeg-8.1.4.tar.xz"}
digest=2c5b2bb8bb5f5794180a1882a4e1e18e0b2b49bbe3200c077a40d7ba659c9933
printf '%s  %s\n' "$digest" "$source_tar" | sha256sum --check
out=${2:?provide an output directory for the shared libraries}
mkdir -p "$out"
out=$(realpath "$out")
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
source "$here/../toolchain/arm64-abi.sh"
asl_target_libm "$work/target-libs"
tar -xf "$source_tar" -C "$work" --strip-components=1
cd "$work"
# The distribution's normal FFmpeg stays first. In this optional H.264-only
# build, select a device-specific DRM PRIME decoder object for the M2M slot.
# No codec/format core changes, no changes to the archive or browser.
cp "$here"/{ng_h264_m2m.c,m2m-queue.h,m2m-protocol.h} libavcodec/
test "$(grep -c '^OBJS-.*CONFIG_H264_V4L2M2M_DECODER.*v4l2_m2m_dec.o' libavcodec/Makefile)" = 1
sed -i '/^OBJS-.*CONFIG_H264_V4L2M2M_DECODER/s/v4l2_m2m_dec\.o/ng_h264_m2m.o/' libavcodec/Makefile
./configure --disable-static --enable-shared --disable-debug --disable-doc \
    --disable-programs --disable-network --disable-autodetect --disable-everything \
    --disable-avformat --disable-avdevice --disable-avfilter --disable-swscale \
    --enable-pthreads --enable-libdrm --enable-vaapi --disable-vulkan --disable-xlib \
    --enable-v4l2-m2m --enable-decoder=h264,aac,h264_v4l2m2m --enable-parser=h264,aac --enable-hwaccel=h264_vaapi \
    --enable-bsf=h264_mp4toannexb --extra-ldflags=-Wl,-z,max-page-size=16384
grep -q '^#define CONFIG_H264_VAAPI_HWACCEL 1' config_components.h
grep -q '^#define CONFIG_H264_V4L2M2M_DECODER 1' config_components.h
make -j2 V=0 libavcodec/ng_h264_m2m.o
make -j"${JOBS:-5}" V=0
for lib in libavcodec.so.62 libavutil.so.60 libswresample.so.6; do
    binary=${lib%%.*}/$lib
    asl_check_glibc "$binary"
    cp -L "$binary" "$out/$lib"
    readelf -d "$out/$lib" | grep -E 'SONAME|NEEDED'
    sha256sum "$out/$lib"
done
