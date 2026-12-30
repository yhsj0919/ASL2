package dev.asl.ng

import android.Manifest
import android.content.Context
import android.util.Size
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import dev.asl.ng.runtime.GuestCamera
import dev.asl.ng.runtime.GuestPackages
import dev.asl.ng.runtime.LinuxSpace
import kotlinx.coroutines.*
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.extra.SuperDropdown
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
            if (enabled) {
                SuperSwitch(title = "默认使用前置摄像头", summary = "支持多镜头的应用可在预览中切换前后摄。", checked = front, onCheckedChange = {
                    front = it
                    LinuxCamera.configure(context, space, true, it)
                })
                // 前后镜头的可用尺寸不同，切换时立即移除旧列表，避免选中另一个镜头的尺寸。
                key(front) { CameraResolution(space, front) }
            }
        }
    }
}

@Composable
private fun CameraResolution(space: LinuxSpace, front: Boolean) {
    val context = LocalContext.current
    val profiles = produceState<List<Size>?>(null, context, front) {
        value = try {
            withContext(Dispatchers.IO) { GuestCamera.profiles(context, front) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            android.util.Log.w("NGCamera", "无法读取摄像头尺寸", error)
            emptyList()
        }
    }.value
    if (profiles.isNullOrEmpty()) {
        AssociationRow("清晰度", if (profiles == null) "正在读取…" else "暂无可用尺寸", enabled = false) {}
        return
    }
    var quality by remember { mutableIntStateOf(LinuxCamera.quality(context, space)) }
    // 当前镜头不支持首选高度时按采集端的规则回退，保留首选值供切回另一镜头时使用。
    val selected = profiles.firstOrNull { it.height <= quality } ?: profiles.last()
    SuperDropdown(title = "清晰度", summary = "按镜头实际支持的尺寸切换。部分应用需要重开。",
        items = profiles.map { "${it.width} × ${it.height}" },
        selectedIndex = profiles.indexOf(selected), showValue = true,
        onSelectedIndexChange = { index ->
            LinuxCamera.setQuality(context, space, profiles[index].height)
            quality = profiles[index].height
        })
}

// 用户可能先在终端安装桌面，或在选装桌面前打开摄像头。两个入口共用原仓库
// 的媒体组件清单，开启摄像头本身不会安装 Plasma、图形驱动或其他发行版的软件包。
internal object CameraPackages {
    private val common = listOf("python3", "dbus-daemon", "pipewire", "wireplumber")
    val apt = common + listOf("pipewire-bin", "gstreamer1.0-tools", "gstreamer1.0-plugins-base",
        "gstreamer1.0-plugins-good", "gstreamer1.0-pipewire")
    val fedora = common + listOf("dbus-tools", "pipewire-utils", "gstreamer1", "gstreamer1-plugins-base",
        "gstreamer1-plugins-good", "pipewire-gstreamer", "/usr/bin/awk", "/usr/bin/install")
}

private fun ensureCameraTools(context: Context, space: LinuxSpace) {
    fun ready(): Boolean {
        val check = listOf("/usr/bin/bash", "-ec", """
            for program in python3 awk install dbus-daemon dbus-run-session pipewire wireplumber pw-dump pw-cli gst-launch-1.0; do
                command -v "${'$'}program" >/dev/null
            done
            for plugin in rawvideoparse pipewiresink pipewiresrc; do
                gst-inspect-1.0 "${'$'}plugin" >/dev/null 2>&1
            done
        """.trimIndent())
        return space.startCommand(check, space.mediaPluginEnvironment()).use { it.await().succeeded() }
    }
    if (ready()) return
    when (space.id().distribution()) {
        "ubuntu" -> UbuntuPackages.transact(context, space, {}) {
            refresh()
            install(CameraPackages.apt)
            clean()
        }
        "debian" -> PackageTransaction.transact(context, space, {}) {
            val apt = listOf("/usr/bin/apt-get", "-o", "DPkg::Lock::Timeout=120", "-o", "Acquire::Retries=2")
            run(apt + listOf("update", "-o", "APT::Update::Error-Mode=any"))
            run(GuestPackages.serviceAccount("messagebus", "/nonexistent", "System Message Bus"))
            run(apt + listOf("install", "-y", "--no-install-recommends", "--no-remove",
                "-o", "DPkg::Options::=--force-confold") + CameraPackages.apt)
        }
        "fedora" -> PackageTransaction.transact(context, space, {}) {
            run(listOf("/usr/bin/dnf", "-y", "--setopt=install_weak_deps=False", "install") + CameraPackages.fedora)
        }
        else -> error("请先在此空间安装 PipeWire、WirePlumber、Python 3、D-Bus、GStreamer 及其原始视频解析和 PipeWire 插件")
    }
    check(ready()) { "摄像头组件检查失败，请检查 PipeWire 和 GStreamer 插件" }
}
