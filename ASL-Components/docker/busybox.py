#!/usr/bin/env python3
"""Make a local docker-load archive with Debian's unmodified static BusyBox."""
import hashlib
import io
import json
from pathlib import Path
import sys
import tarfile
from prepare import data_archive, checksum

# https://packages.debian.org/trixie/arm64/busybox-static/download
DEB = "https://deb.debian.org/debian/pool/main/b/busybox/busybox-static_1.37.0-6+b9_arm64.deb"
SHA256 = "c833be48abfa16bc19c4966ec93e289ff1ce5d2f1476cad3a57bd105378cd15c"
TAG = "localhost/asl-ng-busybox:1"


def archive(entries, executable=()):
    output = io.BytesIO()
    with tarfile.open(fileobj=output, mode="w", format=tarfile.USTAR_FORMAT) as tar:
        for name, data in entries.items():
            meta = tarfile.TarInfo(name)
            meta.mode = 0o755 if name == "busybox" or name in executable else 0o644
            meta.size = len(data)
            tar.addfile(meta, io.BytesIO(data))
    return output.getvalue()


def build(package):
    if checksum(package) != SHA256:
        raise ValueError("Unexpected busybox-static package")
    with tarfile.open(fileobj=data_archive(package)) as pkg:
        binary = pkg.extractfile("./usr/bin/busybox").read()
    layer = archive({"busybox": binary, "sample.txt": b"NG-BUSYBOX-READ-OK\n"})
    config = json.dumps({
        "architecture": "arm64", "os": "linux",
        "config": {"Entrypoint": ["/busybox"], "Cmd": ["echo", "NG-BUSYBOX-OK"],
                   "User": "1000:1000"},
        "rootfs": {"type": "layers", "diff_ids": ["sha256:" + hashlib.sha256(layer).hexdigest()]},
    }, separators=(",", ":")).encode()
    manifest = [{"Config": "config.json", "RepoTags": [TAG], "Layers": ["layer.tar"]}]
    print("image=sha256:" + hashlib.sha256(config).hexdigest())
    return archive({"manifest.json": json.dumps(manifest).encode(), "config.json": config,
                    "layer.tar": layer})


if __name__ == "__main__":
    contents = build(Path(sys.argv[1]))
    with Path(sys.argv[2]).open("xb") as f:
        f.write(contents)
    print(hashlib.sha256(contents).hexdigest(), len(contents))
