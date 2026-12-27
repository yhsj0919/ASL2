package dev.asl.ng

import android.Manifest
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.SpaceAccounts
import kotlinx.coroutines.*
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.extra.SuperSwitch
import java.io.IOException

internal fun ensureEvents(context: Context, space: LinuxSpace) {
    val distro = space.id().distribution()
    fun ready(): Boolean {
        val check = """
            set -eu
            test -x /usr/bin/dbus-run-session
            test -x /usr/bin/dbus-daemon
            test -r /usr/share/dbus-1/session.conf
            if [ "$1" = ubuntu ]; then test -x /usr/bin/notify-send; fi
            exec /usr/bin/python3 -I -c 'from gi.repository import Gio, GLib'
        """.trimIndent()
        val account = SpaceAccounts(space).selected()
        val identity = LinuxSpace.Identity(account?.uid() ?: 0L, account?.gid() ?: 0L, account?.groups().orEmpty())
        return space.startCommandAs(identity, listOf("/usr/bin/bash", "-c", check, "asl-check-events", distro),
            emptyMap()).use { command ->
            command.input().close()
            command.output().bufferedReader().useLines { lines -> lines.forEach { _ -> } }
            command.await().succeeded()
        }
    }
    if (ready()) return
    if (distro != "ubuntu") {
        val python = if (distro == "fedora") "python3-gobject" else "python3-gi 和 gir1.2-glib-2.0"
        throw IOException("当前空间需要安装 dbus-daemon、dbus-run-session 和 $python")
    }
    UbuntuPackages.transact(context, space, {}) {
        repairPythonResources()
        if (ready()) return@transact
        refresh()
        install(listOf("python3-gi", "gir1.2-glib-2.0", "dbus-daemon", "libnotify-bin"))
        repairPythonResources()
        clean()
    }
    if (!ready()) throw IOException("通知组件尚未安装完整")
}

@Composable
internal fun NotificationSetting(space: LinuxSpace) = key(space.id()) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = context.devicePrefs(space)
    var requested by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    var installing by remember { mutableStateOf(false) }
    val options = listOf(
        Triple("events", "Linux 应用通知", "在 Android 通知栏显示 Linux 应用的消息。"),
        Triple("tray", "Linux 托盘提醒", "将托盘图标闪动或需要关注的状态转为 Android 通知。"),
        Triple("music", "Linux 音乐控制", "在 Android 媒体控件里查看和控制 Linux 播放器。"),
    )
    val settings = remember {
        mutableStateMapOf<String, Boolean>().apply {
            for ((option) in options) this[option] = LinuxNotifications.allowed(context) && prefs.getBoolean(option, false)
        }
    }
    val lifecycle = (context as? androidx.lifecycle.LifecycleOwner)?.lifecycle
    DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                val allowed = LinuxNotifications.allowed(context)
                for ((option) in options) settings[option] = allowed && prefs.getBoolean(option, false)
                EventsProvider.refresh(space.id())
            }
        }
        lifecycle?.addObserver(observer)
        onDispose { lifecycle?.removeObserver(observer) }
    }
    fun update(option: String, active: Boolean) {
        prefs.edit().putBoolean(option, active).apply()
        settings[option] = active
        EventsProvider.refresh(space.id())
    }
    fun enable(option: String) {
        installing = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { ensureEvents(context, space) }
                val first = settings.values.none { it }
                update(option, true)
                if (first) Toast.makeText(context, "新打开的融合应用和终端会连接通知服务", Toast.LENGTH_SHORT).show()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Toast.makeText(context, error.message ?: "通知组件安装失败", Toast.LENGTH_LONG).show()
            } finally {
                installing = false
            }
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && LinuxNotifications.allowed(context) && options.any { it.first == requested }) enable(requested)
        else Toast.makeText(context, "未获得 Android 通知权限", Toast.LENGTH_SHORT).show()
    }
    for ((option, title, summary) in options) {
        Card(Modifier.fillMaxWidth()) {
            SuperSwitch(title = title, summary = if (installing && requested == option) "正在准备通知组件…" else summary,
                checked = settings[option] == true, enabled = !installing, onCheckedChange = { next ->
                    requested = option
                    when {
                        !next -> update(option, false)
                        LinuxNotifications.allowed(context) -> enable(option)
                        else -> permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                })
        }
    }
}
