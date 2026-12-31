package dev.asl.ng.runtime;

import java.util.HashMap;
import java.util.Map;

/** 由宿主重新启动受监督进程时，重建同一嵌套桌面的本地会话。 */
public final class DesktopSession {
    private DesktopSession() {}

    public static Map<String,String> environment(String display, String bus, String x, String auth) {
        Map<String,String> env = new HashMap<>();
        if (!display.matches("/tmp/asl-kde\\.[a-zA-Z0-9]{8}/wayland-[0-9]+")) return env;
        env.put("WAYLAND_DISPLAY", display);
        String dir = display.substring(0, display.lastIndexOf('/') + 1);
        // 仅 Wayland 连接不足以注册 StatusNotifierItem。禁止多地址和跨目录总线。
        String prefix = "unix:path=" + dir;
        if (bus.startsWith(prefix) &&
                bus.substring(prefix.length()).matches("dbus-[A-Za-z0-9]+(,guid=[0-9a-f]{32})?"))
            env.put("DBUS_SESSION_BUS_ADDRESS", bus);
        // 部分客户端仍通过 XEmbed 发布托盘。只成对传递本地显示号和授权路径。
        if (x.matches(":[0-9]{1,5}(\\.0)?") && auth.startsWith(dir) &&
                auth.substring(dir.length()).matches("xauth_[a-zA-Z0-9]+")) {
            env.put("DISPLAY", x);
            env.put("XAUTHORITY", auth);
        }
        return env;
    }
}
