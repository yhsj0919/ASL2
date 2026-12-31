"""只维护当前 Plasma 会话的启动入口。安装、升级、删除均以发行版文件为准。"""
import os
import sys


def deliver(directory, message):
    # KIO 可以重定向 stderr。完整数据报仅交给本次会话，不记录 URL 或激活令牌。
    # CPython 的底层 socket 足够完成这三个操作，避免加载高层协议和枚举模块。
    import _socket
    client = _socket.socket(_socket.AF_UNIX, _socket.SOCK_DGRAM)
    try:
        client.settimeout(2)
        # connect 经过 NG 的客体 Unix 地址解析，逐包 sendto 不会转换路径。
        client.connect(os.path.join(directory, "launcher.sock"))
        client.send(message)
    finally:
        client.close()


if __name__ == "__main__" and sys.argv[1:2] == ["send"]:
    # 受监督的桌面入口每次 fork/exec 都有启动开销。直接按原协议编码，
    # 普通 URL、菜单和多参数启动无需 shell、base64 进程或索引监听器的依赖。
    import binascii
    display = os.environ["WAYLAND_DISPLAY"]
    if not os.path.isabs(display):
        display = os.path.join(os.environ["XDG_RUNTIME_DIR"], display)
    directory = os.path.dirname(display)
    args = sys.argv[2:]
    fields = [display, os.getenv("DBUS_SESSION_BUS_ADDRESS", ""), os.getenv("DISPLAY", ""),
              os.getenv("XAUTHORITY", ""), os.getenv("XDG_ACTIVATION_TOKEN", ""), *args]
    # 传输协议以换行分字段，禁止参数或环境变量插入额外字段。
    if any("\r" in value or "\n" in value for value in fields):
        sys.exit(1)
    message = SESSION_PREFIX + binascii.b2a_base64(os.fsencode("\n".join(fields) + "\n"))
    if len(message) > 4096:
        sys.exit(1)
    if not (len(args) == 2 and args[0].startswith("desktop:") and args[1].startswith(("https://", "http://"))):
        deliver(directory, message)
        sys.exit()


import ctypes
import base64
import configparser
from pathlib import Path
import re
import select
import shutil
import socket
import subprocess
import tempfile
import threading

sender = b"Exec=/usr/bin/python3 -I -S /run/ng-display/browser-entry.py send"
binary = Path("/usr/bin/google-chrome-stable")
source = Path("/usr/share/applications/google-chrome.desktop")
runtime = Path(os.environ["XDG_RUNTIME_DIR"])
target = runtime / "kde-data/applications" / source.name


def decoration_defaults():
    # Wayland GTK 会优先采用 GSettings，忽略 settings.ini 的按钮布局。
    # 仅为缺少双按钮的原始默认值提供会话默认值，用户 dconf 设置仍优先。
    schemas = Path("/usr/share/glib-2.0/schemas")
    prefs = schemas / "org.gnome.desktop.wm.preferences.gschema.xml"
    if not prefs.is_file() or not shutil.which("glib-compile-schemas"):
        return
    if shutil.which("gsettings"):
        layout = subprocess.check_output(
            ["gsettings", "get", "org.gnome.desktop.wm.preferences", "button-layout"],
            env=dict(os.environ, GSETTINGS_BACKEND="memory"), timeout=2)
        if b"minimize" in layout and b"maximize" in layout:
            return
    dest = runtime / "kde-data/glib-2.0/schemas"
    dest.mkdir(parents=True, exist_ok=True)
    for src in [prefs, *schemas.glob("*.enums.xml")]:
        shutil.copyfile(src, dest / src.name)
    (dest / "99-plasma.gschema.override").write_text(
        "[org.gnome.desktop.wm.preferences]\nbutton-layout=':minimize,maximize,close'\n")
    subprocess.run(["glib-compile-schemas", "--strict", str(dest)], check=False)


def refresh_entry(source, target):
    try:
        if not os.access(binary, os.X_OK) or not source.is_file():
            raise FileNotFoundError
        with source.open("rb") as stream:
            data = stream.read(262145)
        # 只交接已知的原版启动命令，其他 Exec 和参数保持原样。
        data, count = re.subn(rb"(?m)^Exec=/usr/bin/google-chrome-stable(?=\s|$)", sender, data)
        if not count or len(data) > 262144:
            raise FileNotFoundError
    except FileNotFoundError:
        if not target.exists():
            return False
        old = target.read_bytes()
        if sender not in old and b"/run/ng-display/kde-browser" not in old:
            return False
        target.unlink()
        return True
    if target.exists() and target.read_bytes() == data:
        return False
    with tempfile.NamedTemporaryFile(dir=target.parent, delete=False) as tmp:
        tmp.write(data)
    os.replace(tmp.name, target)
    return True


def refresh():
    # 同一浏览器有多个桌面 ID，用户更换默认项后 KIO 可能换用另一个。
    # 仅镜像同一启动命令，不改 mimeapps，也不把其他浏览器重定向到这里。
    global aliases
    names = {source.name}
    for path in source.parent.glob("*.desktop"):
        try:
            if path.stat().st_size <= 262144 and re.search(
                    rb"(?m)^Exec=/usr/bin/google-chrome-stable(?=\s|$)", path.read_bytes()):
                names.add(path.name)
        except OSError:
            continue
    changed = False
    for name in names | aliases:
        changed |= refresh_entry(source.with_name(name), target.with_name(name))
    aliases = names
    return changed


