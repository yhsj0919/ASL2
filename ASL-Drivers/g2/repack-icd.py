"""单独替换已有组件的 G2 ICD 或共享 Gallium，保留其余文件和版权材料。"""
import argparse
import gzip
import hashlib
import pathlib
import tarfile
import uuid
from contextlib import closing

ICD = "lib/libvulkan_g2.so"
GALLIUM = "lib/libgallium-26.3.2.so"
REQUIRED = {"g2.json", "egl.json", "lib/libEGL.so.1", GALLIUM, ICD}


def repack(base, library, output, *, gallium=False):
    if output.resolve() in (base.resolve(), library.resolve()):
        raise ValueError("候选包不得覆盖输入")
    image = library.read_bytes()
    target = GALLIUM if gallium else ICD
    symbols = ((b"libgallium-26.3.2.so", b"ZINK_SYNC_CACHE", b"LP_NUM_THREADS",
                b"/dev/mali0", b"/dev/kgsl-3d0") if gallium else (
                b"vk_icdGetInstanceProcAddr", b"PANVK_KBASE_GPU_WAIT",
                b"PANVK_G2_PC_NIR", b"PANVK_POOL_FLUSH_USED", b"NG_WSI_FIFO_IMAGES"))
    if (image[:6] != b"\x7fELF\x02\x01" or image[16:20] != b"\x03\0\xb7\0" or
            any(symbol + b"\0" not in image for symbol in symbols)):
        raise ValueError(f"需要已合入补丁的 ARM64 Linux 组件 {target}")

    seen = set()
    output.parent.mkdir(parents=True, exist_ok=True)
    # Windows 上 TemporaryDirectory 的仅属主 ACL 会跟随文件移动，使下一步
    # Gradle 无法以不同的构建身份读取。沿用输出目录的权限并在同一卷原子替换。
    candidate = output.with_name(f".{output.name}.{uuid.uuid4().hex}.tmp")
    try:
        with (tarfile.open(base) as source, candidate.open("xb") as raw,
              gzip.GzipFile(filename="", mode="wb", fileobj=raw, mtime=0, compresslevel=3) as stream,
              tarfile.open(fileobj=stream, mode="w|") as dest):
            for item in source:
                name = pathlib.PurePosixPath(item.name)
                if (name.is_absolute() or ".." in name.parts or str(name) in seen
                        or not (item.isfile() or item.isdir())):
                    raise ValueError(f"基础包条目无效或重复 {name}")
                seen.add(str(name))
                if str(name) == target and item.isfile():
                    item.size = len(image)
                    with library.open("rb") as data:
                        dest.addfile(item, data)
                elif item.isfile():
                    with closing(source.extractfile(item)) as data:
                        dest.addfile(item, data)
                elif str(name) in REQUIRED:
                    raise ValueError(f"基础包缺少文件 {name}")
                else:
                    dest.addfile(item)
        if REQUIRED - seen:
            raise ValueError(f"基础包缺少文件 {sorted(REQUIRED - seen)}")
        candidate.replace(output)
    finally:
        candidate.unlink(missing_ok=True)
    print(target, hashlib.sha256(image).hexdigest())
    with output.open("rb") as data:
        print("bundle", hashlib.file_digest(data, "sha256").hexdigest())


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--gallium", action="store_true", help="替换 Zink 所在的 Gallium，保留原版 ICD")
    for arg in ("base", "library", "output"):
        cli.add_argument(arg, type=pathlib.Path)
    args = cli.parse_args()
    repack(args.base, args.library, args.output, gallium=args.gallium)
