"""离线暂存 Android vtest 宿主和单版 Linux ARM64 Venus ICD，或逐项核验最终 APK。"""
import argparse
import hashlib
import os
from pathlib import Path
import tempfile
import zipfile


HERE = Path(__file__).resolve().parent
STAGE = HERE.parent / ".stage" / "venus"
ARCHIVE = HERE.parents[1] / "ASL-Runtime-NG/archive/ASL2/app/src/main"
JNI = "jniLibs/arm64-v8a/"
PROPS = "assets/ng-drivers/venus.properties"
MESA = "assets/asl-components/g2-mesa.bundle"
MESA_SUM = "assets/asl-components/g2.sha256"
HOST = ("libepoxy.so", "libvirgl_test_server.so", "libvirgl_render_server.so", "libvirglrenderer.so")
VERSION = "26.3.2"
ICD = "libvulkan_virtio.so"


def checksums():
    expected = {}
    for line in (HERE / "sha256sums.txt").read_text(encoding="ascii").splitlines():
        digest, name = line.split("  ")
        if name in expected or len(digest) != 64 or len(bytes.fromhex(digest)) != 32:
            raise ValueError(f"无效的 Venus 摘要记录 {name}")
        expected[name] = digest
    if set(expected) != {JNI + name for name in (*HOST, ICD)} | {PROPS, MESA, MESA_SUM}:
        raise ValueError("Venus 清单与驱动列表不一致")
    return expected


def properties(expected):
    # 1.4.363 是实例接口版本，硬件能力由宿主协商。
    lines = [f"version={VERSION}", f"icd={ICD}", "apiVersion=1.4.363",
             f"sha256={expected[JNI + ICD]}", "hostLibraries=" + ",".join(HOST)]
    return ("\n".join(lines) + "\n").encode("ascii")


def verify(files, expected):
    for name, digest in expected.items():
        data = files[name]
        if hashlib.sha256(data).hexdigest() != digest:
            raise ValueError(f"Venus 摘要不符 {name}")
        if name.startswith(JNI) and (data[:6] != b"\x7fELF\x02\x01" or data[18:20] != b"\xb7\0"):
            raise ValueError(f"需要小端 ARM64 ELF {name}")
    if files[MESA_SUM] != (expected[MESA] + "\n").encode("ascii"):
        raise ValueError("共享 Mesa 与 NG 组件索引不匹配")
    if files[PROPS] != properties(expected):
        raise ValueError("Venus 版本清单未对应随包 ICD")
    required = (f"Mesa {VERSION}".encode(), b"VTEST_SOCKET_NAME\0", b"VN_DEBUG\0",
                b"vk_icdGetInstanceProcAddr\0", b"libudev.so.1\0", b"libc.so.6\0")
    if not all(marker in files[JNI + ICD] for marker in required):
        raise ValueError(f"Venus 客体 ICD 接口不符 {ICD}")
    for name, markers in {
        HOST[1]: (b"/system/bin/linker64\0", b"venus\0", b"no-virgl\0", b"socket-path\0",
                  b"RESOURCE_IMPORT_DMABUF\0"),
        HOST[2]: (b"/system/bin/linker64\0", b"libvulkan.so\0"),
        HOST[3]: (b"RENDER_SERVER_EXEC_PATH\0", b"libepoxy.so\0"),
    }.items():
        if not all(marker in files[JNI + name] for marker in markers):
            raise ValueError(f"Venus 宿主接口不符 {name}")


def from_archives(archive, mesa, expected):
    files = {JNI + name: (archive / JNI / name).read_bytes() for name in HOST}
    files[JNI + ICD] = (archive / "assets/runtime/gpu/venus" / ICD).read_bytes()
    files[PROPS] = properties(expected)
    # 仅覆盖独立验收变体的共享 Mesa 和摘要，让正式构建仍读取原先核准的组件。
    files[MESA] = mesa.read_bytes()
    files[MESA_SUM] = (expected[MESA] + "\n").encode("ascii")
    return files


def stage(files):
    # 在进入 Gradle 的目录之外完成所有检查和准备。已存在的不同版本留给构建者确认，
    # 防止误用旧组件或将调试库混入应用。不会写入归档和旧项目。
    if STAGE.resolve() != STAGE:
        raise ValueError("Venus 暂存目录不能指向其他位置")
    if STAGE.exists():
        existing = {p.relative_to(STAGE).as_posix(): p.read_bytes()
                    for p in STAGE.rglob("*") if p.is_file()}
        if existing != files:
            raise ValueError(f"已有暂存与锁定版本不一致，请检查 {STAGE}")
        return
    STAGE.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=STAGE.parent, prefix="venus-") as temp:
        bundle = Path(temp) / "bundle"
        for name, data in files.items():
            dest = bundle / name
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.write_bytes(data)
        os.rename(bundle, STAGE)


def from_apk(path, expected):
    # 只读锁定路径，全量核验后才暂存。不要直接解压 APK 或带入其他变体的文件。
    files = {}
    with zipfile.ZipFile(path) as apk:
        drivers = [n for n in apk.namelist() if n.startswith("lib/arm64-v8a/libvulkan_virtio")]
        if drivers != ["lib/arm64-v8a/" + ICD]:
            raise ValueError("APK 必须且只能包含当前 Venus ICD")
        for name in expected:
            entry = name.replace("jniLibs/", "lib/", 1)
            if apk.namelist().count(entry) != 1:
                raise ValueError(f"APK 缺失或重复条目 {entry}")
            with apk.open(entry) as stream:
                files[name] = stream.read((72 if name == MESA else 8) * 1024 * 1024)
                if stream.read(1):
                    raise ValueError(f"Venus 组件超出当前制品大小上限 {entry}")
    return files


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--archive", type=Path, default=ARCHIVE, help="归档 app/src/main 目录")
    parser.add_argument("--mesa", type=Path, default=HERE.parents[1] / ".stage/venus/shared.bundle",
                        help="修正非 DRM 设备 KMS 句柄查询的共享 Mesa 包")
    source = parser.add_mutually_exclusive_group()
    source.add_argument("--verify-apk", type=Path, help="只核验 APK，无需归档输入")
    source.add_argument("--from-apk", type=Path, help="从已保留的同版本验收 APK 恢复暂存")
    args = parser.parse_args()
    try:
        digests = checksums()
        apk = args.verify_apk or args.from_apk
        bundle = from_apk(apk, digests) if apk else from_archives(args.archive, args.mesa, digests)
        verify(bundle, digests)
        if not args.verify_apk:
            stage(bundle)
        print("Venus", VERSION, "Android 宿主、客体 ICD 及清单核验通过", args.verify_apk or STAGE)
    except (ValueError, OSError, zipfile.BadZipFile) as exc:
        parser.exit(1, f"{exc}\n")
