package dev.asl.ng.runtime;

/** 客体私有 D-Bus 会话。由调用方创建、导出并回收独占的 XDG_RUNTIME_DIR。 */
public final class GuestSessionBus {
    private GuestSessionBus() {}

    // 客体 UID 与内核看到的安卓 UID 不一致时，EXTERNAL 无法识别客体账号。
    // 仅更改会话副本中的认证和套接字目录。相对的 session.d 仍需指向上游目录。
    // 在客体 shell 内执行，避免由宿主直接解析托管 inode 或写入系统配置。
    public static final String WRITE_CONFIG = """
            sed -e 's|<auth>EXTERNAL</auth>|<auth>DBUS_COOKIE_SHA1</auth>|' \
            -e 's|<includedir>session.d</includedir>|<includedir>/usr/share/dbus-1/session.d</includedir>|' \
            -e "s|unix:tmpdir=/tmp|unix:tmpdir=$XDG_RUNTIME_DIR|" \
            /usr/share/dbus-1/session.conf > "$XDG_RUNTIME_DIR/dbus.conf"\
            """;
}
