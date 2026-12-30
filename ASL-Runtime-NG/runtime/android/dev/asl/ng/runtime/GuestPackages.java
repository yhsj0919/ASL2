package dev.asl.ng.runtime;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 客体包事务的文件和进程兼容。包名、软件源、语言与安装顺序由调用方决定。 */
public final class GuestPackages {
    private GuestPackages() {}

    // 系统包不能继承 Android 的 0077。只在安装子进程内设置，不修改普通终端。
    // 包内多份资源可能共享同一 inode，glibc 内部读取 LC_* 不会走符号拦截。
    // 与普通包事务一致，优先保留内核硬链接，已托管文件仍由 NG 维护。
    static GuestExecution.Command startScript(LinuxSpace space, String script) throws IOException {
        return startShell(space, script, List.of(), Map.of());
    }

    // 精简镜像安装前可能只有 NG 引导 shell，不能在其内部再次 exec /usr/bin/bash。
    public static GuestExecution.Command startScript(LinuxSpace space, String script,
                                                     Map<String, String> environment) throws IOException {
        return startShell(space, script, List.of(), environment);
    }

    public static GuestExecution.Command start(LinuxSpace space, List<String> command,
                                                Map<String, String> environment) throws IOException {
        if (command.isEmpty()) throw new IllegalArgumentException("需要软件包命令");
        // 软件名、路径和参数分开传入，不能把本地包文件名拼到脚本中。
        return startShell(space, "exec \"$@\"", command, environment);
    }

    private static GuestExecution.Command startShell(LinuxSpace space, String script, List<String> args,
                                                      Map<String, String> environment) throws IOException {
        var setup = new ArrayList<>(List.of("/usr/bin/bash", "-ec", "umask 022\n" + script, "ng-packages"));
        setup.addAll(args);
        var env = new HashMap<>(environment);
        env.put("NG_NATIVE_PACKAGE_LINKS", "1");
        return space.startCommand(setup, env);
    }

    @FunctionalInterface
    public interface Writer {
        void write(OutputStream output) throws IOException;
    }

