package dev.asl.ng

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import dev.asl.ng.runtime.LinuxSpace
import kotlinx.coroutines.*
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.extra.SuperSwitch
import java.io.File

internal fun Context.devicePrefs(space: LinuxSpace) =
    getSharedPreferences("devices-${space.id().distribution()}-${space.id().number()}", Context.MODE_PRIVATE)

// Fusion windows and KDE run in separate processes.
internal fun clipboardEnabled(context: Context) = File(context.noBackupFilesDir, "clipboard-sync").exists()
internal fun setClipboardEnabled(context: Context, enabled: Boolean) {
    val file = File(context.noBackupFilesDir, "clipboard-sync")
    if (enabled) file.createNewFile() else file.delete()
}

@Composable
private fun Toggle(title: String, summary: String, initial: Boolean, change: (Boolean) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var checked by remember(initial) { mutableStateOf(initial) }
    var busy by remember { mutableStateOf(false) }
    SuperSwitch(title = title, summary = summary, checked = checked, onCheckedChange = { value ->
        if (!busy) {
            busy = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { change(value) }
                    checked = value
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    Toast.makeText(context, error.message ?: "设置失败", Toast.LENGTH_LONG).show()
                } finally { busy = false }
            }
        }
    })
}

@Composable
internal fun DeviceSettings(space: LinuxSpace) = key(space.id()) {
    val context = LocalContext.current
    val prefs = context.devicePrefs(space)
    fun allowed() = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    var mic by remember { mutableStateOf(allowed() && prefs.getBoolean("mic", false)) }
    fun microphone(value: Boolean) {
        prefs.edit().putBoolean("mic", value).apply()
        SpaceAudioProvider.refreshMicrophone(space.id())
        mic = value
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        microphone(it)
        if (!it) Toast.makeText(context, "未获得安卓麦克风权限", Toast.LENGTH_SHORT).show()
    }
    Card(Modifier.fillMaxWidth()) {
        Toggle("剪贴板互通", "Android 和 Linux 应用之间同步纯文本。", clipboardEnabled(context)) {
            setClipboardEnabled(context, it)
        }
    }
    NotificationSetting(space)
    DesktopTrayOverlaySetting(space)
    Card(Modifier.fillMaxWidth()) {
        Column {
            Toggle("音频输出", "通过 Android 扬声器或当前音频设备播放 Linux 声音。", prefs.getBoolean("output", true)) {
                SpaceAudio(context, space, false).use { audio ->
                    audio.start()
                    audio.output(it)
                }
            }
            SuperSwitch(title = "麦克风", summary = "允许当前空间的前台会话使用 Android 麦克风录音。",
                checked = mic, onCheckedChange = {
                    if (it && !allowed()) permission.launch(Manifest.permission.RECORD_AUDIO) else microphone(it)
                })
        }
    }
    CameraSetting(space)
    var showSensors by remember { mutableStateOf(false) }
    val sensors = remember(showSensors) {
        if (showSensors) context.getSystemService(android.hardware.SensorManager::class.java)
            ?.getSensorList(android.hardware.Sensor.TYPE_ALL).orEmpty() else emptyList()
    }
    Card(Modifier.fillMaxWidth()) {
        Column {
            AssociationRow("Android 传感器", if (showSensors) "${sensors.size} 项" else "›",
                subtitle = "查看设备可枚举的传感器。") { showSensors = !showSensors }
            Toggle("传感器采样", "允许当前空间的加速度计终端读取加速度，离开即停止。", prefs.getBoolean("sensor", false)) {
                prefs.edit().putBoolean("sensor", it).apply()
            }
            sensors.forEach { sensor -> AssociationRow(sensor.name, subtitle = sensor.stringType, enabled = false) {} }
        }
    }
}

@Composable
internal fun HostSetting(space: LinuxSpace) = key(space.id()) {
    HostDevelopmentSetting(space)
    val host = LocalContext.current
    Card(Modifier.fillMaxWidth()) {
        Toggle("软件 TPM 2.0", "用于开发和测试。首次开启会按需安装组件，重开 Linux 终端或图形会话后生效。",
            host.devicePrefs(space).getBoolean("tpm", false)) {
            SoftwareTpm.configure(host, space, it)
        }
    }
}

