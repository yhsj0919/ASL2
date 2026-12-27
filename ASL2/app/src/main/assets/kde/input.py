"""KWin private zwp_input_method_v1 to the Android session IME."""
import os
import select
import socket
import struct

wl = socket.socket(fileno=int(os.environ["WAYLAND_SOCKET"]))
host = socket.socket(socket.AF_UNIX)
host.connect("\0" + os.environ["ASL_KDE_INPUT"])


def word(n):
    return struct.pack("<I", n)


def string(data):
    return word(len(data) + 1) + data + bytes(4 - len(data) % 4)


def send(obj, op, payload=b""):
    wl.sendall(word(obj) + word((len(payload) + 8) << 16 | op) + payload)


def event(obj, op, data):
    global context, serial
    if obj == 1 and op == 0:
        raise RuntimeError("KWin input protocol error")
    if obj == 2 and op == 0:
        name, size = struct.unpack_from("<II", data)
        interface = data[8:7 + size]
        if interface == b"zwp_input_method_v1":
            send(2, 0, word(name) + string(interface) + word(1) + word(3))
    elif obj == 3:
        target, = struct.unpack("<I", data)
        if op == 0:
            context, serial = target, 0
            host.sendall(b"focus\n")
        elif op == 1:
            send(target, 0)
            if context == target:
                context = 0
                host.sendall(b"blur\n")
    elif obj == context and op == 4:
        serial, = struct.unpack("<I", data)


send(1, 1, word(2))
context = serial = 0
pending = lines = b""
while True:
    ready = select.select([wl, host], [], [])[0]
    if wl in ready:
        chunk = wl.recv(65536)
        if not chunk:
            break
        pending += chunk
        while len(pending) >= 8:
            obj, op, size = struct.unpack_from("<IHH", pending)
            if size < 8 or size % 4:
                raise ValueError("invalid Wayland frame")
            if len(pending) < size:
                break
            event(obj, op, pending[8:size])
            pending = pending[size:]
    if host in ready:
        chunk = host.recv(65536)
        if not chunk:
            break
        lines += chunk
        while b"\n" in lines:
            line, lines = lines.split(b"\n", 1)
            action, _, encoded = line.partition(b" ")
            if not context or len(encoded) > 130960:
                continue
            text = string(bytes.fromhex(encoded.decode("ascii")))
            if action == b"commit":
                send(context, 1, word(serial) + text)
            elif action == b"preedit":
                send(context, 2, word(serial) + text + string(b""))
