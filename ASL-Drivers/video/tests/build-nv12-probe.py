"""离线构建 Android ARM64 的 MediaCodec 布局探针。产物留在 .stage，不参与打包。"""
import argparse
import hashlib
import os
from pathlib import Path
import subprocess
import tempfile


HERE = Path(__file__).resolve().parent
DRIVERS = HERE.parents[1]
ARCHIVE = DRIVERS.parent / "ASL-Runtime-NG/archive/ASL2/dependencies/media-codec"
STAGE = DRIVERS / ".stage/turnip"


def build(ndk, dest, check, sizes=False):
    # 按生产实现原样提取元数据和 DMA-BUF 校验。只使用归档中的只读输入，
    # 不编译服务端、JNI 或 GPU 转换器。若归档变化，先复核再更新散列。
    source = (ARCHIVE / "venc_server.cpp").read_text(encoding="utf-8")
    if hashlib.sha256(source.encode()).hexdigest() != (
            "08a4c9837e377cf99664128d6f0e1775ff5058175383fad2fa495e8c26f90f98"):
        raise ValueError("请先核对归档视频桥的布局检查")
    layout = "".join(source[source.index(begin):source.index(end, source.index(begin))]
                     for begin, end in (
                         ("struct DmaBufSync {", "constexpr int32_t kColorFormatYuv420Planar"),
                         ("struct LinearYuvLayout {", "// A duplicated DMA-BUF"),
                         ("static AIMapper *load_graphics_mapper()", '#include "ahb_nv12_gpu.h"')))
    toolchain = ndk / "toolchains/llvm/prebuilt"
    compiler, = toolchain.glob("*/bin/clang++.exe" if os.name == "nt" else "*/bin/clang++")
    # --check 在系统临时目录完成编译、链接和 ELF 核验，不覆盖现有验收程序。
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        (root / "nv12-layout.inc").write_text(layout, encoding="utf-8")
        probe = "nv12-sizes.cpp" if sizes else "nv12-probe.cpp"
        subprocess.run([
            compiler, "--target=aarch64-linux-android35", "-std=c++20", "-O2",
            "-fPIE", "-pie", "-Wall", "-Wextra", "-Werror", "-static-libstdc++",
            "-Wl,-z,max-page-size=16384,-z,relro,-z,now,-z,noexecstack",
            "-I", root, "-I", ARCHIVE, HERE / probe, "-o", root / "qa-nv12",
            "-lmediandk", "-landroid", "-ldl",
        ], check=True)
        data = (root / "qa-nv12").read_bytes()
        required = (b"libmediandk.so\0", b"AHardwareBuffer_lockPlanes\0", b"AHardwareBuffer_unlock\0",
                    b"/proc/self/maps\0", b"/system/bin/linker64\0")
        if sizes:
            required += (b"AMediaCodec_createEncoderByType\0", b"AHardwareBuffer_getId\0")
        else:
            required += (b"AImage_getPlaneData\0", b"AHardwareBuffer_lockAndGetInfo\0", b"AHardwareBuffer_lock\0")
        if data[:6] != b"\x7fELF\x02\x01" or data[16:20] != b"\x03\0\xb7\0" or any(
                s not in data for s in required):
            raise ValueError("探针缺少 Android ARM64 ABI 或平面读取接口")
    if not check:
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(data)
        dest.chmod(0o755)
    print("check" if check else dest, hashlib.sha256(data).hexdigest())


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--ndk", type=Path, default=os.environ.get("ANDROID_NDK_HOME"))
    cli.add_argument("--sizes", action="store_true", help="构建自带合成色块的多尺寸编解码探针")
    outputs = cli.add_mutually_exclusive_group()
    outputs.add_argument("--check", action="store_true", help="仅离线编译验证，不输出文件")
    outputs.add_argument("--output", type=Path)
    args = cli.parse_args()
    build(args.ndk or Path(os.environ["ANDROID_HOME"]) / "ndk/30.0.16248370",
          args.output or STAGE / ("qa-sizes" if args.sizes else "qa-nv12"), args.check, args.sizes)
