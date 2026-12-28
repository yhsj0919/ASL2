package dev.asl.ng

import android.content.Context
import dev.asl.ng.runtime.ComponentVersions
import dev.asl.ng.runtime.LinuxSpace
import java.nio.file.Files
import java.nio.file.LinkOption
import java.time.ZoneId
import java.util.function.Consumer

internal object SpaceInitialization {
    val driverPolicy = ComponentVersions.DriverPolicy.FOLLOW_BUNDLED

    private const val STATE = "/var/lib/asl-space"
    private const val MARKER = "baseline-v7"

    fun needsMimeUpgrade(space: LinuxSpace) =
        !Files.isRegularFile(space.guestPath("$STATE/$MARKER").toPath(), LinkOption.NOFOLLOW_LINKS) &&
            !space.guestPath("/usr/share/mime/globs2").isFile
    private val fonts = listOf("fontconfig", "fonts-wqy-microhei", "fonts-dejavu-mono")
    private val gtkLanguage = "language-pack-gnome-zh-hans"
    private val gtkCatalogs = Regex("(mousepad|libgtksourceview-[0-9.]+-common|libxfce4(ui|util)-common)(?::arm64)?")
    private val packages = fonts + listOf("locales", "language-pack-zh-hans", gtkLanguage,
        "tzdata", "shared-mime-info", "python3-gi", "gir1.2-glib-2.0", "dbus-daemon", "libnotify-bin")

    fun apply(context: Context, space: LinuxSpace, progress: Consumer<String>) {
        ComponentVersions.prepare(context, driverPolicy)
        UbuntuPackages.transact(context, space, progress) {
            val state = space.guestPath(STATE).toPath()
            val marker = state.resolve(MARKER)
            repairDconfPaths()
            run(listOf("/bin/sh", "-ec", """
                # Earlier input bundles included the ibus package hook without
                # its package registration. Preserve local edits and dpkg files.
                hook=/usr/share/python3/runtime.d/ibus.rtupdate
                if [ -f /.ng-x11-input-v2 ] && [ -f "${'$'}hook" ] && [ ! -L "${'$'}hook" ] &&
                   [ ! -e /var/lib/dpkg/info/ibus.list ] &&
                   [ "$(sha256sum < "${'$'}hook")" = '093bc665ccfb165b56f08ec57483f34b1865f5314350d950978f17417ec054e3  -' ]; then
                    if dpkg-query -S "${'$'}hook" >/dev/null 2>&1; then :
                    elif [ "$?" -eq 1 ]; then
                        mv -T -- "${'$'}hook" "$(mktemp -d /var/lib/.asl-input-XXXXXX)/ibus.rtupdate"
                    fi
                fi
                tmp=$(mktemp /etc/dpkg/dpkg.cfg.d/.asl-XXXXXX)
                trap 'rm -f -- "${'$'}tmp"' EXIT
                printf '%s\n' 'path-include=/usr/share/locale/zh*/LC_MESSAGES/*.mo' 'path-include=/usr/share/locale/zh*/LC_MESSAGES/*.qm' > "${'$'}tmp"
                chmod 0644 "${'$'}tmp"
                mv -fT -- "${'$'}tmp" /etc/dpkg/dpkg.cfg.d/zz-asl-chinese
            """.trimIndent()))
            val fontRules = listOf("66-asl-zh-sans.conf", "60-asl-monospace.conf")
            if (Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) &&
                fontRules.all { space.guestPath("/etc/fonts/conf.d/$it").isFile })
                return@transact
            progress.accept("正在准备中文语言包、字体和时区")
            val missing = missingChineseCatalogs(gtkCatalogs)
            val firstInstall = (1..6).none { Files.isRegularFile(state.resolve("baseline-v$it"), LinkOption.NOFOLLOW_LINKS) }
            val required = if (firstInstall) packages else buildList {
                if (!space.guestPath("/var/lib/dpkg/info/language-pack-gnome-zh-hans-base.list").isFile) add(gtkLanguage)
                if (!space.guestPath("/usr/share/fonts/truetype/wqy/wqy-microhei.ttc").isFile ||
                    !space.guestPath("/usr/bin/fc-cache").isFile ||
                    !space.guestPath("/usr/share/fonts/truetype/dejavu/DejaVuSansMono.ttf").isFile) addAll(fonts)
            }
            if (required.isNotEmpty() || missing.isNotEmpty()) {
                refresh()
                if (required.isNotEmpty()) install(required)
                if (missing.isNotEmpty()) {
                    progress.accept("正在恢复 GTK 应用中文翻译")
                    install(listOf("--reinstall") + missing)
                    check(missingChineseCatalogs(gtkCatalogs).isEmpty()) { "中文翻译文件不完整，请检查软件源后重试" }
                }
            }
            for (name in fontRules) {
                val config = context.assets.open(name).bufferedReader().use { it.readText() }
                run(listOf("/bin/sh", "-ec", """
                    tmp=$(mktemp /etc/fonts/conf.d/.asl-XXXXXX)
                    trap 'rm -f -- "${'$'}tmp"' EXIT
                    printf '%s' "$2" > "${'$'}tmp"
                    chmod 0644 "${'$'}tmp"
                    mv -fT -- "${'$'}tmp" "/etc/fonts/conf.d/$1"
                """.trimIndent(), "asl-fontconfig", name, config))
            }
            repairPythonResources()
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
                for tree in /usr/share/locale-langpack /etc/xdg /etc/fonts /usr/share/fontconfig /var/cache/fontconfig \
                    /usr/share/dbus-1 /usr/share/desktop-directories \
                    /usr/share/glib-2.0 /usr/share/locale /usr/share/plasma /usr/share/kpackage \
                    /usr/share/kconf_update /usr/share/icons /usr/share/mime /usr/share/fonts \
                    /usr/lib/locale /usr/lib/aarch64-linux-gnu/qt6/qml /usr/lib/python3.*; do
                    if [ -d "${'$'}tree" ]; then
                        find "${'$'}tree" -type d -uid 0 -perm 0700 -exec chmod 0755 {} +
                    fi
                done
                /usr/bin/fc-cache -f
                /usr/bin/fc-list :lang=zh-cn | grep -q .
                (cd /usr/share && /usr/bin/update-mime-database mime)
                test -s /usr/share/mime/mime.cache
                grep -Fq 'application/x-compressed-tar:*.tar.gz' /usr/share/mime/globs2
            """.trimIndent()
            run(listOf("/usr/bin/bash", "-c", shell, "asl-initialize", ZoneId.systemDefault().id))
            space.seedMimeCache()
            space.publishSpaceFile("$STATE/$MARKER") { it.write("ubuntu-26.04 baseline 7\n".toByteArray()) }
        }
    }
}
