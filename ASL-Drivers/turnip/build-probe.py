"""离线交叉编译 Linux AArch64 验收探针。需要 Python 3.14、bsdtar、Clang 和 LLD。"""
import argparse
import hashlib
import io
from pathlib import Path
import shutil
import subprocess
import tarfile
import tempfile


DRIVERS = Path(__file__).resolve().parents[1]
POOL = DRIVERS.parent / "ASL-Runtime-NG/archive/baseline/apt/ubuntu-build-repo/pool/main"
STAGE = DRIVERS / ".stage/turnip"
DEBS = {
    "g/glibc/libc6-dev_2.43-2ubuntu2.8_arm64.deb": "d2a8ba8139f4a18bfd733ea466517bb8277ff44c2630644f40f08d9b2611a8e1",
    "g/glibc/libc6_2.43-2ubuntu2.8_arm64.deb": "b23119756edae3d5364d6856711aa37fd6efff0fa00087b2d7b4734f312e74cc",
    "g/gcc-15/libgcc-15-dev_15.2.0-16ubuntu1_arm64.deb": "d088c97ff459ab243eb369666dfc43b92f278556e45d72c2def4d7657d728fe4",
}
KERNEL_HEADERS = {
    "l/linux/linux-libc-dev_7.0.0-48.48_arm64.deb": "91d24cb6a39ea9cf976822de0efa1fea7b32db9b76af5c74693e3f812f5a32ad",
}
VULKAN_HEADERS = {
    "v/vulkan-loader/libvulkan-dev_1.4.341.0-1_arm64.deb": "4c7f5476d82a6da08311d71fe3ae367271ca17c909374821e1cbc1b9c883d6ef",
}
LOADER_DIGEST = "a285287dc66e5d7de173b2ecca3c1346ac63bbb8be08fa839b5d3920f27d68d0"
LIB = "usr/lib/aarch64-linux-gnu"
GCC = "usr/lib/gcc/aarch64-linux-gnu/15"
INTERPRETER = "/lib/ld-linux-aarch64.so.1"


def prepare(root, bundle):
    # Linux 客体需要 glibc 的启动文件与解释器。Windows 只提供编译器，不能混入 Android Bionic。
    required = {f"{LIB}/{name}" for name in ("Scrt1.o", "crti.o", "crtn.o",
                                             "libc_nonshared.a", "libc.so.6", "ld-linux-aarch64.so.1")}
    required.update(f"{GCC}/{name}" for name in ("crtbeginS.o", "crtendS.o", "libgcc.a"))
    packages = DEBS | (KERNEL_HEADERS if bundle is None else VULKAN_HEADERS)
    for package, digest in packages.items():
        src = POOL / package
        if hashlib.sha256(src.read_bytes()).hexdigest() != digest:
            raise ValueError(f"离线依赖校验失败 {src}")
        compressed = subprocess.check_output(["tar", "-xOf", src, "data.tar.zst"])
        with tarfile.open(fileobj=io.BytesIO(compressed), mode="r|zst") as archive:
            for item in archive:
                name = item.name.removeprefix("./")
                if not item.isfile() or not (name in required or
                        (name.startswith("usr/include/") and name.endswith(".h"))):
                    continue
                out = root / name
                out.parent.mkdir(parents=True, exist_ok=True)
                out.write_bytes(archive.extractfile(item).read())
                required.discard(name)
    if required:
        raise ValueError(f"缺少启动文件 {sorted(required)}")
    if bundle is None:
        return

    # 只借用共享的 Vulkan loader。设备选择由 NG 在运行时绑定的 ICD 决定。
    with tarfile.open(bundle, "r|*") as archive:
        for item in archive:
            if item.isfile() and item.name.removeprefix("./") == "lib/libvulkan.so.1":
                loader = archive.extractfile(item).read()
                if hashlib.sha256(loader).hexdigest() != LOADER_DIGEST:
                    raise ValueError("Vulkan loader 校验失败")
                (root / "libvulkan.so.1").write_bytes(loader)
                return
    raise ValueError("共享组件缺少 libvulkan.so.1")


def build(args):
    STAGE.mkdir(parents=True, exist_ok=True)
    # 仅调试包对照。使用完全相同的 isolation_probe.c 和断言，改用普通应用的
    # 动态 glibc 入口，以便分别区分静态进程启动失败和子域策略本身失败。
    if args.isolation:
        dest = STAGE / "qa-assets/ng-scoped-isolation"
        source = DRIVERS.parent / "ASL-Runtime-NG/runtime/android/isolation_probe.c"
        extra = []
    else:
        dest = STAGE / "qa-assets/ng-vulkan-transfer"
        source = DRIVERS / "g2/vulkan-transfer.c"
        extra = ["libvulkan.so.1"]
    dest.parent.mkdir(exist_ok=True)
    resources = subprocess.check_output([args.clang, "-print-resource-dir"], text=True).strip()
    with tempfile.TemporaryDirectory(dir=STAGE) as work:
        root = Path(work)
        prepare(root, None if args.isolation else args.bundle)
        subprocess.run([
            args.clang, "--target=aarch64-linux-gnu", "-std=gnu11", "-O2", "-Wall", "-fPIE",
            "-nostdinc", "-isystem", Path(resources) / "include",
            "-isystem", "usr/include/aarch64-linux-gnu", "-isystem", "usr/include",
            "-c", source, "-o", "probe.o",
        ], cwd=root, check=True)
        subprocess.run([
            args.lld, "-m", "aarch64linux", "-pie", "--dynamic-linker", INTERPRETER,
            "--build-id=sha1", "-z", "relro", "-z", "now", "-z", "noexecstack",
            f"{LIB}/Scrt1.o", f"{LIB}/crti.o", f"{GCC}/crtbeginS.o", "probe.o",
            *extra, f"{LIB}/libc.so.6", f"{LIB}/libc_nonshared.a",
            f"{GCC}/libgcc.a", "--as-needed", f"{LIB}/ld-linux-aarch64.so.1",
            f"{GCC}/crtendS.o", f"{LIB}/crtn.o", "-o", "probe",
        ], cwd=root, check=True)
        data = (root / "probe").read_bytes()
        required = [INTERPRETER, "libc.so.6", "__libc_start_main", *extra]
        if args.isolation:
            required.append("--scoped-children")
        if (data[:6] != b"\x7fELF\x02\x01" or data[16:20] != b"\x03\0\xb7\0" or
                any(name.encode() + b"\0" not in data for name in required)):
            raise ValueError("探针启动 ABI 无效")
        # 在输出目录新建文件，避免 Windows 临时目录的私有 ACL 随移动保留到成品。
        dest.write_bytes(data)
        dest.chmod(0o755)
    print(dest, hashlib.sha256(data).hexdigest())


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--isolation", action="store_true", help="只生成动态 glibc 隔离探针")
    cli.add_argument("--bundle", type=Path, default=DRIVERS / ".stage/g2/ng-space-driver.bundle")
    cli.add_argument("--clang", default="clang")
    cli.add_argument("--lld", default=shutil.which("ld.lld") or "ld.lld")
    build(cli.parse_args())
