package dev.asl.ng

import android.Manifest
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import dev.asl.ng.runtime.LinuxSpace
import kotlinx.coroutines.*
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.extra.SuperSwitch

@Composable
internal fun CameraSetting(space: LinuxSpace) = key(space.id()) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(LinuxCamera.enabled(context, space)) }
    var front by remember { mutableStateOf(LinuxCamera.front(context, space)) }
    var preparing by remember { mutableStateOf(false) }
    fun authorize(granted: Boolean) {
        if (!granted) {
            LinuxCamera.configure(context, space, false, front)
            enabled = false
            Toast.makeText(context, "未获得安卓摄像头权限", Toast.LENGTH_SHORT).show()
            return
        }
        preparing = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { ensureCameraTools(context, space) }
                check(LinuxCamera.granted(context)) { "摄像头权限已撤销" }
                LinuxCamera.configure(context, space, true, front)
                enabled = true
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                Toast.makeText(context, error.message?.take(200) ?: "摄像头组件安装失败", Toast.LENGTH_LONG).show()
            } finally { preparing = false }
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission(), ::authorize)
    Card(Modifier.fillMaxWidth()) {
        Column {
            SuperSwitch(title = "摄像头", summary = if (preparing) "正在检查并安装视频组件…"
                else "仅在当前空间的窗口可见且有应用读取时采集。首次开启按需安装组件，重开应用后生效。",
                checked = enabled, onCheckedChange = {
                    if (!preparing) {
                        if (!it) {
                            enabled = false
                            LinuxCamera.configure(context, space, false, front)
                        } else if (LinuxCamera.granted(context)) authorize(true)
                        else permission.launch(Manifest.permission.CAMERA)
                    }
                })
            if (enabled) SuperSwitch(title = "使用前置摄像头", checked = front, onCheckedChange = {
                front = it
                LinuxCamera.configure(context, space, true, it)
            })
        }
    }
}

private fun ensureCameraTools(context: Context, space: LinuxSpace) {
    fun ready(): Boolean {
        val check = listOf("/usr/bin/bash", "-ec", """
            for program in python3 dbus-run-session pipewire wireplumber pw-dump pw-cli gst-launch-1.0; do
                command -v "${'$'}program" >/dev/null
            done
            for plugin in jpegparse jpegdec videoconvert videorate pipewiresink pipewiresrc; do
                gst-inspect-1.0 "${'$'}plugin" >/dev/null 2>&1
            done
        """.trimIndent())
        return space.startCommand(check, emptyMap()).use { it.await().succeeded() }
    }
    if (ready()) return
    check(space.id().distribution() == "ubuntu") {
        "请先在此空间安装 PipeWire、WirePlumber、Python 3、D-Bus、GStreamer 及其 JPEG 和 PipeWire 插件"
    }
    UbuntuPackages.transact(context, space, {}) {
        refresh()
        install(listOf("python3", "dbus-daemon", "pipewire", "pipewire-bin", "wireplumber",
            "gstreamer1.0-tools", "gstreamer1.0-plugins-good", "gstreamer1.0-plugins-bad", "gstreamer1.0-pipewire"))
        clean()
    }
    check(ready()) { "摄像头组件检查失败，请检查 PipeWire 和 GStreamer 插件" }
}
