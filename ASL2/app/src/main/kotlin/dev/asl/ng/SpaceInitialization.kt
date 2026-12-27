package dev.asl.ng

import android.content.Context
import dev.asl.ng.runtime.ComponentVersions
import dev.asl.ng.runtime.LinuxSpace
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.ZoneId
import java.util.function.Consumer

internal object SpaceInitialization {
    val driverPolicy = ComponentVersions.DriverPolicy.FOLLOW_BUNDLED

    private const val MARKER = "/var/lib/asl-space/baseline-v3"
    private val packages = listOf("locales", "language-pack-zh-hans", "fonts-wqy-zenhei", "fonts-dejavu-mono",
        "tzdata", "shared-mime-info")

    fun apply(context: Context, space: LinuxSpace, progress: Consumer<String>) {
        ComponentVersions.prepare(context, driverPolicy)
        UbuntuPackages.transact(context, space, progress) {
            val marker = space.guestPath(MARKER).toPath()
            run(listOf("/bin/sh", "-ec",
                "printf '%s\\n' 'path-include=/usr/share/locale/zh*/LC_MESSAGES/*.mo' 'path-include=/usr/share/locale/zh*/LC_MESSAGES/*.qm' > /etc/dpkg/dpkg.cfg.d/zz-asl-chinese"))
            if (Files.isRegularFile(marker)) return@transact
            progress.accept("正在准备中文语言包、字体和时区")
            if (!space.guestPath("/var/lib/asl-space/baseline-v1").isFile && !space.guestPath("/var/lib/asl-space/baseline-v2").isFile) {
                refresh()
                install(packages)
            }
            val shell = """
                set -eu
                locale_dir=/usr/lib/locale
                if [ ! -s "${'$'}locale_dir/zh_CN.utf8/LC_CTYPE" ]; then
                    pending=$(mktemp -d "${'$'}locale_dir/.asl-locale-XXXXXX")
                    trap 'rm -rf -- "${'$'}pending"' EXIT
                    chmod 0755 "${'$'}pending"
                    exec 9<"${'$'}pending"
                    mkdir "${'$'}pending/zh_CN.utf8"
                    /usr/bin/localedef -i zh_CN -f UTF-8 /proc/self/fd/9/zh_CN.utf8
                    if [ -d "${'$'}locale_dir/zh_CN.utf8" ]; then
                        rmdir "${'$'}locale_dir/zh_CN.utf8"
                    fi
                    mv -T "${'$'}pending/zh_CN.utf8" "${'$'}locale_dir/zh_CN.utf8"
                    rmdir "${'$'}pending"
                    trap - EXIT
                    exec 9<&-
                fi
                test "$(LC_ALL=zh_CN.UTF-8 /usr/bin/locale charmap)" = UTF-8
                if ! grep -Eq '^LANG=' /etc/default/locale 2>/dev/null ||
                    grep -qx 'LANG=C.UTF-8' /etc/default/locale; then
                    printf '%s\n' LANG=zh_CN.UTF-8 > /etc/default/locale
                fi
                zone="$1"
                if [ -f "/usr/share/zoneinfo/${'$'}zone" ] && ! grep -qvE '^(Etc/UTC|UTC)?${'$'}' /etc/timezone 2>/dev/null; then
                    printf '%s\n' "${'$'}zone" > /etc/timezone
                    ln -snf "/usr/share/zoneinfo/${'$'}zone" /etc/localtime
                fi
                # Older ASL installs inherited the Android process umask. Only
                # public package resource directories with that exact mode need repair.
                for tree in /etc/xdg /usr/share/dbus-1 /usr/share/desktop-directories \
                    /usr/share/glib-2.0 /usr/share/locale /usr/share/plasma /usr/share/kpackage \
                    /usr/share/kconf_update /usr/share/icons /usr/share/mime /usr/share/fonts \
                    /usr/lib/locale /usr/lib/aarch64-linux-gnu/qt6/qml /usr/lib/python3.*; do
                    if [ -d "${'$'}tree" ]; then
                        find "${'$'}tree" -type d -uid 0 -perm 0700 -exec chmod 0755 {} +
                    fi
                done
                (cd /usr/share && /usr/bin/update-mime-database mime)
            """.trimIndent()
            run(listOf("/usr/bin/bash", "-c", shell, "asl-initialize", ZoneId.systemDefault().id))
            space.seedMimeCache()
            Files.createDirectories(marker.parent)
            val pending = Files.createTempFile(marker.parent, ".baseline-", ".tmp")
            try {
                Files.writeString(pending, "ubuntu-26.04 baseline 2\n")
                Files.move(pending, marker, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(pending)
            }
        }
    }
}
