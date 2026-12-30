"""只维护当前 Plasma 会话的启动入口。安装、升级、删除均以发行版文件为准。"""
import ctypes
import os
from pathlib import Path
import re
import select
import subprocess
import sys
import tempfile

binary = Path("/usr/bin/google-chrome-stable")
source = Path("/usr/share/applications/google-chrome.desktop")
target = Path(os.environ["XDG_RUNTIME_DIR"]) / "kde-data/applications" / source.name


def refresh():
    try:
        if not os.access(binary, os.X_OK) or not source.is_file():
            raise FileNotFoundError
        with source.open("rb") as stream:
            data = stream.read(262145)
        # 只交接已知的原版启动命令，其他 Exec 和参数保持原样。
        data, count = re.subn(rb"(?m)^Exec=/usr/bin/google-chrome-stable(?=\s|$)",
                              b"Exec=/bin/bash /run/ng-display/kde-browser", data)
        if not count or len(data) > 262144:
            raise FileNotFoundError
    except FileNotFoundError:
        if not target.exists():
            return False
        target.unlink()
        return True
    if target.exists() and target.read_bytes() == data:
        return False
    with tempfile.NamedTemporaryFile(dir=target.parent, delete=False) as tmp:
        tmp.write(data)
    os.replace(tmp.name, target)
    return True


if __name__ == "__main__":
    if sys.argv[1:] != ["watch"]:
        refresh()
        sys.exit()
    # 订阅后再核对一次，补足首次扫描与开始监听之间的安装。无事件时阻塞。
    libc = ctypes.CDLL(None)
    fd = libc.inotify_init1(os.O_CLOEXEC)
    if fd < 0:
        sys.exit(1)
    for directory in (binary.parent, source.parent, Path("/opt")):
        if libc.inotify_add_watch(fd, os.fsencode(directory), 0x3C8) < 0:
            sys.exit(1)
    while True:
        if refresh():
            subprocess.run(["kbuildsycoca6"], check=False)
        os.read(fd, 65536)
        while select.select([fd], [], [], 0.3)[0]:
            os.read(fd, 65536)
