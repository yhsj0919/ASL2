"""离线编译 Turnip 客体版本查询库及可选的 Android KGSL 真机探针。"""
import argparse
import hashlib
import os
from pathlib import Path
import runpy
import shutil
import subprocess
import tempfile


# 复用动态 glibc 探针的本地 ARM64 头文件、启动对象和逐包 SHA-256 校验。
PROBE = runpy.run_path(str(Path(__file__).with_name("build-probe.py")))
STAGE, LIB, GCC = (PROBE[key] for key in ("STAGE", "LIB", "GCC"))
SOURCE = Path(__file__).resolve().with_name("kgsl-version.c")
SONAME = "libng-render.so.1"
CFLAGS = ["-std=gnu11", "-O2", "-Wall", "-Wextra", "-Werror"]


def publish(binary, dest, required, forbidden):
    data = binary.read_bytes()
    if (data[:6] != b"\x7fELF\x02\x01" or data[16:20] != b"\x03\0\xb7\0" or
            any(name.encode() + b"\0" not in data for name in required) or
            any(name.encode() + b"\0" in data for name in forbidden)):
        raise ValueError(f"KGSL 产物 ABI 不正确 {binary}")
    dest.parent.mkdir(parents=True, exist_ok=True)
    dest.write_bytes(data)
    dest.chmod(0o755)
    print(dest, hashlib.sha256(data).hexdigest())


def build(args):
    STAGE.mkdir(parents=True, exist_ok=True)
    resource = subprocess.check_output([args.clang, "-print-resource-dir"], text=True).strip()
    with tempfile.TemporaryDirectory(dir=STAGE) as work:
        root = Path(work)
        PROBE["prepare"](root, None)
        subprocess.run([
            args.clang, "--target=aarch64-linux-gnu", *CFLAGS, "-fPIC", "-nostdinc",
            "-isystem", Path(resource) / "include", "-isystem", "usr/include/aarch64-linux-gnu",
            "-isystem", "usr/include", "-c", SOURCE, "-o", "kgsl.o",
        ], cwd=root, check=True)
        subprocess.run([
            args.lld, "-m", "aarch64linux", "-shared", "-soname", SONAME,
            "--build-id=sha1", "-z", "defs", "-z", "relro", "-z", "now", "-z", "noexecstack",
            f"{LIB}/crti.o", f"{GCC}/crtbeginS.o", "kgsl.o", f"{LIB}/libc.so.6",
            f"{LIB}/libc_nonshared.a", f"{GCC}/libgcc.a", "--as-needed",
            f"{LIB}/ld-linux-aarch64.so.1", f"{GCC}/crtendS.o", f"{LIB}/crtn.o",
            "-o", SONAME,
        ], cwd=root, check=True)
        publish(root / SONAME, STAGE / "assets/ng-drivers/turnip-render.so",
                [SONAME, "ng_render_version_v1", "libc.so.6", "/dev/kgsl-3d0"],
                ["libc.so", "/system/bin/linker64", "main"])

        # 只在明确请求时使用 NDK。探针在 assets 外，不能混入客体运行库。
        if args.qa:
            ndk = args.ndk or Path(os.environ["ANDROID_HOME"]) / "ndk/30.0.16248370"
            prebuilt = ndk / "toolchains/llvm/prebuilt"
            compilers = list(prebuilt.glob("*/bin/clang.exe" if os.name == "nt" else "*/bin/clang"))
            if len(compilers) != 1:
                raise ValueError(f"未找到唯一 NDK clang {prebuilt}")
            subprocess.run([
                compilers[0].absolute(), "--target=aarch64-linux-android26", *CFLAGS,
                "-fPIE", "-pie", "-DNG_KGSL_QA", "-Wl,-z,relro,-z,now,-z,noexecstack",
                SOURCE, "-o", "qa-kgsl",
            ], cwd=root, check=True)
            publish(root / "qa-kgsl", STAGE / "qa-kgsl",
                    ["libc.so", "/system/bin/linker64", "/dev/kgsl-3d0"], ["libc.so.6", SONAME])


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--qa", action="store_true", help="同时生成使用相同查询接口的 Android 探针")
    cli.add_argument("--ndk", type=Path, default=os.environ.get("ANDROID_NDK_HOME"))
    cli.add_argument("--clang", default="clang")
    cli.add_argument("--lld", default=shutil.which("ld.lld") or "ld.lld")
    build(cli.parse_args())
