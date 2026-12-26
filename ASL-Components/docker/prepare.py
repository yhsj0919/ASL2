#!/usr/bin/env python3
"""Build an ARM64 Docker test set from pinned Docker CE debs, without installing packages."""
import argparse
import hashlib
import io
import json
from pathlib import Path
import re
import shutil
import tarfile
import tempfile
import urllib.request

ORIGIN = "https://download.docker.com/linux/ubuntu/"
TOOLS = {
    "docker-ce-cli": ("docker",),
    "docker-ce": ("dockerd", "docker-proxy"),
    "docker-ce-rootless-extras": ("rootlesskit", "dockerd-rootless.sh", "dockerd-rootless-setuptool.sh"),
    "containerd.io": ("containerd", "containerd-shim-runc-v2", "ctr", "runc"),
    "docker-compose-plugin": ("docker-compose",),
    "docker-buildx-plugin": ("docker-buildx",),
}
ARCHIVE_SHA = "c50268ab84504a96fed114ec80c119ff94c22d3b1a6474ad19710c1bbc1d2b23"


def checksum(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def package(entry, cache, online):
    name = entry["Package"]
    location = entry["Filename"]
    if name not in TOOLS or not re.fullmatch(r"dists/noble/pool/stable/arm64/[\w.~+%-]+_arm64.deb", location):
        raise ValueError("unsupported package path")
    path = cache / (name + ".deb")
    size = int(entry["Size"])
    if not path.exists() and online:
        with tempfile.TemporaryDirectory(dir=cache) as staging:
            tmp = Path(staging) / "package"
            with urllib.request.urlopen(ORIGIN + location, timeout=60) as src, tmp.open("xb") as dst:
                if not src.geturl().startswith(ORIGIN):
                    raise ValueError("unexpected download host")
                shutil.copyfileobj(src, dst)
            if tmp.stat().st_size != size or checksum(tmp) != entry["SHA256"]:
                raise ValueError(f"bad download for {name}")
            tmp.replace(path)
    if path.is_symlink() or path.stat().st_size != size or checksum(path) != entry["SHA256"]:
        raise ValueError(f"invalid package {name}")
    return path


def data_archive(deb):
    # The pinned packages have exactly one data.tar.xz ar member.
    with deb.open("rb") as src:
        if src.read(8) != b"!<arch>\n":
            raise ValueError("not an ar archive")
        while header := src.read(60):
            if len(header) != 60 or header[58:] != b"`\n":
                raise ValueError("malformed ar header")
            size = int(header[48:58])
            if header[:16].rstrip(b"/ ") == b"data.tar.xz":
                return io.BytesIO(src.read(size))
            src.seek(size + size % 2, 1)
    raise ValueError("missing data archive")


def build(cache, destination, online=False):
    entries = json.loads(Path(__file__).with_name("arm64.lock.json").read_text("utf-8"))
    if sorted(x["Package"] for x in entries) != sorted(TOOLS):
        raise ValueError("incomplete lock")
    cache.mkdir(parents=True, exist_ok=True)
    destination.parent.mkdir(parents=True, exist_ok=True)
    if destination.exists() or destination.is_symlink():
        raise FileExistsError(destination)
    with tempfile.TemporaryDirectory(dir=destination.parent) as work:
        out = Path(work) / "bin.tar"
        with tarfile.open(out, "w", format=tarfile.GNU_FORMAT) as bundle:
            for entry in entries:
                name = entry["Package"]
                path = package(entry, cache, online)
                directory = "usr/libexec/docker/cli-plugins/" if name.endswith("-plugin") else "usr/bin/"
                expected = {directory + f for f in TOOLS[name]}
                with tarfile.open(fileobj=data_archive(path), mode="r:xz") as deb:
                    for item in deb:
                        key = item.name.removeprefix("./")
                        if key not in expected:
                            continue
                        expected.remove(key)
                        if not item.isfile():
                            raise ValueError(key)
                        file = tarfile.TarInfo("bin/" + Path(key).name)
                        file.size, file.mode = item.size, 0o755
                        with deb.extractfile(item) as stream:
                            bundle.addfile(file, stream)
                if expected:
                    raise ValueError(f"missing binaries {expected}")
        digest = checksum(out)
        if digest != ARCHIVE_SHA:
            raise ValueError(f"unexpected archive {digest}")
        out.replace(destination)
        print(f"{digest}  {destination}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("cache", type=Path)
    parser.add_argument("destination", type=Path)
    parser.add_argument("--download", action="store_true", help="download missing pinned debs")
    args = parser.parse_args()
    build(args.cache, args.destination, args.download)