    // 只供安装器自己的缓存与标记文件使用。末级符号链接可能是 NG 托管 inode，
    // 绝不能解析后直接写入其目标。客体系统文件仍需通过客体命令按权限更新。
    public static void publish(LinuxSpace space, String path, Writer write) throws IOException {
        int split = path.lastIndexOf('/');
        String name = path.substring(split + 1);
        if (split <= 0 || name.isEmpty() || name.equals(".") || name.equals(".."))
            throw new IOException("无效的软件包缓存路径");
        var parent = space.guestPath(path.substring(0, split)).toPath();
        Files.createDirectories(parent);
        var target = parent.resolve(name);
        if (Files.isSymbolicLink(target)) throw new IOException("拒绝写入符号链接：" + name);
        var pending = Files.createTempFile(parent, ".ng-package-", ".tmp");
        try {
            try (var out = Files.newOutputStream(pending, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                write.write(out);
            }
            Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    // Android 的私有目录默认 0700，降权后的包管理器需要穿过安装器的
    // 缓存目录读取公开 CA。只开放遍历权限，索引、软件源和标记仍保持私有。
    // 不改变系统 /var/cache、下载器自己管理的 partial 或管理员的软链接。
    public static List<String> downloaderAccess(String cache) {
        if (!cache.matches("/var/cache/[a-zA-Z0-9_-]+")) throw new IllegalArgumentException("软件包缓存目录无效");
        return List.of("/usr/bin/bash", "-ec", """
                test ! -L "$1" && test ! -L "$1/archives" && test ! -L "$1/android-system-ca.pem" || exit 1
                chmod a+x "$1" "$1/archives"
                chmod 0644 "$1/android-system-ca.pem"
                """, "ng-downloader-access", cache);
    }

    // 极简镜像第一次联网时可能还没有 ca-certificates。只导出 Android 系统 CA
    // 给单次事务使用，不读用户证书，不替换客体证书库，不关闭 TLS 校验。
    public static void writeSystemCa(OutputStream output) throws IOException {
        final String end = "-----END CERTIFICATE-----";
        for (String path : List.of("/apex/com.android.conscrypt/cacerts", "/system/etc/security/cacerts")) {
            File[] files = new File(path).listFiles(File::isFile);
            if (files == null || files.length == 0) continue;
            Arrays.sort(files);
            boolean written = false;
            for (File file : files) {
                String pem = new String(Files.readAllBytes(file.toPath()), StandardCharsets.US_ASCII);
                int i = pem.indexOf(end);
                if (i < 0 || !pem.startsWith("-----BEGIN CERTIFICATE-----")) continue;
                output.write((pem.substring(0, i + end.length()) + "\n").getBytes(StandardCharsets.US_ASCII));
                written = true;
            }
            if (written) return;
        }
        throw new IOException("无法读取 Android 系统 CA");
    }

    /**
     * 没有运行系统启动服务的镜像可能还未建立维护脚本依赖的系统账号。
     * 仅补缺失的组或账号，由客体工具分配 ID，保留已有用户的属性与权限。
     */
    public static List<String> serviceAccount(String name, String home, String description) {
        if (!name.matches("[a-z_][a-z0-9_-]*") || !home.startsWith("/"))
            throw new IllegalArgumentException("服务账号或家目录无效");
        return List.of("/usr/bin/bash", "-euc", """
                if getent group "$1" >/dev/null; then :
                else
                    status=$?
                    [ "$status" -eq 2 ] || exit "$status"
                    /usr/sbin/groupadd --system --force "$1"
                fi
                if getent passwd "$1" >/dev/null; then exit 0; else
                    status=$?
                    [ "$status" -eq 2 ] || exit "$status"
                fi
                exec /usr/sbin/useradd --system --no-create-home --home-dir "$2" \
                    --gid "$1" --shell /usr/sbin/nologin --comment "$3" "$1"
                """, "ng-service-account", name, home, description);
    }

    /** 只在使用过旧版离线输入包的空间检查。保留发行版安装的钩子和本地修改。 */
    public static List<String> legacyInputHook() {
        return List.of("/bin/sh", "-ec", """
                hook=/usr/share/python3/runtime.d/ibus.rtupdate
                if [ -f /.ng-x11-input-v2 ] && [ -f "$hook" ] && [ ! -L "$hook" ] &&
                   [ ! -e /var/lib/dpkg/info/ibus.list ] &&
                   [ "$(sha256sum < "$hook")" = '093bc665ccfb165b56f08ec57483f34b1865f5314350d950978f17417ec054e3  -' ]; then
                    if dpkg-query -S "$hook" >/dev/null 2>&1; then :
                    elif [ "$?" -eq 1 ]; then
                        mv -T -- "$hook" "$(mktemp -d /var/lib/.asl-input-XXXXXX)/ibus.rtupdate"
                    fi
                fi
                """);
    }

    public enum Resources { DCONF, PYTHON, SHARED }

    /**
     * 旧空间曾把系统目录按应用私有权限创建，普通用户无法读语言包或导入 Python。
     * 只修复 dpkg 登记、root 所有、权限恰为 0700 且没有管理员覆盖规则的公共目录。
     * 不跟随符号链接，不递归处理 dconf 个人配置，不修改包内文件。
     */
    public static List<String> legacyDirectories(Resources resources) {
        return List.of("/usr/bin/bash", "-ec", """
                set -o pipefail
                command -v dpkg-query >/dev/null && command -v dpkg-statoverride >/dev/null || exit 0
                case "$1" in
                    DCONF)
                        [ ! -L /etc/dconf ] || exit 0
                        set -- /etc/dconf /etc/dconf/profile ;;
                    PYTHON)
                        set -- /usr/lib/python3 /usr/lib/aarch64-linux-gnu/girepository-1.0 ;;
                    SHARED)
                        set -- /usr/share/locale-langpack /etc/xdg /etc/fonts /usr/share/fontconfig /var/cache/fontconfig \
                            /usr/share/dbus-1 /usr/share/desktop-directories /usr/share/glib-2.0 /usr/share/locale \
                            /usr/share/plasma /usr/share/kpackage /usr/share/kconf_update /usr/share/icons /usr/share/mime \
                            /usr/share/fonts /usr/lib/locale /usr/lib/aarch64-linux-gnu/qt6/qml /usr/lib/python3.* ;;
                    *) exit 1 ;;
                esac
                for tree do
                    [ -d "$tree" ] && [ ! -L "$tree" ] || continue
                    case "$tree" in
                        /etc/dconf*) find "$tree" -maxdepth 0 -type d -uid 0 -perm 0700 -print0 ;;
                        *) find "$tree" -type d -uid 0 -perm 0700 -print0 ;;
                    esac
                done | while IFS= read -r -d '' dir; do
                    owners=$(dpkg-query -S "$dir" 2>/dev/null) || continue
                    case "$owners" in *": $dir") ;; *) continue ;; esac
                    if dpkg-statoverride --list "$dir" >/dev/null; then continue; else
                        [ "$?" -eq 1 ] || continue
                    fi
                    [ "$(stat -c '%u:%a' "$dir")" = 0:700 ] || continue
                    chmod 0755 "$dir"
                done
                """, "ng-package-permissions", resources.name());
    }
}
