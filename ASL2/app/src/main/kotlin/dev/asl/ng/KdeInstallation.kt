package dev.asl.ng

import android.content.Context
import android.util.Log
import dev.asl.ng.runtime.GuestPackages
import dev.asl.ng.runtime.LinuxSpace
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.function.Consumer

/** ASL2 选装的 Plasma 6 桌面。桌面包与更新渠道由各发行版分别管理。 */
internal object KdeInstallation {
    fun supports(distribution: String) = distribution == "ubuntu" || distribution == "debian" || distribution == "fedora"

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

    // 使用两个发行版的基础桌面包，不拉取面向整机的登录管理器、引导器和服务组。
    // 即使禁用了推荐依赖，也要带上输出配置脚本、中文字体、音量和文件管理功能。
    private val plasma = listOf(
        "plasma-desktop", "plasma-workspace", "plasma-integration", "kscreen", "plasma-pa",
        "dolphin", "kio-extras", "konsole", "kate", "ark", "xdg-desktop-portal",
        "xdg-desktop-portal-kde", "xdg-user-dirs", "ibus", "pulseaudio-utils", "sound-theme-freedesktop",
    )
    private val debian = plasma + listOf(
        "kwin-wayland", "systemsettings", "libkf6config-bin", "qt6-wayland", "qtwayland5",
        "kf6-breeze-icon-theme", "kde-style-breeze", "qt6-translations-l10n", "kde-spectacle",
        "fonts-wqy-microhei", "fonts-dejavu-mono", "xwayland", "xauth", "x11-xserver-utils",
        "libgl1-mesa-dri", "libegl-mesa0", "libglx-mesa0",
    ) + CameraPackages.apt
    // Fedora 43 的 kwin_wayland 和 startplasma-wayland 已并回主包。
    // 向 DNF 请求可执行文件时由当前仓库选择提供者，不复用 Debian 的拆包名。
    private val fedora = plasma + listOf(
        "kwin", "plasma-systemsettings", "kf6-kconfig", "qt6-qtwayland", "plasma-breeze",
        "breeze-icon-theme", "qt6-qttranslations", "spectacle", "google-noto-sans-cjk-vf-fonts",
        "xorg-x11-server-Xwayland", "/usr/bin/xauth", "/usr/bin/iceauth", "mesa-dri-drivers",
        "mesa-libEGL",
    ) + CameraPackages.fedora

    @JvmStatic
    @Throws(IOException::class)
    fun ready(space: LinuxSpace) =
        // 用户在终端手动安装、清空缓存或从备份恢复后，仍以客体实际可执行文件为准。
        supports(space.id().distribution()) && KdeDesktopActivity.missingPrograms(space).isEmpty()

