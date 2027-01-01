"""离线验收最终 APK 中的 Linux ICD、设备选择、许可和回读程序。"""
import argparse
import hashlib
import json
from pathlib import Path
import struct
import zipfile


def loaded_image(data):
    # Gradle strip 会改动符号表和节表位置。比较实际加载的代码、数据、映射
    # 权限和入口，不把未映射的调试信息差异当成 NG 或驱动版本变化。
    if data[:6] != b"\x7fELF\x02\x01" or data[18:20] != b"\xb7\0":
        raise ValueError("需要 ARM64 小端 ELF")
    start, = struct.unpack_from("<Q", data, 32)
    stride, count = struct.unpack_from("<HH", data, 54)
    if stride != 56 or start < 64 or start + count * stride > len(data):
        raise ValueError("无效的 ELF 程序头")
    result = [data[:40], data[48:58]]
    for i in range(count):
        entry = struct.unpack_from("<IIQQQQQQ", data, start + i * stride)
        kind, _, offset, _, _, size, memory, _ = entry
        if kind == 1:
            if size > memory or offset + size > len(data):
                raise ValueError("无效的 ELF 加载段")
            result.append((entry, data[max(64, offset):offset + size]))
    if len(result) == 2:
        raise ValueError("缺少 ELF 加载段")
    return result


QA_FILES = ("ng-scoped-isolation", "ng-avc-bridge", "ng-avc-probe", "ng-avc-packets",
            "ng-avc.mp4", "ng-avc.html", "ng-vulkan-transfer")


def check_inputs(read, audit, release):
    root = Path(__file__).resolve().parents[2]
    sources = {
        "ASL2/.stage/jniLibs": ["libngsession.so", "libngrendernode.so", "libnggbm.so", "libngisolation.so"],
        "ASL2/.stage/wayland-qa-jni": ["libdroiddeckwayland.so"],
        "ASL-Runtime-NG/runtime/inode/jniLibs": ["libng-hook.so", "libng-scoped.so", "libng-musl.so", "libng-sysv.so"],
        ("ASL-Drivers/.stage/turnip/video-audit" if audit else "ASL-Drivers/video/jniLibs"): ["libaslcodec.so"],
    }
    for folder, names in sources.items():
        for name in names:
            path = "arm64-v8a/" + name
            if loaded_image(read("lib/" + path)) != loaded_image((root / folder / path).read_bytes()):
                raise ValueError(f"APK 与本次暂存的加载段不同 {name}")
    # 防止本地桥和 APK 同时停在还没有高通逐帧借用及固定目标计数的旧版。
    codec = read("lib/arm64-v8a/libaslcodec.so")
    for marker in (b"NG verified gralloc NV12", b"NG gralloc output written=", b"NG byte output frames="):
        if marker not in codec:
            raise ValueError("请先运行 ASL-Drivers/video/build-bridge.ps1 重建视频桥")
    stage = root / "ASL-Drivers/.stage/turnip"
    for name in (() if release else QA_FILES):
        if read("assets/" + name) != (stage / "qa-assets" / name).read_bytes():
            raise ValueError(f"验收资产不一致 {name}")
    for folder, name in ((stage / "assets", "ng-drivers/turnip-render.so"),
                         (root / "ASL-Drivers/video/assets", "ng-video/libva-drm.so.2")):
        if read("assets/" + name) != (folder / name).read_bytes():
            raise ValueError(f"驱动组件不一致 {name}")
    print("NG、合成器和驱动加载段、视频组件与暂存输入一致")


