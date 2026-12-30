package dev.asl.ng

import dev.asl.ng.runtime.LinuxSpace
import java.io.IOException

/** 只枚举客体已安装的会话。解析时不执行 TryExec 或 Exec，也不启动 shell。 */
internal object DesktopSessions {
    data class Session(val id: String, val title: String, val argv: List<String>,
                       val desktop: String, val x11: Boolean, val plasma: Boolean) {
        // DesktopNames=KDE 也可能是用户自定义会话，不能拿固定命令覆盖它的 Exec。
        // 只有发行版标准 Wayland 启动器才套用 Plasma 的输出与输入配置。
        val standardPlasma get() = plasma && !x11 && argv.any { it.substringAfterLast('/') == "startplasma-wayland" } &&
            argv.first().substringAfterLast('/') in setOf("startplasma-wayland", "plasma-dbus-run-session-if-needed")
    }

    private data class Core(val id: String, val title: String, val desktop: String, val command: String)

    // 最小安装可能只带会话启动器，没有显示管理器的 .desktop 文件。只认启动器，
    // 不依据控制面板、终端、图标主题等可单独安装的软件猜测整个桌面存在。
    private val wayland = listOf(
        Core("plasma", "KDE Plasma", "KDE", "startplasma-wayland"),
        Core("gnome", "GNOME", "GNOME", "gnome-session"),
        Core("lxqt-wayland", "LXQt", "LXQt", "startlxqtwayland"),
        Core("sway", "Sway", "sway", "sway"),
        Core("hyprland", "Hyprland", "Hyprland", "Hyprland"),
        Core("weston", "Weston", "Weston", "weston"),
    )
    private val xorg = listOf(
        Core("plasma", "KDE Plasma", "KDE", "startplasma-x11"),
        Core("xfce", "Xfce", "XFCE", "startxfce4"),
        Core("xfce", "Xfce", "XFCE", "xfce4-session"),
        Core("lxqt", "LXQt", "LXQt", "startlxqt"),
        Core("lxde", "LXDE", "LXDE", "startlxde"),
        Core("mate", "MATE", "MATE", "mate-session"),
        Core("cinnamon", "Cinnamon", "X-Cinnamon", "cinnamon-session"),
        Core("openbox", "Openbox", "Openbox", "openbox-session"),
        Core("i3", "i3", "i3", "i3"),
    )
    private val search = listOf("/usr/local/bin/", "/usr/bin/", "/bin/")
    private val validDesktop = Regex("[A-Za-z0-9_.+-]+")

