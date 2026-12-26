"""Build the shared XWayland component and the offline Ubuntu X11 overlay."""

import hashlib
import io
import sys
import tarfile
from pathlib import Path

base = Path(__file__).resolve().parent
archive = base.parent.parent / "archive"
output = Path(sys.argv[1])
output.mkdir(parents=True, exist_ok=True)


def deb_data(package):
    if not package.startswith(b"!<arch>\n"):
        raise ValueError("Invalid Debian package")
    pos = 8
    while pos < len(package):
        name = package[pos:pos + 16].strip()
        size = int(package[pos + 48:pos + 58])
        start = pos + 60
        if name.startswith(b"data.tar"):
            return tarfile.open(fileobj=io.BytesIO(package[start:start + size]), mode="r:*")
        pos = start + size + size % 2
    raise ValueError("Debian package is missing data.tar")


def add_bytes(tar, name, data, mode):
    item = tarfile.TarInfo(name)
    item.size = len(data)
    item.mode = mode
    tar.addfile(item, io.BytesIO(data))


deb = archive / "ASL/app/src/main/assets/runtime/xwayland/xwayland_24.1.15-0ubuntu0+droiddeck1+asl1_arm64.deb"
redirect = archive / "ASL2/app/src/main/assets/xwayland/redirect"
bundle = archive / "baseline/apt/ubuntu26-x11/ng-x11-debs.tar"
for path, digest in {
    deb: "638f268795907dfc1cb86cd27e677186a180f51fc0c7250464980ba2d16b5449",
    redirect: "f7b9eb9825ccb2d20633d067f6a8c5b056c42d224b959bb9c74564cfec48572e",
    bundle: "d1980e69650860a0088d1e86845262c95b18dbc7c55aede689e7ea3ecf979b55",
}.items():
    if hashlib.sha256(path.read_bytes()).hexdigest() != digest:
        raise ValueError(f"Unexpected X11 input digest for {path.name}")

with deb_data(deb.read_bytes()) as package, tarfile.open(output / "xwayland-24.1.15.bundle", "w:gz") as component:
    binary = next(item for item in package if item.name.removeprefix("./") == "usr/bin/Xwayland")
    add_bytes(component, "Xwayland", package.extractfile(binary).read(), 0o755)
    add_bytes(component, "redirect", redirect.read_bytes(), 0o755)

gtk = archive / "ASL/app/src/main/assets/runtime/gtk"
jpeg = archive / "baseline/apt/ubuntu-build-repo/pool/main/libj/libjpeg-turbo/libjpeg-turbo8_2.1.5-4ubuntu4_arm64.deb"
mime_cache = (base / "gtk-mime.cache").read_bytes()
if hashlib.sha256(mime_cache).hexdigest() != "6fd7ef67f7be559e85ccc71d8fad9ce2d14840bbfc6eedfdf0a2fcf1d22ac94d":
    raise ValueError("Unexpected shared-mime-info cache digest")
with deb_data(jpeg.read_bytes()) as package, tarfile.open(output / "gtk-pixbuf-asl-v2.bundle", "w:gz") as component:
    for name in ("libgdk_pixbuf-2.0.so.0", "libpixbufloader_svg.so", "loaders.cache",
                 "gdk-pixbuf.COPYRIGHT", "librsvg.COPYRIGHT"):
        add_bytes(component, name, (gtk / name).read_bytes(), 0o644)
    add_bytes(component, "mime/mime.cache", mime_cache, 0o644)
    for entry in package:
        path = entry.name.removeprefix("./")
        if path.startswith("usr/lib/aarch64-linux-gnu/libjpeg.so.8"):
            entry.name = Path(path).name
            component.addfile(entry, package.extractfile(entry) if entry.isfile() else None)
        elif path == "usr/share/doc/libjpeg-turbo8/copyright":
            add_bytes(component, "libjpeg-turbo.COPYRIGHT", package.extractfile(entry).read(), 0o644)

with tarfile.open(bundle) as packages, tarfile.open(output / "ubuntu26-x11.bundle", "w:gz") as overlay:
    for deb_entry in packages:
        with deb_data(packages.extractfile(deb_entry).read()) as package:
            for entry in package:
                if entry.isdir():  # Let the importer create parents without altering base-image directory modes.
                    continue
                overlay.addfile(entry, package.extractfile(entry) if entry.isfile() else None)
    add_bytes(overlay, "usr/share/fonts/X11/misc/fonts.dir", (base / "fonts.dir").read_bytes(), 0o644)
