"""从 DD-Turnip 官方 ZIP 或已锁定的本地 Ubuntu 归档准备 Linux ARM64 客体驱动。"""
import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import tarfile
import uuid
import zipfile


# 官方输入来自 DroidDeck c6169cba 的 tools/ubuntu/base.env。旧的 Ubuntu
# 离线镜像也带有同一份 ICD。两条路径都校验外层归档和最终库，不执行镜像脚本。
INPUTS = {
    "81db74cff1bf6568581cfd79203bec22f48856006aeac09e9e0a3eb3f9416fc1": "DD-Turnip-v0.3.4.zip",
    "861901e4b8a9009047df3d684705fc6d1b331a1b78ba48ec8b78e32d89a4558e": "ubuntu-r2-asl.tar.zst",
}
LIB = "libvulkan_freedreno.so"
LIB_SHA256 = "7588ddef632b3143dd3575a2d854e1e26adc034b3397c7767e8e3faae573a4e0"
STAGE = Path(__file__).resolve().parents[1] / ".stage" / "turnip"
NOTICES = Path("assets/third-party/dd-turnip")


def selected(name, is_zip):
    # Android 显示驱动与 Linux 客体库的 ABI 不同。这里仅选 Linux 文件与版权文本。
    name = name.removeprefix("./")
    if is_zip:
        if name == "linux/" + LIB:
            return LIB
        if name == "linux/meta.json":
            return "meta.json"
    else:
        if name == "usr/lib/aarch64-linux-gnu/" + LIB:
            return LIB
        if not name.startswith("usr/share/licenses/dd-turnip/"):
            return None
        name = name.removeprefix("usr/share/licenses/dd-turnip/")
        if name == "meta.json":
            return name
    if name == "NOTICE" or name.startswith("LICENSES/"):
        if "\\" in name or ":" in name or ".." in PurePosixPath(name).parts:
            raise ValueError(f"归档路径不合法 {name}")
        return name
    return None


def read_files(source):
    with source.open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
        label = INPUTS.get(digest)
        if not label:
            raise ValueError(f"输入 SHA-256 未锁定 {digest}")
        print("输入", label, digest)
        stream.seek(0)
        if label.endswith(".zip"):
            with zipfile.ZipFile(stream) as archive:
                for item in archive.infolist():
                    name = selected(item.filename, True)
                    if name and not item.is_dir():
                        yield name, archive.read(item)
        else:
            if "zst" not in tarfile.TarFile.OPEN_METH:
                raise RuntimeError("读取 .tar.zst 需要 Python 3.14 或更高版本")
            with tarfile.open(fileobj=stream, mode="r|zst") as archive:
                for item in archive:
                    name = selected(item.name, False)
                    if name and item.isfile():
                        yield name, archive.extractfile(item).read()


def prepare(source):
    files = {}
    for name, data in read_files(source):
        if name in files or not data:
            raise ValueError(f"组件重复或为空 {name}")
        files[name] = data
    missing = {LIB, "NOTICE", "meta.json", "LICENSES/GPL-3.0.txt", "LICENSES/mesa/MIT"} - files.keys()
    if missing:
        raise ValueError(f"组件不完整 {sorted(missing)}")
    meta = json.loads(files["meta.json"])
    expected = dict(platform="linux", architecture="aarch64", libc="glibc",
                    driverVersion="DD-Turnip-v0.3.4", libraryName=LIB, librarySha256=LIB_SHA256)
    if any(meta.get(key) != value for key, value in expected.items()) or (
            hashlib.sha256(files[LIB]).hexdigest() != LIB_SHA256):
        raise ValueError("Linux ICD 或元数据不匹配")

    # 先检查全部目标。重复执行只补齐缺项，绝不把不同版本的文件混入旧组件。
    pending = {}
    for name, data in files.items():
        dest = STAGE / (Path(name) if name == LIB else NOTICES / name)
        if not dest.resolve().is_relative_to(STAGE.resolve()) or dest.is_symlink():
            raise ValueError(f"目标路径不合法 {dest}")
        if not dest.exists():
            pending[dest] = data
        elif dest.read_bytes() != data:
            raise ValueError(f"目标内容有差异，保留现有文件 {dest}")
    for dest, data in pending.items():
        dest.parent.mkdir(parents=True, exist_ok=True)
        tmp = dest.with_name(f".{dest.name}.{uuid.uuid4().hex}.tmp")
        try:
            with tmp.open("xb") as output:
                output.write(data)
            os.replace(tmp, dest)
        finally:
            tmp.unlink(missing_ok=True)
    print("Linux ICD", STAGE / LIB, LIB_SHA256)
    print("随包材料", STAGE / NOTICES, len(files) - 1, "项，本次写入", len(pending), "项")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path, help=" 或 ".join(INPUTS.values()))
    prepare(parser.parse_args().archive)
