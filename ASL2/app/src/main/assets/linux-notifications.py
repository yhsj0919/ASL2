# Adapted from ALR app/src/main/assets/guest/alr_integration.py.
import base64
import json
import os
import sys
import time

from gi.repository import Gio, GLib

def send(event):
    print('ASL_EVENT ' + json.dumps(event, ensure_ascii=True), flush=True)

class Notifications:
    def __init__(self):
        self.live = {}
        self.next_id = 1
        self.revision = 0
        self.enabled = False
        interface = Gio.DBusNodeInfo.new_for_xml('''
        <node><interface name="org.freedesktop.Notifications">
          <method name="GetCapabilities"><arg type="as" direction="out"/></method>
          <method name="GetServerInformation"><arg type="s" direction="out"/><arg type="s" direction="out"/><arg type="s" direction="out"/><arg type="s" direction="out"/></method>
          <method name="Notify">
            <arg type="s" direction="in"/><arg type="u" direction="in"/><arg type="s" direction="in"/>
            <arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="as" direction="in"/>
            <arg type="a{sv}" direction="in"/><arg type="i" direction="in"/><arg type="u" direction="out"/>
          </method>
          <method name="CloseNotification"><arg type="u" direction="in"/></method>
          <signal name="NotificationClosed"><arg type="u"/><arg type="u"/></signal>
          <signal name="ActionInvoked"><arg type="u"/><arg type="s"/></signal>
        </interface></node>''').interfaces[0]
        self.bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
        self.bus.register_object('/org/freedesktop/Notifications', interface, self.call)
        self.owner = Gio.bus_own_name_on_connection(self.bus, 'org.freedesktop.Notifications',
                                                    Gio.BusNameOwnerFlags.NONE, None, None)

    def allocate(self):
        while self.next_id in self.live:
            self.next_id = self.next_id % 0xffffffff + 1
        identifier = self.next_id
        self.next_id = identifier % 0xffffffff + 1
        return identifier

    def remove(self, identifier):
        entry = self.live.pop(identifier)
        if entry["timer"]:
            GLib.source_remove(entry["timer"])
        return entry

    def can_update(self, identifier, sender):
        owner = self.live[identifier]["sender"]
        if owner == sender:
            return True
        # Successive notify-send -r invocations each open a new connection.
        # Permit continuation after the old sender has left this session bus.
        try:
            alive, = self.bus.call_sync(
                'org.freedesktop.DBus', '/org/freedesktop/DBus', 'org.freedesktop.DBus',
                'NameHasOwner', GLib.Variant('(s)', (owner,)), GLib.VariantType.new('(b)'),
                Gio.DBusCallFlags.NONE, 500, None).unpack()
            return not alive
        except GLib.Error:
            return False

    def close(self, identifier, reason):
        entry = self.remove(identifier)
        send({"id": identifier, "close": True})
        self.bus.emit_signal(entry["sender"], '/org/freedesktop/Notifications',
                             'org.freedesktop.Notifications', 'NotificationClosed',
                             GLib.Variant('(uu)', (identifier, reason)))

    def expire(self, identifier, revision, reason):
        entry = self.live.get(identifier)
        if entry and entry["revision"] == revision:
            entry["timer"] = None
            self.close(identifier, reason)
        return GLib.SOURCE_REMOVE

    def set_enabled(self, enabled):
        self.enabled = enabled
        if not enabled:
            for identifier in list(self.live):
                self.close(identifier, 4)

    def call(self, _bus, sender, _path, _interface, method, params, invocation):
        if method == 'Notify':
            app, replaces, _, title, body, buttons, hints, timeout = params.unpack()
            identifier = replaces or self.allocate()
            if identifier in self.live:
                if not self.can_update(identifier, sender):
                    invocation.return_dbus_error('org.freedesktop.DBus.Error.AccessDenied', '')
                    return
                # Replacement retains its ID and must not dismiss the old card.
                self.remove(identifier)
            if len(self.live) >= 128:
                self.close(next(iter(self.live)), 4)
            self.revision += 1
            entries = list(zip(buttons[::2], buttons[1::2]))[:12]
            # Android only needs a short per-revision token. Return the original
            # D-Bus action key to the sender, even when it contains a long URI.
            actions = {"default" if key == "default" else str(i): key
                       for i, (key, _) in enumerate(entries)}
            entry = self.live[identifier] = {
                "sender": sender, "actions": actions, "revision": self.revision,
                "resident": bool(hints.get("resident")), "timer": None,
            }
            if self.enabled:
                # A zero timeout is persistent. Give normal messages a default
                # lifetime, but keep critical messages until acknowledged.
                if timeout < 0:
                    timeout = 0 if hints.get('urgency') == 2 else 10000
                send({'id': identifier, 'revision': self.revision, 'app': app[:120],
                      'title': title[:200], 'body': body[:2048], 'desktop': hints.get('desktop-entry', ''),
                      'urgency': hints.get('urgency', 1), 'progress': hints.get('value', -1),
                      'silent': hints.get('suppress-sound', False),
                      'actions': [{'key': str(i), 'label': label[:64]} for i, (key, label)
                                  in enumerate(entries) if key != "default"]})
                if timeout > 0:
                    entry["timer"] = GLib.timeout_add(timeout, self.expire, identifier, self.revision, 1)
            else:
                # The same bus may remain alive solely for media or tray items.
                entry["timer"] = GLib.idle_add(self.expire, identifier, self.revision, 4)
            invocation.return_value(GLib.Variant('(u)', (identifier,)))
        elif method == 'CloseNotification':
            identifier, = params.unpack()
            if identifier not in self.live or not self.can_update(identifier, sender):
                invocation.return_dbus_error('org.freedesktop.DBus.Error.InvalidArgs', '')
                return
            self.close(identifier, 3)
            invocation.return_value(None)
        elif method == 'GetCapabilities':
            invocation.return_value(GLib.Variant('(as)', (['body', 'actions'],)))
        elif method == 'GetServerInformation':
            invocation.return_value(GLib.Variant('(ssss)', ('ASL', 'ASL', '1', '1.2')))

    def tray_attention(self, desktop, title, icon_id):
        identifier = self.allocate()
        send({'id': identifier, 'desktop': desktop, 'app': title, 'tray': True,
              'activateTray': icon_id, 'actions': []})

    def feedback(self, message):
        identifier = message['id']
        entry = self.live.get(identifier)
        if not entry or message.get('revision') != entry["revision"]:
            return
        if message.get("unavailable"):
            self.close(identifier, 4)
        elif message.get("dismiss"):
            self.close(identifier, 2)
        elif self.enabled:
            key = message.get("action")
            if key in entry["actions"]:
                self.bus.emit_signal(entry["sender"], '/org/freedesktop/Notifications',
                                     'org.freedesktop.Notifications', 'ActionInvoked',
                                     GLib.Variant('(us)', (identifier, entry["actions"][key])))
                if entry["resident"]:
                    return
            elif key != 'default':
                return
            self.close(identifier, 2)



