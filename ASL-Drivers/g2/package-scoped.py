"""为受监督的图形会话组装 G2 驱动，输入原始 G2 包和离线构建输出目录。"""
import copy
import gzip
import hashlib
import os
import pathlib
import sys
import tarfile
import tempfile

base, output = map(pathlib.Path, sys.argv[1:])
gallium = output / "libgallium-26.3.2.so"
members = {"lib/libvulkan_g2.so": output / "libvulkan_g2_lazy.so",
           "lib/libgallium-26.3.2.so": gallium,
           "lib/libng-render.so.1": output / "libng-render.so.1"}
for src in members.values():
    with src.open("rb") as elf:
        header = elf.read(20)
        if header[:6] != b"\x7fELF\x02\x01" or header[16:] != b"\x03\x00\xb7\x00":
            raise RuntimeError(f"{src} 不是 AArch64 ELF 共享库")
        if src == gallium:
            image = elf.read()
            if not all(flag in image for flag in (b"libgallium-26.3.2.so", b"ZINK_SYNC_CACHE",
                                                   b"LP_NUM_THREADS")):
                raise RuntimeError("需要同时提供 Zink 同步缓存与 llvmpipe 的 Mesa 26.3.2")
bundle = output / "ng-space-driver.bundle"
if bundle.resolve() == base.resolve():
    raise RuntimeError("输入与输出不能相同")
with tempfile.TemporaryDirectory(dir=output) as tmp:
    candidate = pathlib.Path(tmp) / bundle.name
    with (tarfile.open(base) as original, candidate.open("wb") as raw,
          gzip.GzipFile(filename="", mode="wb", fileobj=raw, mtime=0, compresslevel=3) as stream,
          tarfile.open(fileobj=stream, mode="w") as dest):
        seen = set()
        for item in original:
            path = item.name.removeprefix("./")
            if path in seen or path in ("lib/libng-render.so.1", "lib/dri/swrast_dri.so"):
                raise RuntimeError(f"需要未组装的基础包，检测到重复组件 {path}")
            seen.add(path)
            if path in members:
                continue
            dest.addfile(item, original.extractfile(item) if item.isfile() else None)
            if path == "lib/dri/zink_dri.so":
                # Mesa's DRIL exports both entry points. The component store
                # disallows symlinks, so package the same loader a second time.
                with original.extractfile(item) as data:
                    loader = data.read()
                if not all(b"__driDriverGetExtensions_" + name in loader
                           for name in (b"zink", b"swrast")):
                    raise RuntimeError("DRI 加载器缺少 Zink 或 swrast 入口")
                extra = copy.copy(item)
                extra.name = "lib/dri/swrast_dri.so"
                dest.addfile(extra, original.extractfile(item))
        if not {"lib/libvulkan_g2.so", "lib/libgallium-26.3.2.so", "lib/dri/zink_dri.so"} <= seen:
            raise RuntimeError("输入包不是预期的 G2 与 Mesa 组合")
        for path, src in members.items():
            info = tarfile.TarInfo(path)
            info.size = src.stat().st_size
            info.mode = 0o755
            with src.open("rb") as data:
                dest.addfile(info, data)
    os.replace(candidate, bundle)
with bundle.open("rb") as data:
    print(hashlib.file_digest(data, "sha256").hexdigest())
