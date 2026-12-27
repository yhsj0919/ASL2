"""Time real guest rm in a disposable tree. Run as an ordinary NG user."""
import os
from pathlib import Path
import subprocess
import tempfile
import time


def trial(follow):
    with tempfile.TemporaryDirectory(dir="/tmp") as directory:
        root = Path(directory)
        source = root / "shared"
        source.write_bytes(b"retained")
        kept = root / "preserved"
        os.link(source, kept, follow_symlinks=follow)
        assert source.samefile(kept) and kept.stat().st_nlink == 2
        child = root / "temp"
        child.mkdir()
        source.rename(child / "remove")
        for i in range(128):
            (child / str(i)).write_bytes(b"x")
        start = time.monotonic()
        subprocess.run(["/usr/bin/rm", "-r", "--", str(child)], check=True)
        elapsed = time.monotonic() - start
        assert kept.read_bytes() == b"retained" and kept.stat().st_nlink == 1
        print(f"PASS follow={follow} names=129 seconds={elapsed:.4f} hardlink intact")


if __name__ == "__main__":
    trial(False)
    trial(True)