class TrayAttention:
    watchers = ('org.kde.StatusNotifierWatcher', 'org.freedesktop.StatusNotifierWatcher')
    items = ('org.kde.StatusNotifierItem', 'org.freedesktop.StatusNotifierItem')

    def __init__(self, bus, attention):
        self.bus = bus
        self.attention = attention
        self.paths = {}
        self.interfaces = {}
        self.titles = {}
        self.enabled = False
        self.notified = {}
        self.bursts = {}
        xml = """
        <node><interface name="WATCHER">
          <method name="RegisterStatusNotifierItem"><arg type="s" direction="in"/></method>
          <method name="RegisterStatusNotifierHost"><arg type="s" direction="in"/></method>
          <property name="RegisteredStatusNotifierItems" type="as" access="read"/>
          <property name="IsStatusNotifierHostRegistered" type="b" access="read"/>
          <property name="ProtocolVersion" type="i" access="read"/>
          <signal name="StatusNotifierItemRegistered"><arg type="s"/></signal>
          <signal name="StatusNotifierItemUnregistered"><arg type="s"/></signal>
        </interface></node>"""
        self.owners = []
        for name in self.watchers:
            interface = Gio.DBusNodeInfo.new_for_xml(xml.replace('WATCHER', name)).interfaces[0]
            bus.register_object('/StatusNotifierWatcher', interface, self.register, self.property, None)
            self.owners.append(Gio.bus_own_name_on_connection(
                bus, name, Gio.BusNameOwnerFlags.NONE, None, None))
        for interface in self.items:
            for signal in ('NewIcon', 'NewStatus'):
                bus.signal_subscribe(None, interface, signal, None, None,
                                     Gio.DBusSignalFlags.NONE, self.changed)
        bus.signal_subscribe('org.freedesktop.DBus', 'org.freedesktop.DBus', 'NameOwnerChanged',
                             '/org/freedesktop/DBus', None, Gio.DBusSignalFlags.NONE, self.disconnected)

    def peer(self, method, name, result):
        return self.bus.call_sync('org.freedesktop.DBus', '/org/freedesktop/DBus',
                                  'org.freedesktop.DBus', method, GLib.Variant('(s)', (name,)),
                                  GLib.VariantType.new(result), Gio.DBusCallFlags.NONE, 1000, None).unpack()[0]

    def register(self, _bus, sender, _path, _interface, method, args, reply):
        if method == 'RegisterStatusNotifierItem':
            service, = args.unpack()
            path = service if service.startswith('/') else '/StatusNotifierItem'
            try:
                if not service.startswith('/') and self.peer('GetNameOwner', service, '(s)') != sender:
                    raise ValueError('Tray item belongs to another connection')
                pid = self.peer('GetConnectionUnixProcessID', sender, '(u)')
            except (GLib.Error, ValueError) as exc:
                reply.return_dbus_error('org.freedesktop.DBus.Error.InvalidArgs', str(exc))
                return
            key = sender, path
            if key not in self.paths:
                desktop = self.identity(pid)
                self.paths[key] = desktop or service
                self.interfaces[key] = _interface.replace('Watcher', 'Item')
                GLib.idle_add(self.describe, key)
                self.emit('StatusNotifierItemRegistered', sender + path)
        reply.return_value(None)

    def describe(self, key):
        if key not in self.paths:
            return GLib.SOURCE_REMOVE
        owner, path = key
        event = {'trayItem': owner + path, 'desktop': self.paths[key][:200]}
        try:
            props = self.bus.call_sync(
                owner, path, 'org.freedesktop.DBus.Properties', 'GetAll',
                GLib.Variant('(s)', (self.interfaces[key],)), None,
                Gio.DBusCallFlags.NO_AUTO_START, 350, None).unpack()[0]
            self.titles[key] = event['title'] = props.get('Title', '')[:120]
            event['icon'] = props.get('IconName', '')[:160]
            icons = [(width, bytes(pixels)) for width, height, pixels in props.get('IconPixmap', [])
                     if 0 < width == height <= 128 and len(pixels) == width * height * 4]
            if icons:
                size, pixels = min(icons, key=lambda item: abs(item[0] - 64))
                event.update(size=size, pixels=base64.b64encode(pixels).decode('ascii'))
        except (GLib.Error, ValueError, TypeError, AttributeError):
            pass
        send(event)
        return GLib.SOURCE_REMOVE

    def activate(self, name, menu):
        for (owner, path), interface in self.interfaces.items():
            if name == owner + path:
                self.bus.call(owner, path, interface, 'ContextMenu' if menu else 'Activate',
                              GLib.Variant('(ii)', (0, 0)), None,
                              Gio.DBusCallFlags.NO_AUTO_START, 500, None, None)
                break

    def emit(self, signal, name):
        for interface in self.watchers:
            self.bus.emit_signal(None, '/StatusNotifierWatcher', interface, signal,
                                 GLib.Variant('(s)', (name,)))

    def property(self, _bus, _sender, _path, _interface, name):
        return {
            'RegisteredStatusNotifierItems': GLib.Variant('as', [s + p for s, p in self.paths]),
            'IsStatusNotifierHostRegistered': GLib.Variant('b', True),
            'ProtocolVersion': GLib.Variant('i', 0),
        }[name]

    def disconnected(self, _bus, _sender, _path, _interface, _signal, args):
        name, _, owner = args.unpack()
        if owner or not name.startswith(':'):
            return
        for key in [key for key in self.paths if key[0] == name]:
            self.paths.pop(key)
            self.interfaces.pop(key, None)
            send({'removeTrayItem': ''.join(key)})
            self.titles.pop(key, None)
            self.emit('StatusNotifierItemUnregistered', ''.join(key))
        for entries in (self.bursts, self.notified):
            for key in [key for key in entries if key[0] == name]:
                del entries[key]

    @staticmethod
    def identity(pid):
        try:
            with open(f'/proc/{pid}/environ', 'rb') as process:
                for entry in process.read().split(b'\0'):
                    if entry.startswith(b'ASL_DESKTOP_ID='):
                        return entry.partition(b'=')[2].decode('utf-8', errors='replace')[:200]
        except OSError:
            pass
        return ''

    def icon_burst(self, key, now):
        first, count = self.bursts.get(key, (now, 0))
        count = count + 1 if now - first <= 4 else 1
        self.bursts[key] = (now if count == 1 else first, count)
        return count == 3

    def changed(self, _bus, sender, path, _interface, signal, args):
        key = sender, path
        desktop = self.paths.get(key)
        if desktop and signal == 'NewIcon':
            GLib.idle_add(self.describe, key)
        if not self.enabled or not desktop:
            return
        now = time.monotonic()
        if signal == 'NewStatus':
            if args.unpack() != ('NeedsAttention',):
                return
        elif not self.icon_burst(key, now):
            return
        self.report(key, desktop, now)

    def report(self, key, desktop, now):
        if now - self.notified.get(key, float('-inf')) >= 20:
            self.notified[key] = now
            self.attention(desktop, self.titles.get(key, ''), ''.join(key))


