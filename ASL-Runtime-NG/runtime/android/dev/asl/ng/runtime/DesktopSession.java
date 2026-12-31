package dev.asl.ng.runtime;

import java.util.HashMap;
import java.util.Map;

/** 由宿主重新启动受监督进程时，重建同一嵌套桌面的本地会话。 */
public final class DesktopSession {
    private DesktopSession() {}

    // 受监督进程内启动 kde-open 会让独立 GUI 助手阻塞。只交给同会话的
    // OpenURI 门户处理网页，每次由桌面解析默认应用。文件、自定义协议和
    // 无门户环境仍走原工具。超时后不能再次分发可能已经送达的请求。
    public static final String OPEN_URI = """
        #!/bin/sh
        if [ "$#" = 1 ] && [ -n "${DBUS_SESSION_BUS_ADDRESS:-}" ] && [ -x /usr/bin/gdbus ]; then
            case "$1" in
                https://*|http://*)
                    options='{}'
                    case "${XDG_ACTIVATION_TOKEN:-}" in
                        ''|*[!a-zA-Z0-9._-]*) ;;
                        *) options="{'activation_token': <'$XDG_ACTIVATION_TOKEN'>}" ;;
                    esac
                    error=$(/usr/bin/gdbus call --session --timeout 5 --dest org.freedesktop.portal.Desktop \\
                        --object-path /org/freedesktop/portal/desktop --method org.freedesktop.portal.OpenURI.OpenURI \\
                        "" "$1" "$options" 2>&1 >/dev/null) && exit 0
                    case "$error" in
                        *ServiceUnknown*|*UnknownMethod*|*UnknownInterface*|*NameHasNoOwner*) ;;
                        *) exit 1 ;;
                    esac
                    ;;
            esac
        fi
        exec /usr/bin/xdg-open "$@"
        """;

    // 受监督客户端用绝对 Wayland 路径。保留原搜索路径，补回桌面会话的
    // .desktop 和 GSettings 默认值，否则外部链接与菜单会选到不同启动入口。
    static String dataDirs(String display, String inherited) {
        if (!display.matches("/tmp/asl-kde\\.[a-zA-Z0-9]{8}/wayland-[0-9]+")) return inherited;
        String data = display.substring(0, display.lastIndexOf('/') + 1) + "kde-data";
        String base = inherited == null || inherited.isEmpty() ? "/usr/local/share:/usr/share" : inherited;
        return (":" + base + ":").contains(":" + data + ":") ? base : data + ":" + base;
    }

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
