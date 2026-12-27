package dev.asl.ng

import android.content.Context
import android.util.Log
import dev.asl.ng.runtime.LinuxSpace
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.function.Consumer

/** The optional Ubuntu desktop package set selected by ASL2. */
internal object KdeInstallation {
    private const val PACKAGES = "asl-desktop-packages"
    private const val CACHE = "/var/cache/asl-desktop"
    private val desktop = listOf(
        "qt6-translations-l10n", "kf6-breeze-icon-theme",
        "plasma-desktop", "plasma-workspace", "kscreen", "systemsettings", "plasma-pa",
        "dolphin", "kio-extras", "konsole", "kate", "ark", "kde-spectacle",
        "xdg-desktop-portal", "xdg-desktop-portal-kde", "xdg-user-dirs", "qt6-wayland",
        "qtwayland5", "wireplumber", "gstreamer1.0-tools", "gstreamer1.0-plugins-good",
        "gstreamer1.0-plugins-bad", "kwin-style-aurorae",
        "pulseaudio-utils", "sound-theme-freedesktop", "dbus-daemon", "python3", "ibus",
    )
    private val bundled = linkedMapOf(
        "kwin" to listOf("kwin-common", "kwin-data", "kwin-wayland", "libkwin6"),
        "pipewire" to listOf("pipewire", "pipewire-pulse", "pipewire-bin", "libspa-0.2-modules",
            "libpipewire-0.3-modules", "libpipewire-0.3-0t64", "gstreamer1.0-pipewire"),
        "mesa" to listOf("mesa-libgallium", "libgbm1", "libgbm-dev", "libgl1-mesa-dri",
            "libegl-mesa0", "libglx-mesa0", "mesa-vulkan-drivers"),
    )

    @JvmStatic
    @Throws(IOException::class)
    fun ready(space: LinuxSpace) =
        space.guestPath("$CACHE/installed-v1").isFile && KdeDesktopActivity.missingPrograms(space).isEmpty()

    fun repairLanguage(context: Context, space: LinuxSpace, progress: Consumer<String>) {
        SpaceInitialization.apply(context, space, progress)
        UbuntuPackages.transact(context, space, progress) {
            refresh()
            progress.accept("正在恢复 KDE 中文翻译和图标")
            // On minimal images dpkg excluded translations, including those in
            // separate -data packages. Repair only missing catalog owners.
            val info = space.guestPath("/var/lib/dpkg/info")
            val installed = info.listFiles().orEmpty().mapNotNull { file ->
                val name = file.name.removeSuffix(".md5sums")
                if (!file.name.endsWith(".md5sums") ||
                    !name.matches(Regex("(plasma|libkf6|libplasma|kde|dolphin|kate|kscreen|kio|milou|konsole|ark|systemsettings|xdg-desktop-portal-kde|kirigami|polkit-kde|kwin|kcm|ksystem|kactivity|powerdevil|breeze|bluedevil|kinfocenter|libkscreen|kglobalaccel|kconfig|khotkeys|kdecoration)[a-z0-9+.-]*(?::arm64)?"))) return@mapNotNull null
                val missing = file.useLines { lines -> lines.any { row ->
                    val path = row.substringAfter("  ", "")
                    path.startsWith("usr/share/locale/zh_CN/LC_MESSAGES/") &&
                        (path.endsWith(".mo") || path.endsWith(".qm")) && !space.guestPath("/$path").isFile
                } }
                name.takeIf { missing }
            }
            install(listOf("kf6-breeze-icon-theme", "qt6-translations-l10n"))
            // Never replace pinned KWin binaries with the distro build.
            val pinned = bundled.values.flatten().toSet()
            val missing = installed.map { it.substringBefore(':') }.distinct()
            val staged = bundled.filterValues { packages -> packages.any { it in missing } }
                .flatMap { (group, expected) -> stage(context, space, group, expected) }
            try {
                val packages = missing.filterNot { it in pinned } +
                    staged.filter { it.substringAfterLast('/').substringBefore('_') in missing }
                if (packages.isNotEmpty()) install(listOf("--reinstall") + packages)
            } finally {
                staged.forEach { space.guestPath(it).delete() }
            }
            clean()
        }
    }

    @JvmStatic
    @Throws(IOException::class, InterruptedException::class)
    fun install(context: Context, space: LinuxSpace, progress: Consumer<String>) {
        SpaceInitialization.apply(context, space, progress)
        UbuntuPackages.transact(context, space, progress) {
            Files.createDirectories(space.guestPath(CACHE).toPath())
            initializeServiceAccounts()
            val staged = bundled.flatMap { (group, expected) -> stage(context, space, group, expected) }
            try {
                progress.accept("正在更新 Ubuntu ARM64 软件包索引")
                refresh()
                install(desktop + staged)
                run(listOf("/usr/bin/apt-mark", "hold") + bundled.values.flatten())
                val missing = KdeDesktopActivity.missingPrograms(space)
                if (missing.isNotEmpty()) throw IOException("缺少桌面组件 · ${missing.joinToString("、")}")
                Files.writeString(space.guestPath("$CACHE/installed-v1").toPath(), "ASL2 KDE Ubuntu 26.04\n")
                try { clean() }
                catch (error: IOException) { Log.w("ASLKdeInstall", "Could not clear desktop package cache", error) }
            } finally {
                staged.forEach { Files.deleteIfExists(space.guestPath(it).toPath()) }
            }
        }
    }

    private fun UbuntuPackages.initializeServiceAccounts() {
        run(listOf("/usr/bin/bash", "-c", """
            set -eu
            account() {
                /usr/sbin/groupadd --system --force "$1"
                if ! getent passwd "$1" >/dev/null; then
                    /usr/sbin/useradd --system --no-create-home --home-dir "$2" \
                        --gid "$1" --shell /usr/sbin/nologin --comment "$3" "$1"
                fi
            }
            account messagebus /nonexistent 'System Message Bus'
            account geoclue /var/lib/geoclue 'GeoClue service'
        """.trimIndent()))
    }

    private fun stage(context: Context, space: LinuxSpace, group: String, expected: List<String>): List<String> {
        val directory = "$PACKAGES/$group"
        val assets = context.assets.list(directory).orEmpty().filter { it.endsWith(".deb") }
        if (assets.map { it.substringBefore('_') }.sorted() != expected.sorted()) {
            throw IOException("桌面组件包不齐全 · $group")
        }
        return assets.map { asset ->
            val path = "$CACHE/$asset"
            context.assets.open("$directory/$asset").use { input ->
                Files.copy(input, space.guestPath(path).toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            path
        }
    }

}