class MediaPlayers:
    interface = 'org.mpris.MediaPlayer2'
    path = '/org/mpris/MediaPlayer2'

    def __init__(self, bus):
        self.bus = bus

    def call(self, name, path, interface, method, args=None):
        return self.bus.call_sync(name, path, interface, method, args, None,
                                  Gio.DBusCallFlags.NO_AUTO_START, 500, None)

    def properties(self, name, interface):
        return self.call(name, self.path, 'org.freedesktop.DBus.Properties',
                         'GetAll', GLib.Variant('(s)', (interface,))).unpack()[0]

    def current(self):
        dbus = 'org.freedesktop.DBus'
        names, = self.call(dbus, '/org/freedesktop/DBus', dbus, 'ListNames').unpack()
        paused = None
        for name in sorted(names):
            if not name.startswith(self.interface + '.'):
                continue
            try:
                player = self.properties(name, self.interface + '.Player')
                status = player.get('PlaybackStatus')
                if status not in ('Playing', 'Paused'):
                    continue
                root = self.properties(name, self.interface)
            except GLib.Error:
                continue
            track = player.get('Metadata', {})
            controls = player.get('CanControl', False)
            state = {
                'name': name, 'app': root.get('Identity', name),
                'desktop': root.get('DesktopEntry', ''),
                'title': track.get('xesam:title', ''), 'artist': ', '.join(track.get('xesam:artist', [])),
                'album': track.get('xesam:album', ''), 'playing': status == 'Playing',
                'position_us': player.get('Position', -1), 'duration_us': track.get('mpris:length', -1),
                'artwork': track.get('mpris:artUrl', ''),
                'track': track.get('mpris:trackid', ''),
                'seek': controls and player.get('CanSeek', False),
                'play': controls and player.get('CanPlay', False),
                'pause': controls and player.get('CanPause', False),
                'previous': controls and player.get('CanGoPrevious', False),
                'next': controls and player.get('CanGoNext', False),
            }
            if state['playing']:
                return state
            if paused is None:
                paused = state
        return paused