    fun installed(space: LinuxSpace): List<Session> {
        val result = mutableListOf<Session>()
        val executables = mutableMapOf<String, Boolean>()
        fun resolve(name: String): String? {
            if (name.isBlank() || name.any(Char::isISOControl) || '=' in name) return null
            fun available(path: String) = executables.getOrPut(path) { space.hasExecutable(path) }
            if (name.startsWith('/')) return name.takeIf { ".." !in name.split('/') && available(name) }
            if ('/' in name) return null
            return search.firstNotNullOfOrNull { (it + name).takeIf(::available) }
        }

        // 同名 X11 与 Wayland 会话都保留。每个协议内优先 /usr/local，隐藏项同样
        // 遮盖低优先级条目，避免后面的命令兜底又将管理者隐藏的会话加回来。
        for (x11 in listOf(false, true)) {
            val protocol = if (x11) "x11" else "wayland"
            val directory = if (x11) "xsessions" else "wayland-sessions"
            val cores = if (x11) xorg else wayland
            val files = mutableSetOf<String>()
            val commands = mutableSetOf<List<String>>()
            val claimed = mutableSetOf<String>()
            for (prefix in listOf("/usr/local/share", "/usr/share")) {
                val dir = "$prefix/$directory"
                val names = try { space.guestPath(dir).list() } catch (_: IOException) { null }
                for (file in names?.sorted().orEmpty()) {
                    if (!file.endsWith(".desktop") || file.startsWith('.') || '/' in file ||
                        file.any(Char::isISOControl) || !files.add(file)) continue
                    val stem = file.removeSuffix(".desktop")
                    val path = "$dir/$file"
                    // 旧 Plasma 的文件名为 plasmawayland 或 plasmax11。本地覆盖可只写
                    // Hidden=true 而不带 Exec，也须拦住同一启动器的命令兜底。
                    val key = stem.lowercase()
                    claimed.add(key)
                    if (key.endsWith(protocol)) claimed.add(key.removeSuffix(protocol).trimEnd('-', '_'))
                    val info = try { fields(space.readTextLines(path, 262144)) } catch (_: IOException) { continue }
                    val words = tokens(info["Exec"].orEmpty()) ?: continue
                    val core = cores.firstOrNull { c -> words.any { it.substringAfterLast('/') == c.command } }
                    if (core != null) claimed.add(core.id)
                    if (info["Type"] !in listOf(null, "Application", "XSession", "WaylandSession")) continue
                    if (listOf("Hidden", "NoDisplay", "Terminal").any { info[it].toBoolean() }) continue
                    val title = sequenceOf("Name[zh_CN]", "Name[zh]", "Name")
                        .mapNotNull { info[it] }.firstOrNull { it.isNotBlank() && it.none(Char::isISOControl) } ?: continue
                    val check = info["TryExec"]
                    if (!check.isNullOrBlank()) {
                        val candidate = if (check.startsWith('"')) tokens(check)?.singleOrNull() else check
                        if (candidate == null || resolve(candidate) == null) continue
                    }
                    val program = resolve(words.first()) ?: continue
                    val argv = arguments(words, program, title, path, info["Icon"]) ?: continue
                    val desktop = info["DesktopNames"]?.split(';')?.map(String::trim)?.firstOrNull(validDesktop::matches)
                        ?: core?.desktop ?: stem.takeIf(validDesktop::matches) ?: continue
                    if (!commands.add(argv)) continue
                    result.add(Session("$protocol:$stem", title, argv, desktop, x11,
                        core?.desktop == "KDE" || desktop.equals("KDE", ignoreCase = true)))
                }
            }
            for (core in cores) {
                if (core.id in claimed) continue
                val command = resolve(core.command) ?: continue
                claimed.add(core.id)
                result.add(Session("$protocol:${core.id}", core.title, listOf(command),
                    core.desktop, x11, core.desktop == "KDE"))
            }
        }
        return result.sortedWith(compareBy({ it.x11 }, { !it.plasma }, { it.title }, { it.id }))
    }

    private fun fields(lines: List<String>): Map<String, String> {
        val fields = mutableMapOf<String, String>()
        var active = false
        for (raw in lines) {
            val line = raw.removePrefix("\uFEFF").trim()
            if (line.startsWith('[')) {
                if (active) break // 后续 [Desktop Action ...] 的命令不能覆盖会话入口。
                active = line == "[Desktop Entry]"
            } else if (active && !line.startsWith('#') && '=' in line) {
                fields[line.substringBefore('=').trim()] = line.substringAfter('=').trim()
            }
        }
        return fields
    }

    // 与 Fusion.scanApps 的双引号和反斜杠规则一致，保留明确的空参数。
    // 独立解析会话文件，因为应用目录扫描器不读取 xsessions 和 TryExec。
    private fun tokens(exec: String): List<String>? {
        val words = mutableListOf<String>()
        val word = StringBuilder()
        var quoted = false
        var escaped = false
        var started = false
        for (c in exec) {
            if (c.isISOControl() && c != '\t') return null
            if (!quoted && !escaped && c.isWhitespace()) {
                if (started) words.add(word.toString())
                word.clear()
                started = false
                continue
            }
            started = true
            when {
                escaped -> { word.append(c); escaped = false }
                c == '\\' -> escaped = true
                c == '"' -> quoted = !quoted
                !quoted && c in "|;&<>" -> return null
                else -> word.append(c)
            }
        }
        if (quoted || escaped) return null
        if (started) words.add(word.toString())
        return words.takeIf { it.isNotEmpty() }
    }

    private fun arguments(words: List<String>, program: String, title: String, path: String,
                          icon: String?): List<String>? {
        val argv = mutableListOf(program)
        for (arg in words.drop(1)) when (arg) {
            "%f", "%F", "%u", "%U" -> Unit // 启动桌面时没有选中文件。
            "%c" -> argv.add(title)
            "%k" -> argv.add(path)
            "%i" -> if (!icon.isNullOrBlank() && icon.none(Char::isISOControl)) {
                argv.add("--icon")
                argv.add(icon)
            }
            else -> {
                if ('%' in arg.replace("%%", "")) return null
                argv.add(arg.replace("%%", "%"))
            }
        }
        return argv
    }
}
