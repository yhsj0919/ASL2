package dev.asl.ng

import android.content.Context
import dev.asl.ng.runtime.ComponentVersions
import dev.asl.ng.runtime.GuestPackages
import dev.asl.ng.runtime.LinuxSpace
import java.nio.file.Files
import java.nio.file.LinkOption
import java.time.ZoneId
import java.util.function.Consumer

internal object SpaceInitialization {
    val driverPolicy = ComponentVersions.DriverPolicy.FOLLOW_BUNDLED

    private const val STATE = "/var/lib/asl-space"
    private const val MARKER = "baseline-v9"

    fun needsMimeUpgrade(space: LinuxSpace) =
        !Files.isRegularFile(space.guestPath("$STATE/$MARKER").toPath(), LinkOption.NOFOLLOW_LINKS) &&
            !space.guestPath("/usr/share/mime/globs2").isFile
    private val fonts = listOf("fontconfig", "fonts-wqy-microhei", "fonts-dejavu-mono")
    private val gtkLanguage = "language-pack-gnome-zh-hans"
    private val gtkCatalogs = Regex("(mousepad|libgtksourceview-[0-9.]+-common|libxfce4(ui|util)-common)(?::arm64)?")
    private val tools = listOf("sudo", "net-tools", "iproute2", "iputils-ping", "dnsutils",
        "curl", "wget", "ca-certificates", "tar", "gzip", "xz-utils", "unzip", "nano", "less", "procps") +
        UbuntuPackages.maintainerTools.values
    private val packages = fonts + tools + listOf("locales", "language-pack-zh-hans", gtkLanguage,
        "tzdata", "shared-mime-info", "python3-gi", "gir1.2-glib-2.0", "dbus-daemon", "libnotify-bin")

    fun apply(context: Context, space: LinuxSpace, progress: Consumer<String>) =
        apply(context, space, progress) {}

    fun apply(context: Context, space: LinuxSpace, progress: Consumer<String>, stage: (String) -> Unit) {
        ComponentVersions.prepare(context, driverPolicy)
        UbuntuPackages.transact(context, space, progress) {
            val state = space.guestPath(STATE).toPath()
            val marker = state.resolve(MARKER)
            repairDconfPaths()
            run(GuestPackages.legacyInputHook())
            run(listOf("/bin/sh", "-ec", """
                # 仅精简镜像明确排除翻译时追加配置，已有文件和管理员的链接保持原样。
                rule=/etc/dpkg/dpkg.cfg.d/zz-asl-chinese
                [ ! -e "${'$'}rule" ] && [ ! -L "${'$'}rule" ] || exit 0
                grep -Eq '^[[:space:]]*path-exclude[=[:space:]]+/usr/share/locale' /etc/dpkg/dpkg.cfg /etc/dpkg/dpkg.cfg.d/* 2>/dev/null || exit 0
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
            val firstInstall = (1..8).none { Files.isRegularFile(state.resolve("baseline-v$it"), LinkOption.NOFOLLOW_LINKS) }
            val required = if (firstInstall) packages else buildList {
                addAll(tools)
                if (!space.guestPath("/var/lib/dpkg/info/language-pack-gnome-zh-hans-base.list").isFile) add(gtkLanguage)
                if (!space.guestPath("/usr/share/fonts/truetype/wqy/wqy-microhei.ttc").isFile ||
                    !space.guestPath("/usr/bin/fc-cache").isFile ||
                    !space.guestPath("/usr/share/fonts/truetype/dejavu/DejaVuSansMono.ttf").isFile) addAll(fonts)
            }
            if (required.isNotEmpty() || missing.isNotEmpty()) {
                stage("更新软件源")
                refresh()
                stage("安装基础软件包")
                // 旧空间只安装缺失的基础包，不顺带更新用户已有的工具。
                if (required.isNotEmpty()) install(if (firstInstall) required else listOf("--no-upgrade") + required)
                if (missing.isNotEmpty()) {
                    progress.accept("正在恢复 GTK 应用中文翻译")
                    install(listOf("--reinstall") + missing)
                    check(missingChineseCatalogs(gtkCatalogs).isEmpty()) { "中文翻译文件不完整，请检查软件源后重试" }
                }
            }
            verifyTools()
            stage("配置中文、字体和时区")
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
            // Ubuntu 已经在同一包事务里安装 locales，复用通用探测和生成流程。
            run(listOf("/usr/bin/bash", "-ec", ChineseLocale.configure))
            space.setFallbackLocale(ChineseLocale.DEFAULT)
            run(GuestPackages.legacyDirectories(GuestPackages.Resources.SHARED))
            val shell = """
                set -eu
                zone="$1"
                if [ -f "/usr/share/zoneinfo/${'$'}zone" ] && ! grep -qvE '^(Etc/UTC|UTC)?${'$'}' /etc/timezone 2>/dev/null; then
                    printf '%s\n' "${'$'}zone" > /etc/timezone
                    ln -snf "/usr/share/zoneinfo/${'$'}zone" /etc/localtime
                fi
                /usr/bin/fc-cache -f
                /usr/bin/fc-list :lang=zh-cn | grep -q .
                (cd /usr/share && /usr/bin/update-mime-database mime)
                test -s /usr/share/mime/mime.cache
                grep -Fq 'application/x-compressed-tar:*.tar.gz' /usr/share/mime/globs2
            """.trimIndent()
            run(listOf("/usr/bin/bash", "-c", shell, "asl-initialize", ZoneId.systemDefault().id))
            space.seedMimeCache()
            GuestPackages.publish(space, "$STATE/$MARKER") { it.write("ubuntu-26.04 baseline 9\n".toByteArray()) }
        }
    }
}
