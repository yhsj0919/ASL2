"""在有 python3-xlib 的客体中直接执行，不需要 X server。"""
import sys
import unittest
from pathlib import Path
from types import SimpleNamespace

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "assets"))
from x11_clipboard import _cursor_hit


def cursor(name=b"", rows=(), hot=(4, 7)):
    # 每个整数是居中一行的不透明像素数。按 ARM64 上 XFixes 的字节序构造。
    image = bytearray()
    for size in rows:
        for x in range(9):
            image.extend((0, 0, 0, 255 if 2 * abs(x - 4) < size else 0))
    return SimpleNamespace(width=9, height=len(rows), name_bytes=len(name),
                           payload=bytes(image) + name, hot_x=hot[0], hot_y=hot[1])


class CursorHitTest(unittest.TestCase):
    beam = [7, 7] + [1] * 11 + [7, 7]

    def test_name_wins_over_shape(self):
        for name in (b"XTerm", b"vertical-text", b"I_BEAM", b"text"):
            self.assertEqual(_cursor_hit(cursor(name, [1] * 15)), "yes")
        for name in (b"left_ptr", b"hand2", b"arrow", b"grab", b"default"):
            self.assertEqual(_cursor_hit(cursor(name, self.beam)), "no")

    def test_nameless_text_cursor(self):
        self.assertEqual(_cursor_hit(cursor(rows=self.beam)), "yes")
        self.assertEqual(_cursor_hit(cursor(rows=self.beam, hot=(0, 0))), "unknown")

    def test_alignment_hint_next_to_beam(self):
        reply = cursor(rows=self.beam)
        pixels = bytearray(reply.payload)
        for y in (3, 5, 7):
            for x in (6, 7, 8):
                pixels[4*(9*y+x)+3] = 255
        reply.payload = bytes(pixels)
        self.assertEqual(_cursor_hit(reply), "yes")

    def test_other_shapes_do_not_request_keyboard(self):
        for rows in ([0] * 15, [1] * 7 + [9] + [1] * 7, [1, 3, 5, 7, 9] + [3] * 10,
                     [7] + [1] * 5 + [0] + [1] * 5 + [7], [1] * 15):
            self.assertEqual(_cursor_hit(cursor(rows=rows)), "unknown")

    def test_short_reply(self):
        for name in (b"text", b""):
            reply = cursor(name, self.beam)
            reply.payload = reply.payload[:-1]
            self.assertEqual(_cursor_hit(reply), "unknown")


if __name__ == "__main__":
    unittest.main()