def check(apk, inputs=False, audit=False, release=False):
    lib = "lib/arm64-v8a/"
    credits = "assets/third-party/dd-turnip/"
    with zipfile.ZipFile(apk) as package:
        def read(name):
            if package.namelist().count(name) != 1:
                raise ValueError(f"缺失或重复的 APK 条目 {name}")
            return package.read(name)

        # 既检查最终装入的文件，也核对元数据。只校验构建输入无法发现 strip、
        # 变体合并或旧的 JNI 构建缓存把已经验过的文件替换掉。
        meta = json.loads(read(credits + "meta.json"))
        digest = hashlib.sha256(read(lib + "libvulkan_freedreno.so")).hexdigest()
        if digest != meta["librarySha256"] or digest != (
                "7588ddef632b3143dd3575a2d854e1e26adc034b3397c7767e8e3faae573a4e0"):
            raise ValueError("Turnip ICD 与锁定版本不符")
        if (meta["platform"], meta["architecture"], meta["libc"]) != ("linux", "aarch64", "glibc"):
            raise ValueError("需要 Linux ARM64 glibc 驱动")
        for name in ("NOTICE", "LICENSES/GPL-3.0.txt", "LICENSES/mesa/MIT"):
            if not read(credits + name):
                raise ValueError(f"许可文件为空 {name}")
        props = read("assets/ng-drivers/turnip.properties").decode().splitlines()
        keys = dict(line.split("=", 1) for line in props if line and not line.startswith("#"))
        if (keys.get("renderDevice"), keys.get("dmaHeap"), keys.get("gallium")) != (
                "/dev/kgsl-3d0", "/dev/dma_heap/system", "zink") or "videoEnvironment" in keys:
            raise ValueError("高通设备清单不符")
        if keys.get("renderProvider") != "turnip-render.so":
            raise ValueError("缺少 KGSL 设备版本查询配置")
        if (keys.get("gbmDeviceChannel") != "true" or
                b"NG_SESSION_GBM\0" not in read(lib + "libngsession.so") or
                b"NG_GBM_DEVICE_CHANNEL\0" not in read(lib + "libnggbm.so")):
            raise ValueError("缺少设备级 GBM 显示缓冲协商")
        provider = read("assets/ng-drivers/turnip-render.so")
        if provider[16:20] != b"\x03\0\xb7\0" or any(x not in provider for x in (
                b"ng_render_version_v1\0", b"/dev/kgsl-3d0\0", b"libng-render.so.1\0")):
            raise ValueError("KGSL 查询库与客体 ABI 不符")
        if b"scope backend=seccomp-notify" not in read(lib + "libngsession.so"):
            raise ValueError("未打入 NG 受监督子树隔离兼容")
        if b"ASL_VA_RENDER_DEVICE" not in read("assets/ng-video/libva-drm.so.2"):
            raise ValueError("视频桥未绑定实际渲染设备")
        if b"__errno\0" in read(lib + "libnggbm.so"):
            raise ValueError("客体 GBM 库不能依赖 Android 的 __errno")
        for library in ("libnggbm.so", "libngrendernode.so", "libdroiddeckwayland.so"):
            data = read(lib + library)
            if not all(node in data for node in (b"/dev/kgsl-3d0\0", b"/dev/mali0\0")):
                raise ValueError(f"{library} 缺少设备支持，请重建 NG 和合成器")
        # 正式包使用相同的驱动及视频桥，但不能带跟踪桥、验收程序或片源。
        if release:
            if audit or any("assets/" + name in package.namelist() for name in QA_FILES):
                raise ValueError("正式包不能启用跟踪或携带验收资产")
        else:
            probe = read("assets/ng-vulkan-transfer")
            if b"/lib/ld-linux-aarch64.so.1\0" not in probe or b"libvulkan.so.1\0" not in probe:
                raise ValueError("缺少原生 Linux Vulkan 回读探针")
        if (b"NG targets frames=" in read(lib + "libaslcodec.so")) != audit:
            raise ValueError("固定目标跟踪开关与 APK 实际视频桥不一致")
        if inputs:
            check_inputs(read, audit, release)
        print("Turnip", meta["driverVersion"], digest)
    with apk.open("rb") as stream:
        print("APK", hashlib.file_digest(stream, "sha256").hexdigest())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--inputs", action="store_true", help="额外对照本地编译输入及相应变体的资产")
    parser.add_argument("--release", action="store_true", help="核验正式包，禁止打入验收资产和跟踪版视频桥")
    parser.add_argument("--video-audit", action="store_true", help="仅核验开启固定目标跟踪的独立调试包")
    args = parser.parse_args()
    check(args.apk, args.inputs, args.video_audit, args.release)
