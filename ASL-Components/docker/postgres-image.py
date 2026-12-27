"""Fetch the pinned official PostgreSQL ARM64 layers. No rootfs rewriting."""
import argparse
import hashlib
import io
import json
from pathlib import Path
import shutil
import tarfile
import urllib.request

DIGEST = "sha256:5ed4c76b6cf3d3e56b8f2472a25d1313f73cf4465ec22ddb0cc1033264cadacd"
REGISTRY = "https://registry-1.docker.io/v2/library/postgres/"
AUTH = "https://auth.docker.io/token?service=registry.docker.io&scope=repository:library/postgres:pull"


def build(cache, output):
    cache.mkdir(parents=True, exist_ok=True)
    with urllib.request.urlopen(AUTH, timeout=30) as response:
        token = json.load(response)["token"]

    def fetch(kind, digest):
        algorithm, value = digest.split(":")
        if algorithm != "sha256" or len(value) != 64 or bytes.fromhex(value).hex() != value:
            raise ValueError("invalid digest")
        dest = cache / value
        if not dest.exists():
            request = urllib.request.Request(REGISTRY + kind + "/" + digest)
            request.add_unredirected_header("Authorization", "Bearer " + token)
            request.add_header("Accept", "application/vnd.oci.image.manifest.v1+json")
            with urllib.request.urlopen(request, timeout=120) as response, dest.open("xb") as out:
                shutil.copyfileobj(response, out)
        with dest.open("rb") as stream:
            if hashlib.file_digest(stream, "sha256").hexdigest() != value:
                raise ValueError(f"invalid cache entry {dest}")
        return dest

    manifest = json.loads(fetch("manifests", DIGEST).read_bytes())
    config = fetch("blobs", manifest["config"]["digest"])
    layers = [fetch("blobs", layer["digest"]) for layer in manifest["layers"]]
    entry = dict(Config=config.name, RepoTags=["postgres:16-bookworm"], Layers=[p.name for p in layers])
    data = json.dumps([entry]).encode()
    with tarfile.open(output, "x") as archive:
        for item in [config, *layers]:
            archive.add(item, arcname=item.name)
        meta = tarfile.TarInfo("manifest.json")
        meta.size = len(data)
        archive.addfile(meta, io.BytesIO(data))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("cache", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    build(args.cache, args.output)
