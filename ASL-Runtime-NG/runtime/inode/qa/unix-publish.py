"""在普通用户图形空间运行。覆盖 Qt 风格的 AF_UNIX 监听发布和跨进程连接。"""
import os
import socket
import stat
import tempfile


def check_owner(path, mode):
    st = os.lstat(path)
    assert stat.S_ISSOCK(st.st_mode)
    assert (st.st_uid, st.st_gid) == (os.geteuid(), os.getegid()), st
    assert stat.S_IMODE(st.st_mode) == mode, st
    return st.st_ino


def publish(directory, name):
    path = directory + "/" + name
    with tempfile.TemporaryDirectory(dir=directory) as tmp:
        source = tmp + "/s"
        with socket.socket(socket.AF_UNIX) as server:
            server.settimeout(4)
            server.bind(source)
            server.listen()
            os.chmod(source, 0o770)
            ino = check_owner(source, 0o770)
            os.rename(source, path)
            try:
                assert not os.path.lexists(source)
                assert check_owner(path, 0o770) == ino
                os.chmod(path, 0o700)
                child = os.fork()
                if not child:
                    server.close()
                    assert check_owner(path, 0o700) == ino
                    with socket.socket(socket.AF_UNIX) as client:
                        client.settimeout(3)
                        client.connect(path)
                        client.sendall(b"ok")
                    os._exit(0)
                try:
                    with server.accept()[0] as connection:
                        connection.settimeout(3)
                        assert connection.recv(2) == b"ok"
                finally:
                    assert os.waitpid(child, 0)[1] == 0
            finally:
                os.unlink(path)
            assert not os.path.lexists(path)


def replace_in_deep_directory(directory):
    before = os.getcwd()
    deep = directory + "/" + "d" * 100
    os.mkdir(deep)
    try:
        os.chdir(deep)
        with socket.socket(socket.AF_UNIX) as server, socket.socket(socket.AF_UNIX) as client:
            server.bind("temp")
            server.listen()
            os.chmod("temp", 0o700)
            with open("existing", "wb+") as original:
                original.write(b"original")
                original.seek(0)
                os.replace("temp", "existing")
                check_owner("existing", 0o700)
                assert original.read() == b"original"
            client.settimeout(2)
            client.connect("existing")
            os.unlink("existing")
            try:
                os.rename(deep + "/missing", "missing2")
            except FileNotFoundError:
                pass
            else:
                raise AssertionError("missing source must fail with ENOENT")
    finally:
        os.chdir(before)


if __name__ == "__main__":
    assert os.geteuid() != 0
    with tempfile.TemporaryDirectory(dir="/tmp") as folder:
        for leaf in ("service", "service-" + "q" * 64):
            publish(folder, leaf)
            publish(folder, leaf)
        replace_in_deep_directory(folder)
    print("AF_UNIX publish, reconnect, owner and mode OK")
