"""Text selection bridge for an isolated NG XWayland display."""

from Xlib import X, Xatom, display, error, protocol
from Xlib.ext import xfixes
from Xlib.protocol import rq

MAX_BYTES = 65536


class _CursorImageAndName(rq.ReplyRequest):
    # XFixes 2.0, GetCursorImageAndName. The name follows the ARGB image.
    _request = rq.Struct(rq.Card8("opcode"), rq.Opcode(25), rq.RequestLength())
    _reply = rq.Struct(
        rq.ReplyCode(), rq.Pad(1), rq.Card16("sequence_number"), rq.ReplyLength(),
        rq.Int16("x"), rq.Int16("y"), rq.Card16("width"), rq.Card16("height"),
        rq.Card16("hot_x"), rq.Card16("hot_y"), rq.Pad(8),
        rq.Card16("name_bytes"), rq.Pad(2), rq.Binary("payload"),
    )


def _unnamed_cursor_hit(reply):
    # X11 核心字体光标和自绘控件可能没有名字。只检查 XFixes 给出的
    # 光标透明度轮廓，不读取窗口图像。I 形插入光标的热点在中间，且
    # 竖干比两端窄。箭头、手形和窗口缩放指针不能仅靠位置触发键盘。
    w, h = reply.width, reply.height
    if not (3 <= w <= 192 and 8 <= h <= 192 and len(reply.payload) >= 4 * w * h):
        return "unknown"
    mask = reply.payload[3:4*w*h:4]  # ARM64 little-endian ARGB
    # 排版编辑器会在 I 形旁追加对齐提示。只取热点连通的主体，
    # 保留下面对两端、竖干和热点的约束，避免把箭头或十字当正文。
    if not (0 <= reply.hot_x < w and 0 <= reply.hot_y < h):
        return "unknown"
    pending = [(reply.hot_x, reply.hot_y)]
    body = bytearray(w*h)
    while pending:
        x, y = pending.pop()
        if not (0 <= x < w and 0 <= y < h):
            continue
        i = y*w+x
        if body[i] or mask[i] < 128:
            continue
        body[i] = 255
        pending.extend(((x-1,y), (x+1,y), (x,y-1), (x,y+1)))
    if body[reply.hot_y*w+reply.hot_x]:
        mask = body
    rows = []
    for y in range(h):
        xs = [x for x, alpha in enumerate(mask[y*w:(y+1)*w]) if alpha >= 128]
        if xs:
            rows.append((y, xs[0], xs[-1]))
    if len(rows) < 8 or rows[-1][0] - rows[0][0] + 1 != len(rows):
        return "unknown"
    widths = [r - l + 1 for _, l, r in rows]
    k = max(2, len(rows) // 4)
    stem = rows[k:-k]
    if (abs(2*reply.hot_y - rows[0][0] - rows[-1][0]) <= max(4, len(rows)//3)
            and max(widths) < len(rows)
            and min(max(widths[:k]), max(widths[-k:])) >= max(widths[k:-k]) + 2
            and all(l <= reply.hot_x + 1 and r >= reply.hot_x - 1 and
                    r - l + 1 <= max(4, len(rows)//3) for _, l, r in stem)):
        return "yes"
    return "unknown"


def _cursor_hit(reply):
    offset = 4 * reply.width * reply.height
    end = offset + reply.name_bytes
    if end > len(reply.payload):
        return "unknown"
    if not reply.name_bytes:
        return _unnamed_cursor_hit(reply)
    name = reply.payload[offset:end].lower().replace(b"-", b"_")
    if name in (b"text", b"vertical_text", b"xterm", b"ibeam", b"i_beam"):
        return "yes"
    if name in (b"default", b"arrow", b"left_ptr", b"right_ptr", b"pointer",
                b"hand", b"hand1", b"hand2", b"pointing_hand", b"grab", b"grabbing"):
        return "no"
    return _unnamed_cursor_hit(reply)


class X11Clipboard:
    def __init__(self, report, cursor_only=False):
        self.report = report
        self.display = display.Display()
        self.window = self.display.screen().root.create_window(
            0, 0, 1, 1, 0, X.CopyFromParent, event_mask=X.PropertyChangeMask
        )
        self.clipboard = self.display.intern_atom("CLIPBOARD")
        self.utf8 = self.display.intern_atom("UTF8_STRING")
        self.targets = self.display.intern_atom("TARGETS")
        self.property = self.display.intern_atom("NG_CLIPBOARD_TEXT")
        self.incr = self.display.intern_atom("INCR")
        self.owned = None
        self.chunks = None
        version = self.display.xfixes_query_version()
        self.cursor_names = version.major_version >= 2
        if cursor_only:
            # 嵌套桌面由 Wayland 桥管理剪贴板，XIM 只需要指针。
            return
        self.display.xfixes_select_selection_input(
            self.window, self.clipboard, xfixes.XFixesSetSelectionOwnerNotifyMask
        )
        self.display.flush()

    def cursor_hit(self):
        if not self.cursor_names:
            return "unknown"
        connection = self.display.display
        try:
            reply = _CursorImageAndName(
                display=connection, opcode=connection.get_extension_major(xfixes.extname)
            )
            # Reading the reply may also have drained selection events from the fd.
            self._dispatch_events()
            return _cursor_hit(reply)
        except (error.XError, error.ConnectionClosedError, OSError):
            return "unknown"

    def set_text(self, value):
        if len(value) > MAX_BYTES:
            return
        self.owned = value
        self.window.set_selection_owner(self.clipboard, X.CurrentTime)
        self.display.flush()

    def report_text(self, value):
        if 0 < len(value) <= MAX_BYTES:
            self.report(b"clipboard " + value.decode("utf-8", errors="replace").encode().hex().encode() + b"\n")

    def read_property(self):
        value = self.window.get_property(self.property, X.AnyPropertyType, 0, MAX_BYTES // 4)
        self.window.delete_property(self.property)
        return value

    def selection_request(self, event):
        property_id = event.property or event.target
        if self.owned is None:
            property_id = X.NONE
        elif event.target == self.targets:
            event.requestor.change_property(property_id, Xatom.ATOM, 32, [self.targets, self.utf8, Xatom.STRING])
        elif event.target == self.utf8:
            event.requestor.change_property(property_id, self.utf8, 8, self.owned)
        elif event.target == Xatom.STRING:
            event.requestor.change_property(property_id, Xatom.STRING, 8,
                                            self.owned.decode("utf-8").encode("latin-1", errors="replace"))
        else:
            property_id = X.NONE
        event.requestor.send_event(protocol.event.SelectionNotify(
            time=event.time, requestor=event.requestor, selection=event.selection,
            target=event.target, property=property_id
        ))

    def dispatch(self, fd, condition):
        try:
            self._dispatch_events()
        except error.ConnectionClosedError:
            return False
        return True

    def _dispatch_events(self):
        while self.display.pending_events():
            event = self.display.next_event()
            if (isinstance(event, xfixes.SelectionNotify)
                    and event.sub_code == xfixes.XFixesSetSelectionOwnerNotify):
                if event.owner not in (X.NONE, self.window):
                    self.chunks = None
                    self.window.convert_selection(self.clipboard, self.utf8, self.property, event.timestamp)
            elif event.type == X.SelectionRequest:
                self.selection_request(event)
            elif event.type == X.SelectionClear:
                self.owned = None
            elif event.type == X.SelectionNotify and event.property == self.property:
                value = self.read_property()
                if value is not None and value.property_type == self.incr:
                    self.chunks = bytearray()
                elif value is not None and not value.bytes_after and value.format == 8:
                    self.report_text(bytes(value.value))
            elif (event.type == X.PropertyNotify and event.atom == self.property
                  and event.state == X.PropertyNewValue and self.chunks is not None):
                value = self.read_property()
                if value is not None:
                    if not len(value.value):
                        self.report_text(bytes(self.chunks))
                        self.chunks = None
                    elif value.bytes_after or len(self.chunks) + len(value.value) > MAX_BYTES:
                        self.chunks = None
                    else:
                        self.chunks.extend(value.value)
        self.display.flush()
        return True

