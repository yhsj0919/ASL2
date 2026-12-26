#!/usr/bin/env python3
"""Build a tiny network-free ARM64 OCI image. No base image or package manager."""
from pathlib import Path
import hashlib
import io
import json
import os
import subprocess
import sys
import tarfile
import tempfile

TAG = "localhost/asl-ng-hello:1"
SOURCE = r"""
.text
.globl _start
_start:
    mov x0, #1
    adr x1, message
    mov x2, #16
    mov x8, #64
    svc #0
    cmp x0, #16
    cset x0, ne
    mov x8, #93
    svc #0
message:
    .ascii "ASL-NG-OCI-OK-1\n"
"""


def archive(entries):
    data = io.BytesIO()
    with tarfile.open(fileobj=data, mode="w", format=tarfile.USTAR_FORMAT) as out:
        for name, value in entries.items():
            item = tarfile.TarInfo(name)
            item.mode = 0o755 if name == "hello" else 0o644
            item.size = len(value)
            out.addfile(item, io.BytesIO(value))
    return data.getvalue()


def encode(obj):
    return json.dumps(obj, sort_keys=True, separators=(",", ":")).encode()


def build(elf):
    if elf[:6] != b"\x7fELF\x02\x01" or elf[18:20] != b"\xb7\x00":
        raise ValueError("expected ARM64 Linux ELF")
    files = {"oci-layout": encode({"imageLayoutVersion": "1.0.0"})}

    def blob(kind, data):
        digest = hashlib.sha256(data).hexdigest()
        files["blobs/sha256/" + digest] = data
        return {"mediaType": "application/vnd.oci.image." + kind,
                "digest": "sha256:" + digest, "size": len(data)}

    layer = blob("layer.v1.tar", archive({"hello": elf}))
    config = blob("config.v1+json", encode({
        "architecture": "arm64", "os": "linux",
        "config": {"Entrypoint": ["/hello"], "User": "1000:1000"},
        "rootfs": {"type": "layers", "diff_ids": [layer["digest"]]},
    }))
    manifest = blob("manifest.v1+json", encode({
        "schemaVersion": 2, "mediaType": "application/vnd.oci.image.manifest.v1+json",
        "config": config, "layers": [layer],
    }))
    manifest["platform"] = {"architecture": "arm64", "os": "linux"}
    manifest["annotations"] = {"io.containerd.image.name": TAG,
                               "org.opencontainers.image.ref.name": "1"}
    files["index.json"] = encode({"schemaVersion": 2, "manifests": [manifest]})
    return archive(files)


if __name__ == "__main__":
    ndk = Path(os.environ["ANDROID_HOME"]) / "ndk/29.0.14206865/toolchains/llvm/prebuilt"
    tool = ndk / ("windows-x86_64/bin/clang.exe" if os.name == "nt" else "linux-x86_64/bin/clang")
    with tempfile.TemporaryDirectory() as staging:
        hello = Path(staging) / "hello"
        subprocess.run([tool, "--target=aarch64-linux-android35", "-nostdlib", "-static",
                        "-Wl,-e,_start,--build-id=none", "-o", hello, "-x", "assembler", "-"],
                       input=SOURCE.encode(), check=True)
        data = build(hello.read_bytes())
        with Path(sys.argv[1]).open("xb") as f:
            f.write(data)
        print(hashlib.sha256(data).hexdigest(), TAG, len(data))
