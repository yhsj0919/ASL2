package dev.asl.ng

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.compose.runtime.rememberCoroutineScope
import android.widget.Toast
import dev.asl.ng.runtime.LinuxSpace
import kotlinx.coroutines.*

import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.extra.SuperSwitch

@Composable
internal fun DesktopTrayOverlaySetting(space: LinuxSpace) {
    val context = LocalContext.current
    val lifecycle = (context as? LifecycleOwner)?.lifecycle
    val scope = rememberCoroutineScope()
    val prefs = context.devicePrefs(space)
    var allowed by remember(context) { mutableStateOf(Settings.canDrawOverlays(context)) }
    var enabled by remember(space.id()) { mutableStateOf(prefs.getBoolean(LinuxNotifications.OVERLAY, false)) }
    var pendingSpace by rememberSaveable { mutableStateOf("") }
    var preparing by remember { mutableStateOf(false) }
    fun update(value: Boolean) {
        prefs.edit().putBoolean(LinuxNotifications.OVERLAY, value).apply()
        enabled = value
        EventsProvider.refresh(space.id())
    }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        allowed = Settings.canDrawOverlays(context)
        if (allowed && pendingSpace == space.id().toString()) update(true)
        pendingSpace = ""
    }
    fun request(enable: Boolean) {
        if (preparing) return
        preparing = true
        scope.launch {
            try {
                if (enable) withContext(Dispatchers.IO) { ensureEvents(context, space) }
                if (enable && Settings.canDrawOverlays(context)) {
                    allowed = true
                    update(true)
                } else {
                    pendingSpace = if (enable) space.id().toString() else ""
                    settings.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.fromParts("package", context.packageName, null)))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                pendingSpace = ""
                Toast.makeText(context, error.message ?: "无法打开悬浮托盘设置", Toast.LENGTH_LONG).show()
            } finally {
                preparing = false
            }
        }
    }
    DisposableEffect(lifecycle, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                allowed = Settings.canDrawOverlays(context)
                DesktopTrayOverlay.refresh(context.applicationContext)
            }
        }
        lifecycle?.addObserver(observer)
        onDispose { lifecycle?.removeObserver(observer) }
    }
    Card(Modifier.fillMaxWidth()) {
        Column {
            AssociationRow("桌面悬浮托盘", if (allowed) "已授权  ›" else "未授权  ›",
                subtitle = if (allowed) null else "授权后显示当前空间的托盘图标。", enabled = !preparing) {
                request(!allowed)
            }
            if (allowed) SuperSwitch(title = "显示当前空间的托盘图标",
                summary = if (preparing) "正在准备托盘组件…" else "新打开的融合应用和终端会连接托盘服务。",
                checked = enabled, enabled = !preparing, onCheckedChange = {
                    if (it) request(true) else update(false)
                })
        }
    }
}
