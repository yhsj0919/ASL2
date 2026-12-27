"""Build the Ubuntu 26.04 ARM64 input overlay from pinned .deb files."""
import argparse
import gzip
import hashlib
import io
import json
from pathlib import Path, PurePosixPath
import tarfile


def data_archive(package):
    with package.open("rb") as stream:
        if stream.read(8) != b"!<arch>\n":
            raise ValueError(f"Invalid .deb: {package}")
        while header := stream.read(60):
            name = header[:16].strip().decode().rstrip("/")
            size = int(header[48:58])
            data = stream.read(size)
            if size % 2:
                stream.read(1)
            if name.startswith("data.tar"):
                return tarfile.open(fileobj=io.BytesIO(data), mode="r:*")
    raise ValueError(f"Missing data archive: {package}")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("packages", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    inputs = json.loads(Path(__file__).with_name("ubuntu26-input-packages.json").read_text(encoding="utf-8"))
    entries = {}
    for entry in sorted(inputs, key=lambda package: package["path"]):
        package = args.packages / PurePosixPath(entry["path"]).name
        if hashlib.sha256(package.read_bytes()).hexdigest() != entry["sha256"]:
            raise ValueError(f"Package hash mismatch: {package}")
        with data_archive(package) as source:
            for member in source:
                name = member.name.removeprefix("./")
                if not name or member.isdir():
                    continue
                if name.startswith(("usr/share/man/", "usr/share/locale/", "usr/share/applications/")):
                    continue
                # Package update hooks require an actual dpkg registration.
                if name == "usr/share/python3/runtime.d/ibus.rtupdate":
                    continue
                if name.startswith("usr/share/doc/") and not name.endswith("/copyright"):
                    continue
                if PurePosixPath(name).is_absolute() or ".." in PurePosixPath(name).parts:
                    raise ValueError(f"Path outside layer: {name}")
                member.name = name
                entries[name] = member, source.extractfile(member).read() if member.isfile() else None
    with args.output.open("wb") as out:
        with gzip.GzipFile(fileobj=out, filename="", mode="wb", compresslevel=4, mtime=0) as compressed:
            with tarfile.open(fileobj=compressed, mode="w") as result:
                for name in sorted(entries):
                    member, contents = entries[name]
                    result.addfile(member, io.BytesIO(contents) if contents is not None else None)


if __name__ == "__main__":
    main()