service = Notifications()
tray = TrayAttention(service.bus, service.tray_attention)
players = MediaPlayers(service.bus)
service.enabled = os.environ.get("ASL_EVENTS") == "1"
tray.enabled = os.environ.get("ASL_TRAY") == "1"
media_enabled = os.environ.get("ASL_MUSIC") == "1"

def ready():
    send({"address": os.environ["DBUS_SESSION_BUS_ADDRESS"]})
    return GLib.SOURCE_REMOVE

GLib.idle_add(ready)

def poll_media():
    if media_enabled:
        try:
            send({"media": players.current()})
        except GLib.Error as e:
            print(e, file=sys.stderr)
    return GLib.SOURCE_CONTINUE

loop = GLib.MainLoop()

pending = b""

def receive(fd, _condition):
    global pending, media_enabled
    chunk = os.read(fd, 65536)
    if not chunk:
        loop.quit()
        return GLib.SOURCE_REMOVE
    pending += chunk
    while b"\n" in pending:
        line, pending = pending.split(b"\n", 1)
        message = json.loads(line)
        if "enabled" in message:
            service.set_enabled(message["enabled"])
        elif "trayEnabled" in message:
            if tray.enabled != message["trayEnabled"]:
                tray.enabled = message["trayEnabled"]
                tray.bursts.clear()
                tray.notified.clear()
        elif "mediaEnabled" in message:
            media_enabled = message["mediaEnabled"]
            poll_media()
        elif media_enabled and "player" in message:
            command = message["command"]
            args = None
            if command == "SetPosition":
                args = GLib.Variant("(ox)", (message["track"], message["position"]))
            try:
                players.call(message["player"], players.path, players.interface + ".Player", command, args)
                poll_media()
            except GLib.Error as error:
                print(error, file=sys.stderr)
        elif "trayItem" in message:
            tray.activate(message["trayItem"], message.get("menu", False))
        elif "revision" in message:
            service.feedback(message)
    return GLib.SOURCE_CONTINUE

GLib.io_add_watch(sys.stdin.fileno(), GLib.PRIORITY_DEFAULT, GLib.IO_IN | GLib.IO_HUP, receive)
GLib.timeout_add_seconds(1, poll_media)
loop.run()
