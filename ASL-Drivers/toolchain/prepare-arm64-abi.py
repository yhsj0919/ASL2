"""从固定 Debian 13 ARM64 离线包提取链接输入和共享驱动的运行库。"""
import argparse
import hashlib
import io
from pathlib import Path
import tarfile
import tempfile

PACKAGES = {
    "libc6_2.41-12+deb13u5_arm64.deb": (
        "0966fc3da1a26cc57647c68b5736f791b6e7eb498173a7993f63b6c89b4ed4f5", "libm.so.6"),
    "libedit2_3.1-20250104-1_arm64.deb": (
        "496c31df89fac9cb7e98102fcc21daf887376dcd9914f6322c86dd5bd4360ff1", "libedit.so.2"),
    "libtinfo6_6.5+20250216-2_arm64.deb": (
        "2a747f7fff3c2347c357387a7133df997410f07ba1b1df1a1461a97bd7fbc2fc", "libtinfo.so.6"),
}


def payload(package: Path, expected: str) -> bytes:
    data = package.read_bytes()
    if hashlib.sha256(data).hexdigest() != expected:
        raise ValueError(f"离线依赖校验失败 {package.name}")
    # Read the ar container directly so the same build works on Windows and Linux.
    if not data.startswith(b"!<arch>\n"):
        raise ValueError(package.name)
    pos = 8
    while pos + 60 <= len(data):
        header = data[pos:pos + 60]
        size = int(header[48:58])
        pos += 60
        if header[58:] != b"\x60\n" or size < 0 or pos + size > len(data):
            raise ValueError(package.name)
        if header[:16].rstrip(b" /") == b"data.tar.xz":
            return data[pos:pos + size]
        pos += size + size % 2
    raise ValueError(f"{package.name} 缺少 data.tar.xz")


def prepare(pool: Path, output: Path) -> None:
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent) as tmp:
        staging = Path(tmp) / "abi"
        staging.mkdir()
        for name, (digest, library) in PACKAGES.items():
            package = name.split("_")[0]
            with tarfile.open(fileobj=io.BytesIO(payload(pool / name, digest)), mode="r:xz") as archive:
                # Resolve Debian's SONAME symlinks inside the tar, never on the host.
                binary = archive.extractfile(f"./usr/lib/aarch64-linux-gnu/{library}").read()
                notice = archive.extractfile(f"./usr/share/doc/{package}/copyright").read()
            (staging / library).write_bytes(binary)
            (staging / f"{package}.copyright").write_bytes(notice)
            print(hashlib.sha256(binary).hexdigest(), library)
        if output.is_symlink():
            raise ValueError(f"输出目录不能是链接 {output}")
        if output.exists():
            for src in staging.iterdir():
                dest = output / src.name
                if dest.is_symlink() or not dest.is_file() or src.read_bytes() != dest.read_bytes():
                    raise ValueError(f"已有目录内容不一致，请换用空路径 {output}")
            return
        staging.rename(output)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("pool", type=Path, help="三个已固定的 deb 所在目录")
    parser.add_argument("output", type=Path, help="新建的 ASL_ARM64_ABI_DIR 目录")
    args = parser.parse_args()
    prepare(args.pool, args.output)