def browser_fallback(message):
    # KDE 的方案关联可能由同时注册 http/https 的非浏览器接管。仅在
    # 门户选中这类受托管入口时查找已配置的浏览器，不更改用户的 MIME 表。
    _, payload = message.split(b":", 1)
    fields = base64.b64decode(payload.strip(), validate=True).decode().splitlines()
    if (len(fields) != 7 or not fields[5].startswith("desktop:") or
            not fields[6].startswith(("https://", "http://")) or
            not re.fullmatch(r"/tmp/asl-kde\.[A-Za-z0-9]{8}/wayland-[0-9]+", fields[0])):
        return message
    name = fields[5][8:]

    def read(path, section):
        cfg = configparser.ConfigParser(interpolation=None, strict=False, delimiters=("=",))
        cfg.read(path, encoding="utf8")
        return cfg[section] if section in cfg else {}

    def info(identifier):
        if not re.fullmatch(r"[A-Za-z0-9._+-]+\.desktop", identifier):
            return {}
        return read(source.with_name(identifier), "Desktop Entry")

    current = info(name)
    if "WebBrowser" in current.get("Categories", "").split(";") or not any(
            v in current.get("MimeType", "").split(";") for v in ("x-scheme-handler/http", "x-scheme-handler/https")):
        return message
    config = Path(os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config")
    choices = [read(config / "kdeglobals", "General").get("BrowserApplication", "")]
    for filename in ("kde-mimeapps.list", "mimeapps.list"):
        defaults = read(config / filename, "Default Applications")
        for mime in ("text/html", "x-scheme-handler/https", "x-scheme-handler/http"):
            choices.extend(defaults.get(mime, "").split(";"))
    for candidate in dict.fromkeys(choices):
        if not candidate or candidate == name or "WebBrowser" not in info(candidate).get("Categories", "").split(";"):
            continue
        entry = Path(fields[0]).parent / "kde-data/applications" / candidate
        if not entry.is_file():
            entry = source.with_name(candidate)
        # GIO 按原始 Exec 展开 %u/%U，保留本次用户点击的激活令牌。
        # 明确指定入口避免再次按 scheme 分派回发起者。
        if Path("/usr/bin/gio").is_file():
            result = subprocess.run(["/usr/bin/gio", "launch", str(entry), fields[6]], stderr=subprocess.DEVNULL)
            if result.returncode == 0:
                return None
    return message


aliases = set()
if __name__ == "__main__":
    if sys.argv[1:2] == ["send"]:
        # 只有门户把单个网页交给受托管的桌面入口时才需要读取关联。
        try:
            message = browser_fallback(message)
        except (OSError, ValueError, configparser.Error):
            pass
        if message is not None:
            deliver(directory, message)
        sys.exit()
    if sys.argv[1:] != ["watch"]:
        try:
            decoration_defaults()
        except (OSError, subprocess.SubprocessError):
            pass  # 主题组件失败不能阻止生成应用入口。
        # NG 提供已识别的入口。仅替换无附加选项的主 Exec，保留原文件和其他动作。
        for line in Path(__file__).with_name("embedded.list").read_text().splitlines():
            name, executable = line.split("\t")
            # 带独立安装监听的入口仍由 refresh 维护，避免重复写入。
            if name == source.name or not re.fullmatch(r"[A-Za-z0-9._+-]+\.desktop", name):
                continue
            try:
                with source.with_name(name).open("rb") as stream:
                    original = stream.read(262145)
                if len(original) > 262144:
                    continue
                pattern = rb"(?m)^Exec=" + re.escape(os.fsencode(executable)) + rb"([ \t]+%[uU])?$"
                updated, count = re.subn(pattern, sender + rb" desktop:" +
                                         name.encode() + rb"\1", original, count=1)
                if count:
                    with tempfile.NamedTemporaryFile(dir=target.parent, delete=False) as tmp:
                        tmp.write(updated)
                    os.replace(tmp.name, target.with_name(name))
            except OSError:
                continue
        refresh()
        sys.exit()
    # 订阅后再核对一次，补足首次扫描与开始监听之间的安装。无事件时阻塞。
    relay = socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM)
    relay.bind(str(runtime / "launcher.sock"))
    libc = ctypes.CDLL(None)
    fd = libc.inotify_init1(os.O_CLOEXEC)
    inputs = [relay]
    if fd >= 0:
        inputs.append(fd)
        for directory in (binary.parent, source.parent, Path("/opt")):
            libc.inotify_add_watch(fd, os.fsencode(directory), 0x3C8)
    dirty = True
    while True:
        if dirty:
            # 软件包事务中目录可能短暂不可读，不能让索引刷新阻断外部链接。
            try:
                if refresh():
                    child = subprocess.Popen(["kbuildsycoca6"], stdin=subprocess.DEVNULL)
                    threading.Thread(target=child.wait, daemon=True).start()
            except OSError:
                pass
        ready = select.select(inputs, [], [])[0]
        if relay in ready:
            msg = relay.recv(4097)
            if len(msg) <= 4096 and re.fullmatch(rb"ASL_KDE_BROWSER_[a-f0-9-]{36}:[A-Za-z0-9+/=]+\n", msg):
                os.write(2, msg)
        dirty = fd in ready
        if not dirty:
            continue
        os.read(fd, 65536)
        while select.select(inputs, [], [], 0.3)[0] == [fd]:
            os.read(fd, 65536)
