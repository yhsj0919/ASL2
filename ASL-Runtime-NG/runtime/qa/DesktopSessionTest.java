package dev.asl.ng.runtime;

public final class DesktopSessionTest {
    public static void main(String[] args) {
        String dir = "/tmp/asl-kde.Abcdef12/";
        String display = dir + "wayland-0";
        String data = DesktopSession.dataDirs(display, "/opt/icons:/usr/share");
        if (!data.equals(dir + "kde-data:/opt/icons:/usr/share") ||
                !data.equals(DesktopSession.dataDirs(display, data)) ||
                DesktopSession.dataDirs("../wayland-0", null) != null) throw new AssertionError();
        String bus = "unix:path=" + dir + "dbus-a123";
        String auth = dir + "xauth_a";
        var env = DesktopSession.environment(display, bus, ":0", auth);
        if (!bus.equals(env.get("DBUS_SESSION_BUS_ADDRESS")) ||
                !auth.equals(env.get("XAUTHORITY")) || env.size() != 4) throw new AssertionError();
        for (String invalid : new String[]{"", bus + ";tcp:host=localhost", bus.replace("12/", "13/")})
            if (DesktopSession.environment(display, invalid, ":0", dir + "../xauth_a").size() != 1)
                throw new AssertionError();
        if (DesktopSession.environment(display, bus, "remote:1", auth).size() != 2 ||
                !DesktopSession.environment("../wayland-0", bus, ":0", auth).isEmpty())
            throw new AssertionError();
    }
}
