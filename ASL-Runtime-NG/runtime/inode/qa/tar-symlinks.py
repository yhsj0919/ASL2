"""普通用户运行 python3 -I -S tar-symlinks.py，使用客体自带的 GNU tar。"""
import ctypes as c
import errno
import io
import os
from pathlib import Path
import stat
import subprocess
import tarfile
import tempfile


def archive():
    data = io.BytesIO()
    with tarfile.open(fileobj=data, mode="w", format=tarfile.GNU_FORMAT) as out:
        for group, files in (("early", ("link", "target")), ("late", ("target", "link")),
                             ("dangling", ("link",))):
            directory = tarfile.TarInfo(group)
            directory.type, directory.mode = tarfile.DIRTYPE, 0o755
            out.addfile(directory)
            for name in files:
                entry = tarfile.TarInfo(group + "/" + name)
                if name == "link":
                    entry.type, entry.mode, entry.linkname = tarfile.SYMTYPE, 0o777, "target"
                    out.addfile(entry)
                else:
                    # 故意与软链接请求的 0700 不同，以便发现误改目标权限。
                    entry.mode, entry.size = 0o644, 4
                    out.addfile(entry, io.BytesIO(b"data"))
    return data.getvalue()


def check(root):
    subprocess.run(["tar", "-xf", "-"], cwd=root, input=archive(), check=True)
    chmod = c.CDLL(None, use_errno=True).fchmodat
    chmod.argtypes = (c.c_int, c.c_char_p, c.c_uint, c.c_int)
    nofollow = 0x100  # Linux AT_SYMLINK_NOFOLLOW
    for name in ("early", "late", "dangling"):
        directory = root / name
        link, target = directory / "link", directory / "target"
        assert os.readlink(link) == "target"
        fd = os.open(directory, os.O_RDONLY | os.O_DIRECTORY)
        try:
            assert chmod(fd, b"link", 0o700, nofollow) == -1 and c.get_errno() == errno.EOPNOTSUPP
            if name == "dangling":
                assert not target.exists()
                continue
            info = target.stat()
            assert stat.S_IMODE(info.st_mode) == 0o600 and info.st_uid == os.geteuid()
            assert link.read_bytes() == b"data"
            assert chmod(fd, b"target", 0o700, nofollow) == 0
            assert stat.S_IMODE(target.stat().st_mode) == 0o700
            assert chmod(fd, b"link", 0o600, 0) == 0
            assert stat.S_IMODE(target.stat().st_mode) == 0o600
        finally:
            os.close(fd)


if __name__ == "__main__":
    assert os.geteuid() != 0 and __debug__, "请以普通用户运行并开启断言"
    old = os.umask(0o077)
    try:
        with tempfile.TemporaryDirectory(prefix="ng-links-") as path:
            check(Path(path))
        print("PASS tar symlinks, dangling targets, dirfd, nofollow and mode")
    finally:
        os.umask(old)