    fun repairLanguage(context: Context, space: LinuxSpace, progress: Consumer<String>) {
        // 可从本机仓库安装 Plasma 不等于可以使用 Ubuntu 的目录修复、语言包和重装包。
        // 在准备共享组件或调用 Ubuntu 初始化之前核对，避免误改其他发行版。
        require(space.id().distribution() == "ubuntu") { "该中文组件修复仅适用于 Ubuntu 26.04" }
        SpaceInitialization.apply(context, space, progress)
        UbuntuPackages.transact(context, space, progress) {
            refresh()
            progress.accept("正在恢复 KDE 中文翻译和图标")
            // On minimal images dpkg excluded translations, including those in
            // separate -data packages. Repair only missing catalog owners.
            val installed = missingChineseCatalogs(
                Regex("(plasma|libkf6|libplasma|kde|dolphin|kate|kscreen|kio|milou|konsole|ark|systemsettings|xdg-desktop-portal-kde|kirigami|polkit-kde|kwin|kcm|ksystem|kactivity|powerdevil|breeze|bluedevil|kinfocenter|libkscreen|kglobalaccel|kconfig|khotkeys|kdecoration)[a-z0-9+.-]*(?::arm64)?")
            )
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
        val distro = space.id().distribution()
        require(supports(distro)) { "此发行版尚未提供 KDE 桌面安装" }
        // Ubuntu 的初始化包含定制软件源及二进制组件。Debian 和 Fedora 在这里
        // 完成整个事务并返回，不能混用 Ubuntu 的 KWin、Mesa 或 PipeWire。
        if (distro != "ubuntu") {
            PackageTransaction.transact(context, space, progress) {
                when (distro) {
                    "debian" -> installDebian(progress)
                    "fedora" -> {
                        progress.accept("正在从 Fedora 软件源安装 KDE 桌面组件")
                        run(fedoraDesktopCommand("install", fedora))
                    }
                }
                // 旧空间和手工导入的极简镜像可能还没有 zh_CN。Plasma / Qt 读取
                // locale 时要用本机 glibc 生成的数据，不能只向会话传 LANG。
                run(listOf("/usr/bin/bash", "-ec", ChineseLocale.packages))
                run(listOf("/usr/bin/bash", "-ec", ChineseLocale.configure))
                space.setFallbackLocale(ChineseLocale.DEFAULT)
                verify(space)
            }
            return
        }
        SpaceInitialization.apply(context, space, progress)
        UbuntuPackages.transact(context, space, progress) {
            Files.createDirectories(space.guestPath(CACHE).toPath())
            // 公共软件包事务已负责 messagebus，此处只声明桌面额外的账号。
            ensureServiceAccount("geoclue", "/var/lib/geoclue", "GeoClue service")
            val staged = bundled.flatMap { (group, expected) -> stage(context, space, group, expected) }
            try {
                progress.accept("正在更新 Ubuntu ARM64 软件包索引")
                refresh()
                install(desktop + staged)
                run(listOf("/usr/bin/apt-mark", "hold") + bundled.values.flatten())
                verify(space)
                Files.writeString(space.guestPath("$CACHE/installed-v1").toPath(), "ASL2 KDE Ubuntu 26.04\n")
                try { clean() }
                catch (error: IOException) { Log.w("ASLKdeInstall", "Could not clear desktop package cache", error) }
            } finally {
                staged.forEach { Files.deleteIfExists(space.guestPath(it).toPath()) }
            }
        }
    }

    // Fedora 精简镜像的 /etc/rpm/macros.image-language-conf 限制为 en_US。
    // 即使已生成中文 locale，RPM 仍会丢弃桌面翻译。只为本次 DNF 子进程扩展
    // 语言集合，不修改系统宏，也不更改终端里随后执行的 dnf。
    internal fun fedoraDesktopCommand(operation: String, packages: List<String>): List<String> {
        require(operation == "install" || operation == "reinstall")
        val script = """
            set -eu
            langs=${'$'}(/usr/bin/rpm --eval '%{_install_langs}')
            case ":${'$'}langs:" in
                *:all:*|*:zh_CN:*|*:zh:*) ;;
                *)
                    cfg=${'$'}(mktemp -d /tmp/asl-rpm.XXXXXXXX)
                    trap 'rm -rf -- "${'$'}cfg"' EXIT
                    mkdir -m 700 "${'$'}cfg/rpm"
                    printf '%%_install_langs %s:zh_CN:zh\n' "${'$'}langs" > "${'$'}cfg/rpm/macros"
                    export XDG_CONFIG_HOME="${'$'}cfg"
                    ;;
            esac
            /usr/bin/dnf -y --setopt=install_weak_deps=False "${'$'}@"
        """.trimIndent()
        return listOf("/usr/bin/bash", "-ec", script, "asl-plasma", operation) + packages
    }

    private fun PackageTransaction.installDebian(progress: Consumer<String>) {
        val apt = listOf("/usr/bin/apt-get", "-o", "DPkg::Lock::Timeout=120", "-o", "Acquire::Retries=2")
        progress.accept("正在更新 Debian 软件包索引")
        run(apt + listOf("update", "-o", "APT::Update::Error-Mode=any"))
        // 没有引导系统服务的极简镜像可能尚未建立维护脚本需要的系统账户。
        run(GuestPackages.serviceAccount("messagebus", "/nonexistent", "System Message Bus"))
        run(GuestPackages.serviceAccount("geoclue", "/var/lib/geoclue", "GeoClue service"))
        // Debian 13 极简空间中 systemd-sysusers 返回成功却未落地 polkit.conf 的用户组，
        // postinst 随后 chown root:polkitd 失败。只补缺失的系统账户，保留现有 UID/GID。
        run(GuestPackages.serviceAccount("polkitd", "/nonexistent", "User for polkitd"))
        progress.accept("正在从 Debian 软件源安装 KDE 桌面组件")
        // 仅在这次安装恢复精简镜像默认跳过的中文翻译，保留用户的 dpkg 配置。
        run(apt + listOf("install", "-y", "--no-install-recommends", "--no-remove",
            "-o", "DPkg::Options::=--force-confold",
            "-o", "DPkg::Options::=--path-include=/usr/share/locale/zh*/LC_MESSAGES/*.mo",
            "-o", "DPkg::Options::=--path-include=/usr/share/locale/zh*/LC_MESSAGES/*.qm",
        ) + debian)
    }

    private fun verify(space: LinuxSpace) {
        val missing = KdeDesktopActivity.missingPrograms(space)
        if (missing.isNotEmpty()) throw IOException("缺少桌面组件 · ${missing.joinToString("、")}")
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
