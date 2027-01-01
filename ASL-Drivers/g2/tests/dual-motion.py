# 临时验收动画。在同一 XWayland 根窗口两侧持续制造独立损伤，
# 防止把鼠标采样率或终端限帧当作合成器的刷新率。退出即销毁两个窗口。
import ctypes as c
import argparse
import time

args = argparse.ArgumentParser()
args.add_argument("seconds", type=int, nargs="?", default=14)
args.add_argument("outputs", choices=("both", "left", "right"), nargs="?", default="both")
options = args.parse_args()

x = c.CDLL("libX11.so.6")
x.XOpenDisplay.restype = x.XDefaultGC.restype = c.c_void_p
d = c.c_void_p(x.XOpenDisplay(None))
assert d
screen = x.XDefaultScreen(d)
root = x.XDefaultRootWindow(d)
gc = c.c_void_p(x.XDefaultGC(d, screen))
w = x.XDisplayWidth(d, screen)
h = x.XDisplayHeight(d, screen)
print("XWayland", w, h, flush=True)
attrs = (c.c_long * 16)()
attrs[11] = 1  # override_redirect in XSetWindowAttributes (LP64)
windows = []
for left in [60, w - 530]:
    win = x.XCreateSimpleWindow(d, root, left, 50, 460, 280, 0, 0, 0x0b2141)
    x.XChangeWindowAttributes(d, win, 1 << 9, attrs)
    if options.outputs == "both" or options.outputs == ("left" if not windows else "right"):
        x.XMapRaised(d, win)
    windows.append(win)
start = time.monotonic()
i = 0
geometry = (c.c_uint * 6)()
root_id = c.c_ulong()
while time.monotonic() - start < options.seconds:
    # 长测期间 XWayland 根窗口随 KScreen 变化。重新定位后仍由两块
    # 屏各自刷新，避免拔插后两段动画都留在主屏或超出桌面。
    if i % 80 == 0:
        x.XGetGeometry(d, root, c.byref(root_id), *(c.byref(geometry, j * 4) for j in range(6)))
        if geometry[2] != w:
            w = geometry[2]
            x.XMoveWindow(d, windows[1], w - 530, 50)
    for win in windows:
        x.XSetForeground(d, gc, 0x0b2141)
        x.XFillRectangle(d, win, gc, 0, 0, 460, 280)
        x.XSetForeground(d, gc, 0x28DBAC)
        x.XFillRectangle(d, win, gc, i % 400, 25, 60, 230)
    x.XFlush(d)
    i += 2
    time.sleep(0.005)
x.XCloseDisplay(d)
