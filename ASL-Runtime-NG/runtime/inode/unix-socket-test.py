"""Run as a non-root guest. --peer also checks a second unscoped NG identity."""
import errno
import os
import socket
import stat
import subprocess
import sys
import tempfile
from contextlib import closing


def check(value, what):
    if not value:
        raise AssertionError(what)


def denied(action, expected):
    try:
        action()
    except OSError as exc:
        if exc.errno in expected:
            return
        raise
    raise AssertionError(f"unexpected success, expected {expected}")


def endpoint():
    sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    sock.settimeout(3)
    return sock


def exercise(parent):
    path = parent + "/socket"
    check(len(os.fsencode(path)) < 108, "guest address too long")
    dfd = os.open(parent, os.O_RDONLY | os.O_DIRECTORY | os.O_CLOEXEC)
    ours = False
    try:
        with endpoint() as listener, endpoint() as client, endpoint() as duplicate:
            listener.bind(path)
            ours = True
            listener.listen(1)
            st = os.lstat(path)
            check(stat.S_ISSOCK(st.st_mode), "lstat socket")
            check(os.path.samestat(st, os.stat(path)), "stat socket")
            check(os.path.samestat(st, os.stat("socket", dir_fd=dfd)), "relative stat")
            check(os.access(path, os.F_OK), "access socket")
            denied(lambda: duplicate.bind(path), {errno.EADDRINUSE})
            if os.geteuid():
                os.chmod(parent, 0o500)
                try:
                    denied(lambda: os.unlink(path), {errno.EACCES, errno.EPERM, errno.EROFS})
                finally:
                    os.chmod(parent, 0o700)
            client.connect(path)
            with closing(listener.accept()[0]) as peer:
                peer.settimeout(3)
                client.sendall(b"ok")
                check(peer.recv(2) == b"ok", "existing listener")
        # A crashed server leaves a filesystem entry. Only explicit unlink
        # removes it. A second server may then reuse the very same address.
        check(os.path.samestat(st, os.lstat(path)), "stale socket still visible")
        os.unlink("socket", dir_fd=dfd)
        ours = False
        denied(lambda: os.stat(path), {errno.ENOENT})
        with endpoint() as again:
            again.bind(path)
            ours = True
            os.unlink(path)
            ours = False
            denied(lambda: os.unlink(path), {errno.ENOENT})
    finally:
        os.close(dfd)
        if ours:
            os.unlink(path)


def sticky_socket(path, peer):
    bound = False
    try:
        with endpoint() as server:
            server.bind(path)
            bound = True
            server.listen(1)
            original = os.lstat(path)
            check((original.st_uid, original.st_gid) == (os.geteuid(), os.getegid()),
                  "socket owner in sticky directory")
            if peer:
                other = 65533 if os.geteuid() != 65533 else 65532
                env = dict(os.environ, NG_UID=str(other), NG_GID=str(other), NG_GROUPS="")
                subprocess.run([sys.executable, "-c", """
import errno, os, sys
path, uid, owner = sys.argv[1:]
if os.geteuid() != int(uid) or os.lstat(path).st_uid != int(owner):
    raise AssertionError("peer or socket owner mismatch")
try:
    os.unlink(path)
except OSError as error:
    if error.errno not in (errno.EPERM, errno.EACCES):
        raise
else:
    raise AssertionError("peer removed another user's socket")
""", path, str(other), str(os.geteuid())], env=env, check=True, timeout=10)
            check(os.path.samestat(original, os.lstat(path)), "sticky socket changed")
        dfd = os.open("/tmp", os.O_DIRECTORY | os.O_RDONLY)
        try:
            os.unlink(os.path.basename(path), dir_fd=dfd)
            bound = False
        finally:
            os.close(dfd)
        denied(lambda: os.lstat(path), {errno.ENOENT})
        with endpoint() as again:
            again.bind(path)
            bound = True
            os.unlink(path)
            bound = False
    finally:
        if bound:
            os.unlink(path)


def main():
    peer = "--peer" in sys.argv[1:]
    check(os.geteuid() != 0 and os.stat("/tmp").st_mode & stat.S_ISVTX,
          "need a non-root guest and sticky /tmp")
    name = "/tmp/s" + os.urandom(6).hex()
    sticky_socket(name, peer)
    sticky_socket(name + "x" * 80, peer)
    with tempfile.TemporaryDirectory(prefix="ngus-", dir="/tmp") as parent:
        short = parent + "/d"
        long = parent + "/" + "d" * (94 - len(os.fsencode(parent)))
        for directory in (short, long):
            os.mkdir(directory, 0o700)
            exercise(directory)
            os.rmdir(directory)
        with endpoint() as listener, endpoint() as client:
            name = b"\0" + os.fsencode(parent)
            listener.bind(name)
            listener.listen(1)
            client.connect(name)
            with closing(listener.accept()[0]):
                check(listener.getsockname() == name, "abstract address changed")
    print("PASS short/long/abstract socket, stat, permissions, sticky owner, duplicate bind, "
          "connect, unlink and rebind" + (", peer denied" if peer else ""))


if __name__ == "__main__":
    main()
