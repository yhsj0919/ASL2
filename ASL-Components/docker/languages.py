"""Build an offline ARM64 smoke image with independently selectable entrypoints."""
import hashlib
import json
from pathlib import Path, PurePosixPath
import tarfile
import sys
from busybox import archive

NAMES = ("ng-c", "ng-cpp", "ng-lua", "ng-go", "python3.14", "perl")


def build(root, ubuntu):
    entries = {n: (root / n).read_bytes() for n in NAMES}
    ld = "lib/ld-linux-aarch64.so.1"
    libdir = "usr/lib/aarch64-linux-gnu/"
    with tarfile.open(ubuntu) as src:
        for lib in ("libc.so.6", "libm.so.6", "libz.so.1", "libcrypt.so.1", "ld-linux-aarch64.so.1"):
            info = src.getmember(libdir + lib)
            if info.issym():
                info = src.getmember(str(PurePosixPath(info.name).parent / info.linkname))
            entries[ld if lib.startswith("ld-linux") else libdir + lib] = src.extractfile(info).read()
    entries[libdir + "libexpat.so.1"] = (root / "libexpat.so.1").read_bytes()
    with tarfile.open(root / "stdlib.tar") as stdlib:
        for file in stdlib:
            if file.isfile() and file.name.endswith(".py") and PurePosixPath(file.name).parent.as_posix() in ("usr/lib/python3.14", "usr/lib/python3.14/encodings", "usr/lib/python3.14/collections", "usr/lib/python3.14/re"):
                entries[file.name] = stdlib.extractfile(file).read()
    if "usr/lib/python3.14/encodings/__init__.py" not in entries:
        raise ValueError("missing Python encodings")
    layer = archive(entries, executable=(*NAMES, ld))
    config = json.dumps({
        "architecture": "arm64", "os": "linux",
        "config": {"Entrypoint": ["/ng-c"], "User": "1000:1000",
                   "Env": ["PYTHONHOME=/usr", "PYTHONDONTWRITEBYTECODE=1"]},
        "rootfs": {"type": "layers", "diff_ids": ["sha256:" + hashlib.sha256(layer).hexdigest()]},
    }, separators=(",", ":")).encode()
    manifest = [{"Config": "config.json", "RepoTags": ["localhost/asl-ng-langs:1"],
                 "Layers": ["layer.tar"]}]
    print("image=sha256:" + hashlib.sha256(config).hexdigest())
    return archive({"manifest.json": json.dumps(manifest).encode(), "config.json": config,
                    "layer.tar": layer})


if __name__ == "__main__":
    contents = build(Path(sys.argv[1]), Path(sys.argv[3]))
    with Path(sys.argv[2]).open("xb") as f:
        f.write(contents)
    print(hashlib.sha256(contents).hexdigest())
