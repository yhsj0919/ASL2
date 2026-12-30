package dev.asl.ng.runtime

import dev.asl.ng.DesktopSessions
import java.io.IOException

// 与 DesktopSessions.kt 单独编译运行，不加入 Android sourceSet。内存客体替身仅暴露三个查询接口。
internal class LinuxSpace(private val executables: Set<String>) {
    private val files = linkedMapOf<String, String?>()
    fun add(dir: String, id: String, text: String?) {
        files["$dir/$id.desktop"] = text?.trimIndent()
    }
    class Directory(private val names: Array<String>) {
        fun list() = names
    }
    fun guestPath(dir: String) = Directory(files.keys.filter { it.substringBeforeLast('/') == dir }
        .map { it.substringAfterLast('/') }.toTypedArray())
    fun readTextLines(path: String, limit: Int): List<String> {
        check(limit == 262144)
        val text = files[path] ?: throw IOException("不可读")
        if (text.length > limit) throw IOException("文件过大")
        return text.lines()
    }
    fun hasExecutable(path: String) = path in executables
}

private const val WAYLAND = "/usr/share/wayland-sessions"
private const val X11 = "/usr/share/xsessions"

fun main() {
    val guest = LinuxSpace(setOf("/usr/bin/startplasma-wayland", "/usr/bin/startplasma-x11",
        "/usr/local/bin/demo", "/usr/bin/demo", "/opt/Test Session/bin/run", "/bin/sway",
        "/usr/bin/startxfce4", "/usr/bin/xfce4-session", "/usr/bin/i3", "/usr/bin/weston"))
    guest.add(WAYLAND, "plasma", """
        [Desktop Entry]
        Name=Plasma
        Name[zh_CN]=等离子桌面
        Type=Application
        TryExec=startplasma-wayland
        Exec=/usr/bin/startplasma-wayland
        DesktopNames=KDE;Plasma;
        [Desktop Action Other]
        Name=Wrong
        Exec=demo
    """)
    guest.add(X11, "plasma", "[Desktop Entry]\nName=Plasma X11\nType=XSession\nExec=startplasma-x11")
    guest.add(WAYLAND, "alias", "[Desktop Entry]\nName=测试别名\nExec=demo --session=demo")
    guest.add(WAYLAND, "same", "[Desktop Entry]\nName=重复\nExec=/usr/local/bin/demo --session=demo")
    guest.add(WAYLAND, "demo", "[Desktop Entry]\nName=另一个会话\nExec=demo --session=other")
    guest.add(WAYLAND, "quoted", """
        [Desktop Entry]
        Name=Name
        Name[zh]=中文标题
        Icon=test-icon
        TryExec="/opt/Test Session/bin/run"
        Exec="/opt/Test Session/bin/run" "a b" c\ d "" %c %k %i %U 100%%
        DesktopNames=Test;
    """)
    guest.add(WAYLAND, "weston", "[Desktop Entry]\nName=Weston\nExec=weston")
    guest.add("/usr/local/share/wayland-sessions", "weston", "[Desktop Entry]\nHidden=true")
    guest.add(X11, "i3", "[Desktop Entry]\nName=i3\nExec=i3\nNoDisplay=true")
    guest.add(WAYLAND, "fail", null)
    guest.add(WAYLAND, "large", "x".repeat(262145))
    guest.add(WAYLAND, "no-binary", "[Desktop Entry]\nName=Missing\nExec=missing")
    guest.add(WAYLAND, "no-try", "[Desktop Entry]\nName=Try\nExec=demo\nTryExec=/bin/missing")
    guest.add(WAYLAND, "link", "[Desktop Entry]\nType=Link\nName=Link\nExec=demo")
    for ((i, line) in listOf("demo \"bad", "demo dangling\\", "demo ; ls", "demo %Z",
        "relative/demo", "/usr/../usr/bin/demo").withIndex())
        guest.add(WAYLAND, "broken-$i", "[Desktop Entry]\nName=Broken\nExec=$line")

    val sessions = DesktopSessions.installed(guest)
    check(sessions.map { it.id }.toSet() == setOf("wayland:plasma", "x11:plasma", "wayland:alias",
        "wayland:demo", "wayland:quoted", "wayland:sway", "x11:xfce")) { sessions }
    check(sessions.size == 7 && sessions.dropWhile { !it.x11 }.all { it.x11 })
    val plasma = sessions.first()
    check(plasma.standardPlasma && plasma.title == "等离子桌面" && plasma.desktop == "KDE")
    check(plasma.argv == listOf("/usr/bin/startplasma-wayland"))
    check(sessions.single { it.id == "x11:plasma" }.plasma)
    check(sessions.single { it.id == "wayland:quoted" }.argv == listOf("/opt/Test Session/bin/run",
        "a b", "c d", "", "中文标题", "$WAYLAND/quoted.desktop", "--icon", "test-icon", "100%"))
    check(sessions.single { it.id == "wayland:alias" }.argv == listOf("/usr/local/bin/demo", "--session=demo"))
    check(sessions.single { it.id == "x11:xfce" }.argv == listOf("/usr/bin/startxfce4"))
    val disabled = LinuxSpace(setOf("/usr/bin/startplasma-wayland"))
    disabled.add("/usr/local/share/wayland-sessions", "plasmawayland", "[Desktop Entry]\nHidden=true")
    disabled.add(WAYLAND, "plasmawayland", "[Desktop Entry]\nName=Plasma\nExec=startplasma-wayland")
    check(DesktopSessions.installed(disabled).isEmpty())
    val custom = LinuxSpace(setOf("/usr/bin/my-session"))
    custom.add(WAYLAND, "custom", "[Desktop Entry]\nName=My session\nDesktopNames=KDE;\nExec=my-session --profile private")
    val actual = DesktopSessions.installed(custom).single()
    check(actual.plasma && !actual.standardPlasma && actual.argv == listOf("/usr/bin/my-session", "--profile", "private"))
    check(DesktopSessions.installed(LinuxSpace(emptySet())).isEmpty())
    println("DesktopSessions PASS")
}