private fun graphicsFile(context: Context, space: LinuxSpace, name: String) =
    File(context.noBackupFilesDir, "$name-${space.id().distribution()}-${space.id().number()}")

internal fun graphicsMode(context: Context, space: LinuxSpace) =
    graphicsFile(context, space, "renderer").takeIf { it.exists() }?.readText() ?: "auto"

@Composable
internal fun GraphicsSetting(space: LinuxSpace, onAppGraphics: () -> Unit) = key(space.id()) {
    val context = LocalContext.current
    var active by remember { mutableStateOf(graphicsMode(context, space)) }
    Card(Modifier.fillMaxWidth()) {
        Column {
            for ((mode, label, description) in listOf(
                Triple("auto", "自动", "玄戒优先使用共享 G2 驱动。"),
                Triple("g2", "G2", "通过 Mesa 和 Vulkan 使用玄戒 GPU。"),
                Triple("manet", "Manet", "使用 Manet Vulkan 驱动和共享 Mesa。"),
                Triple("software", "软件渲染", "使用 CPU 渲染，新开窗口生效。")
            )) AssociationRow(label, if (mode == active) "已选" else "", mode == active, description) {
                graphicsFile(context, space, "renderer").writeText(mode)
                active = mode
            }
        }
    }
    if (space.id().distribution() == "ubuntu") Card(Modifier.fillMaxWidth()) {
        AssociationRow("按应用选择渲染方式", "›") { onAppGraphics() }
    }
}

@Composable
internal fun AppGraphics(space: LinuxSpace, modifier: Modifier) {
    val context = LocalContext.current
    ApplicationOptions(space, modifier) { app ->
        val prefs = context.devicePrefs(space)
        val modes = listOf("default", "g2", "manet", "software")
        val key = "graphics.${app.id()}"
        var selected by remember(key) { mutableIntStateOf(modes.indexOf(prefs.getString(key, "default")).coerceAtLeast(0)) }
        top.yukonga.miuix.kmp.extra.SuperDropdown(title = app.title(),
            items = listOf("跟随空间", "G2", "Manet", "软件渲染"), selectedIndex = selected, showValue = true,
            onSelectedIndexChange = { index ->
                prefs.edit().putString(key, modes[index]).apply()
                selected = index
            })
    }
}

@Composable
internal fun WindowButtonsSetting(space: LinuxSpace, modifier: Modifier) {
    val context = LocalContext.current
    val number = space.id().number()
    ApplicationOptions(space, modifier) { app ->
        val options = FusionChrome.Buttons.entries
        var current by remember { mutableStateOf(FusionChrome.buttons(context, number, app.id())) }
        top.yukonga.miuix.kmp.extra.SuperDropdown(title = app.title(),
            items = options.map { it.label }, selectedIndex = current.ordinal, showValue = true,
            onSelectedIndexChange = { index ->
                try {
                    FusionChrome.save(context, number, app.id(), options[index])
                    current = options[index]
                } catch (_: java.io.IOException) {
                    Toast.makeText(context, "保存窗口按钮设置失败", Toast.LENGTH_SHORT).show()
                }
            })
    }
}

@Composable
private fun ApplicationOptions(space: LinuxSpace, modifier: Modifier,
                               option: @Composable (dev.asl.ng.runtime.Fusion.App) -> Unit) {
    val apps by produceState<Result<List<dev.asl.ng.runtime.Fusion.App>>?>(null, space) {
        value = withContext(Dispatchers.IO) { runCatching { dev.asl.ng.runtime.Fusion(space).apps() } }
    }
    val catalog = apps
    LazyColumn(modifier, contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 40.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val message = when {
            catalog == null -> "正在读取应用…"
            catalog.isFailure -> "无法读取应用列表"
            catalog.getOrThrow().isEmpty() -> "尚未安装图形应用"
            else -> null
        }
        if (message != null) item { top.yukonga.miuix.kmp.basic.Text(message) }
        else items(catalog?.getOrNull().orEmpty(), key = { it.id() }) { app ->
            Card(Modifier.fillMaxWidth()) { option(app) }
        }
    }
}
