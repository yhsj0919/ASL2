#!/usr/bin/env python3
"""Dynamic-runtime boundary check. Build a disposable, offline JRE 21 Docker image."""
import hashlib
import io
import json
from pathlib import Path, PurePosixPath
import subprocess
import sys
import tarfile
import tempfile
from prepare import data_archive, checksum

DEB = ("https://security.debian.org/debian-security/pool/updates/main/o/openjdk-21/"
       "openjdk-21-jre-headless_21.0.13.1+2-1~deb13u1_arm64.deb")
SHA = "b79d25b759d3b15f588089439f7dd29b4e3cbd244aba567c35aed645218a7d83"
TAG = "localhost/asl-ng-jre:21"


def put(out, name, data, mode=0o644):
    entry = tarfile.TarInfo(name)
    entry.mode = mode
    entry.size = len(data)
    out.addfile(entry, io.BytesIO(data))


def layer(path, package, system, web=False, bridge=None, pg=None, jdbc=None):
    if checksum(package) != SHA:
        raise ValueError("unexpected JRE")
    with tarfile.open(path, "w", format=tarfile.GNU_FORMAT) as out:
        with tarfile.open(fileobj=data_archive(package), mode="r|xz") as pkg:
            for item in pkg:
                name = item.name.removeprefix("./")
                if item.isfile() and name.startswith(("usr/lib/jvm/java-21-openjdk-arm64/", "etc/java-21-openjdk/")):
                    data = pkg.extractfile(item).read()
                    put(out, name, data, item.mode & 0o777)
                    if web and name.startswith("etc/java-21-openjdk/"):
                        dest = name.replace("etc/java-21-openjdk/", "usr/lib/jvm/java-21-openjdk-arm64/conf/", 1)
                        put(out, dest, data, item.mode & 0o777)
        with tarfile.open(system) as src:
            for lib in ("libc.so.6", "libgcc_s.so.1", "libm.so.6", "libstdc++.so.6",
                        "libz.so.1", "libdl.so.2", "libpthread.so.0", "librt.so.1", "ld-linux-aarch64.so.1"):
                info = src.getmember("usr/lib/aarch64-linux-gnu/" + lib)
                while info.issym():
                    info = src.getmember(str(PurePosixPath(info.name).parent / info.linkname))
                dest = "lib/" if lib.startswith("ld-linux") else "lib/aarch64-linux-gnu/"
                put(out, dest + lib, src.extractfile(info).read(), 0o755)
        with tempfile.TemporaryDirectory(dir=path.parent) as tmp:
            if web:
                if jdbc:
                    put(out, "sample/jdbc.jar", jdbc.read_bytes())
                    put(out, "audit/.keep", b"")
                if pg:
                    put(out, "sample/jdbc.jar", (pg / "jdbc.jar").read_bytes())
                    put(out, "sample/node", (pg / "node_modules/node-linux-arm64/bin/node").read_bytes(), 0o755)
                    put(out, "sample/server.mjs", (Path(__file__).with_name("qa") / "server.mjs").read_bytes())
                    for item in (pg / "node_modules/@electric-sql").rglob("*"):
                        if item.is_file():
                            put(out, "sample/" + item.relative_to(pg).as_posix(), item.read_bytes())
                    for folder in ("audit", "store"):
                        put(out, folder + "/.keep", b"")
                if bridge:
                    put(out, "sample/database", (bridge / "database").read_bytes(), 0o755)
                    put(out, "lib/aarch64-linux-gnu/libsqlite3.so.0", (bridge / "libsqlite3.so.0").read_bytes(), 0o755)
                    for folder in ("audit", "store"):
                        put(out, folder + "/.keep", b"")
                source = Path(__file__).with_name("qa") / "VolumeWeb.java"
                subprocess.run(["javac", "-g:none", "--release", "17", "-d", tmp, source], check=True)
                put(out, "sample/VolumeWeb.class", (Path(tmp) / "VolumeWeb.class").read_bytes())
                put(out, "data/.keep", b"")
                put(out, "etc/nsswitch.conf", b"hosts: files dns\n")
                return
            source = Path(tmp) / "NgCheck.java"
            source.write_text('public class NgCheck { public static void main(String[] a) { '
                              'System.out.println("NG-JAVA-OK " + System.getProperty("os.arch")); }}',
                              encoding="ascii")
            subprocess.run(["javac", "-g:none", "--release", "17", str(source)], check=True)
            put(out, "sample/NgCheck.class", source.with_suffix(".class").read_bytes())


def build(deb, rootfs, output, *, web=False, bridge=None, pg=None, jdbc=None):
    with tempfile.TemporaryDirectory(dir=output.parent) as tmp:
        payload = Path(tmp) / "layer.tar"
        layer(payload, deb, rootfs, web, bridge, pg, jdbc)
        metadata = {
            "architecture": "arm64", "os": "linux",
            "config": {"Entrypoint": ["/usr/lib/jvm/java-21-openjdk-arm64/bin/java"],
                       "Env": ["LD_LIBRARY_PATH=/usr/lib/jvm/java-21-openjdk-arm64/lib"],
                       "Cmd": ["-cp", "/sample", "NgCheck"], "User": "1000:1000"},
            "rootfs": {"type": "layers", "diff_ids": ["sha256:" + checksum(payload)]},
        }
        if web:
            metadata["config"]["Cmd"] = ["-Djava.net.preferIPv4Stack=true", "-cp", "/sample",
                                         "VolumeWeb", "/data", "18080"]
        tag = "localhost/asl-ng-web:1" if web else TAG
        if bridge:
            tag = "localhost/asl-ng-bridge:1"
        if pg or jdbc:
            tag = "localhost/asl-ng-jdbc:1" if jdbc else "localhost/asl-ng-pg:1"
            metadata["config"]["Cmd"][2] = "/sample:/sample/jdbc.jar"
        manifest = [{"Config": "config.json", "RepoTags": [tag], "Layers": ["layer.tar"]}]
        with tarfile.open(output, "x") as outer:
            put(outer, "manifest.json", json.dumps(manifest).encode())
            put(outer, "config.json", json.dumps(metadata).encode())
            entry = tarfile.TarInfo("layer.tar")
            entry.size = payload.stat().st_size
            with payload.open("rb") as source:
                outer.addfile(entry, source)
    print(checksum(output), output.stat().st_size)


if __name__ == "__main__":
    bridge = Path(sys.argv[2]) if sys.argv[1:2] == ["--bridge"] else None
    pg = Path(sys.argv[2]) if sys.argv[1:2] == ["--pg"] else None
    jdbc = Path(sys.argv[2]) if sys.argv[1:2] == ["--jdbc"] else None
    web = bool(bridge or pg or jdbc) or sys.argv[1:2] == ["--web"]
    build(*(Path(p) for p in sys.argv[3 if bridge or pg or jdbc else 2 if web else 1:]), web=web, bridge=bridge, pg=pg, jdbc=jdbc)
