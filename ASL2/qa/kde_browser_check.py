"""python -I -S ASL2/qa/kde_browser_check.py — 无需 KDE、设备或实际浏览器。"""
import base64
import configparser
import os
from pathlib import Path
import posixpath
import socket
import subprocess
import sys
import unittest
from unittest.mock import patch


ASSET = Path(__file__).resolve().parents[1] / "app/src/main/assets/kde/browser-entry.py"
PREFIX = b"ASL_KDE_BROWSER_12345678-1234-1234-1234-123456789abc:"
SCRIPT = compile(ASSET.read_bytes(), str(ASSET), "exec")
RUNTIME = "/tmp/asl-kde.abcd0123"
DISPLAY = RUNTIME + "/wayland-1"
URL = "https://example.invalid/中文?x=1&y=%27$HOME"


def read_config(cfg, path, **kwargs):
    # 模拟非浏览器接管 https，用户在 KDE 设置中仍选中另一款浏览器。
    data = {
        "client.desktop": "[Desktop Entry]\nMimeType=x-scheme-handler/https;",
        "kdeglobals": "[General]\nBrowserApplication=other.desktop",
        "other.desktop": "[Desktop Entry]\nCategories=WebBrowser;",
    }
    cfg.read_string(data.get(path.name, ""))


class SenderTest(unittest.TestCase):
    def invoke(self, *args, display="wayland-1", token="click:1", gio_status=None, reject=False):
        env = dict(XDG_RUNTIME_DIR=RUNTIME, WAYLAND_DISPLAY=display, DISPLAY=":2",
                   DBUS_SESSION_BUS_ADDRESS="unix:path=/run/user/1000/bus", XDG_ACTIVATION_TOKEN=token,
                   XDG_CONFIG_HOME="/nonexistent")
        # Windows 没有 Unix 数据报。按客体路径语义检查 connect、整包内容和关闭时机。
        with patch.dict(os.environ, env, clear=True), patch.object(os, "path", posixpath), \
                patch.object(sys, "argv", [str(ASSET), "send", *args]), \
                patch("_socket.AF_UNIX", 1, create=True), patch("_socket.socket") as client, \
                patch.object(configparser.ConfigParser, "read", read_config), \
                patch.object(Path, "is_file", return_value=True), patch.object(subprocess, "run") as launch, \
                self.assertRaises(SystemExit) as stopped:
            launch.return_value.returncode = gio_status
            exec(SCRIPT, {"__name__": "__main__", "SESSION_PREFIX": PREFIX})
        if gio_status is None:
            launch.assert_not_called()
        else:
            launch.assert_called_once()
            self.assertEqual(launch.call_args.args[0][-1], URL)
            self.assertEqual(Path(launch.call_args.args[0][-2]).name, "other.desktop")
        if reject:
            self.assertEqual(stopped.exception.code, 1)
        else:
            self.assertIsNone(stopped.exception.code)
        if reject or gio_status == 0:
            client.assert_not_called()
            return
        client.assert_called_once_with(1, socket.SOCK_DGRAM)
        conn = client.return_value
        conn.connect.assert_called_once_with(RUNTIME + "/launcher.sock")
        fields = [DISPLAY, env["DBUS_SESSION_BUS_ADDRESS"], ":2", "", token, *args]
        frame = PREFIX + base64.b64encode(("\n".join(fields) + "\n").encode()) + b"\n"
        conn.send.assert_called_once_with(frame)
        conn.close.assert_called_once()

    def test_menu_and_urls(self):
        self.invoke(token="")
        self.invoke(URL, display=DISPLAY)
        self.invoke("--incognito", URL, "file:///tmp/a b")
        self.invoke("desktop:client.desktop", "file:///tmp/a")

    def test_oversize_and_invalid_fields(self):
        self.invoke(URL + "x" * 4096, reject=True)
        self.invoke(URL + "\n--incognito", reject=True)
        self.invoke(URL, token="x\rdesktop:client.desktop", reject=True)

    def test_mime_fallback(self):
        self.invoke("desktop:client.desktop", URL, gio_status=0)
        self.invoke("desktop:client.desktop", URL, gio_status=1)


if __name__ == "__main__":
    unittest.main()
