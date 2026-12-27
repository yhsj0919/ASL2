"""Relay one desktop-entry URI to the ASL window that owns this session."""
import configparser
import json
import os
from pathlib import Path
import socket
import sys
from urllib.parse import urlsplit


def main(target):
    if target.startswith("/"):
        target = Path(target).as_uri()
    scheme = urlsplit(target).scheme.lower()
    kind = "inode/directory" if scheme == "file" else f"x-scheme-handler/{scheme}"
    # The non-ASL desktop defaults hold the real app, never the relay.
    defaults = configparser.ConfigParser(interpolation=None, strict=False, delimiters=("=",))
    defaults.read(Path.home() / ".config/mimeapps.list", encoding="utf-8")
    app = defaults.get("Default Applications", kind, fallback="").partition(";")[0].strip()
    request = json.dumps({"id": app, "target": target}, ensure_ascii=False).encode()
    if not app or len(request) > 65536:
        return 1
    with socket.socket(socket.AF_UNIX) as client:
        client.settimeout(5)
        client.connect("\0" + os.environ["ASL_OPEN_SOCKET"])
        client.sendall(len(request).to_bytes(4, "big") + request)
        return 0 if client.recv(1) == b"\x01" else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1]))
