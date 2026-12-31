#!/usr/bin/env python3
"""Prepare an offline /qa input directory for build-qa.sh (Python 3.11+)."""
import argparse
import hashlib
import io
from pathlib import Path
import tarfile
import tempfile

HERE = Path(__file__).resolve().parent
UPSTREAM = "DroidDeck-c6169cba808d.tar"
UPSTREAM_SHA = "3f65c5a01bdbe8711cfaf7001bafb30f1f0c5127e651d6cccdb7f727c6773d95"
PATCHES = {
    "nativeguest-early-readlink.patch":
        "d1943c8cb0dfe921f6f97228681d9c593e8efefa1e9cdf3d7037bad8311ade74",
    "nativeguest-spawn-shell.patch":
        "8ac712095236a005d979291919f6baa6194e6625f1a8cf596a3d7b33cad2a26c",
    "nativeguest-unix-socket-root-alias.patch":
        "cf3a0d936bd58e84818e3b82b8b53dfeb19b3a950848f0a89a31de888b1b6ecc",
}
INPUTS = (
    "adapter.c", "dynamic-unix.c", "static-ng.c", "acl.c", "transaction.c", "identity-ng.c", "root.c",
    "store.c", "integrate.py", "glibc-start.c", "glibc-arm64.map", "directory-view.c", "dladdr-view.c", "namespace-fd.c", "namespace-ng.c",
    "scoped-root.c", "session-device.c", "guest-namespace-test.c", "go-exec.c",
    "go-guest.c", "private-qt.c", "go-sockets.c", "guest-netlink.c", "guest-netview.c", "guest-mount.c",
    "../android/tree_client.h", "../android/tree_protocol.h", "alias-index.h", "alias-peers.h",
    "static-dirent.h", "static-entries.h", "session-ipc.h",
)


def digest(path):
    with path.open("rb") as data:
        return hashlib.file_digest(data, "sha256").hexdigest()


def add(out, name, data, mode=0o644):
    data = data.replace(b"\r\n", b"\n")
    item = tarfile.TarInfo(name)
    item.mode, item.size = mode, len(data)
    out.addfile(item, io.BytesIO(data))


def prepare(archive, destination):
    bundle = archive / "upstream" / UPSTREAM
    patches = archive / "ASL/dependencies/runtime"
    if destination.exists() or destination.is_symlink():
        raise FileExistsError(destination)
    for path, sha in [(bundle, UPSTREAM_SHA), *((patches / k, v) for k, v in PATCHES.items())]:
        if digest(path) != sha:
            raise ValueError(f"unexpected upstream hash: {path.name}")
    destination.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=destination.parent) as directory:
        stage = Path(directory) / "qa"
        stage.mkdir()
        with tarfile.open(bundle, "r:") as source, tarfile.open(stage / "ng-native.tar", "w") as out:
            count = 0
            for member in source:
                if member.isfile() and member.name.startswith("DroidDeck/tools/nativeguest/"):
                    with source.extractfile(member) as data:
                        add(out, member.name.removeprefix("DroidDeck/"), data.read(), member.mode)
                    count += 1
            if count != 28:
                raise ValueError("incomplete NativeGuest source set")
        with tarfile.open(stage / "ng-addon.tar", "w") as out:
            for name in INPUTS:
                add(out, Path(name).name, (HERE / name).read_bytes())
            for name in PATCHES:
                add(out, name, (patches / name).read_bytes())
        script = (HERE / "build-qa.sh").read_bytes().replace(b"\r\n", b"\n")
        (stage / "build-qa.sh").write_bytes(script)
        stage.rename(destination)
    for file in sorted(destination.iterdir()):
        print(digest(file), file.name)


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("destination", type=Path, help="new staging directory")
    cli.add_argument("--archive", type=Path, default=HERE.parents[1] / "archive")
    args = cli.parse_args()
    prepare(args.archive, args.destination)
