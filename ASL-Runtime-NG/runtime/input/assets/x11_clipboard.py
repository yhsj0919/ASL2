"""Text selection bridge for an isolated NG XWayland display."""

from Xlib import X, Xatom, display, error, protocol
from Xlib.ext import xfixes

MAX_BYTES = 65536


class X11Clipboard:
    def __init__(self, report):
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
        self.display.xfixes_query_version()
        self.display.xfixes_select_selection_input(
            self.window, self.clipboard, xfixes.XFixesSetSelectionOwnerNotifyMask
        )
        self.display.flush()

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

