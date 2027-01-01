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
import dev.asl.ng.runtime.ComponentVersions
import dev.asl.ng.runtime.LinuxSpace
import kotlinx.coroutines.*
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.extra.SuperDropdown
import top.yukonga.miuix.kmp.extra.SuperSwitch
import java.io.File

// 调试构建也可能使用正式包名。只有独立验收包提供设备测试终端。
internal val Context.isAcceptancePackage get() = packageName == "dev.asl.ng.acceptance"
internal val LinuxSpace.supportsFusionApps get() = id().distribution() == "ubuntu"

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
    // 摄像头由可见的图形会话按需采集。只有终端的空间没有消费端，验收包保留跨发行版测试入口。
    if (context.isAcceptancePackage || ((space.supportsFusionApps || KdeInstallation.supports(space.id().distribution())) &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY))) {
        CameraSetting(space)
    }
    var showSensors by remember { mutableStateOf(false) }
    val sensors = remember(showSensors) {
        if (showSensors) context.getSystemService(android.hardware.SensorManager::class.java)
            ?.getSensorList(android.hardware.Sensor.TYPE_ALL).orEmpty() else emptyList()
    }
    Card(Modifier.fillMaxWidth()) {
        Column {
            AssociationRow("Android 传感器", if (showSensors) "${sensors.size} 项" else "›",
                subtitle = "查看设备可枚举的传感器。") { showSensors = !showSensors }
            if (context.isAcceptancePackage) {
                Toggle("传感器采样", "允许当前空间的加速度计终端读取加速度，离开即停止。", prefs.getBoolean("sensor", false)) {
                    prefs.edit().putBoolean("sensor", it).apply()
                }
            }
            sensors.forEach { sensor -> AssociationRow(sensor.name, subtitle = sensor.stringType, enabled = false) {} }
        }
    }
}

@Composable
internal fun HostSetting(space: LinuxSpace) = key(space.id()) {
    HostDevelopmentSetting(space)
    val host = LocalContext.current
    if (host.isAcceptancePackage) Card(Modifier.fillMaxWidth()) {
        Toggle("软件 TPM 2.0", "用于开发和测试。首次开启会按需安装组件，重开 Linux 终端或图形会话后生效。",
            host.devicePrefs(space).getBoolean("tpm", false)) {
            SoftwareTpm.configure(host, space, it)
        }
    }
}

private data class GraphicsOption(val id: String, val label: String, val description: String)

// 空间和按应用菜单共用 NG 探测到的可用驱动。设置只保存选择，设备节点和 ICD 由 NG 决定。
private fun graphicsOptions(available: List<String>) = buildList<GraphicsOption> {
    for (driver in available) {
        when (driver) {
            "g2" -> add(GraphicsOption(driver, "G2", "通过 Mesa 和 Vulkan 使用玄戒 GPU。"))
            "manet" -> add(GraphicsOption(driver, "Manet", "使用 Manet Vulkan 驱动和共享 Mesa。"))
            "turnip" -> add(GraphicsOption(driver, "Turnip", "通过 Mesa 和 Vulkan 使用高通 Adreno GPU。"))
            "venus" -> add(GraphicsOption(driver, "Venus", "通过 Android 系统的 Vulkan 驱动使用 GPU。"))
        }
    }
    add(GraphicsOption("software", "软件渲染", "使用 CPU 渲染，新开窗口生效。"))
}

// 设置、融合主窗口与分屏服务共用 NG 的空间偏好和驱动可用性判断。
internal fun graphicsMode(context: Context, space: LinuxSpace, appOverride: String? = null,
                          available: List<String> = ComponentVersions.availableDrivers(context)): String =
    ComponentVersions.graphicsMode(context, space.id(), appOverride, available)

@Composable
internal fun GraphicsSetting(space: LinuxSpace, onAppGraphics: () -> Unit) = key(space.id()) {
    val context = LocalContext.current
    val available = remember(context) { ComponentVersions.availableDrivers(context) }
    val options = remember(available) {
        listOf(GraphicsOption("auto", "自动", "根据当前设备和已安装的驱动自动选择。")) + graphicsOptions(available)
    }
    var active by remember(available) { mutableStateOf(graphicsMode(context, space, available = available)) }
    Card(Modifier.fillMaxWidth()) {
        Column {
            for ((mode, label, description) in options) {
                AssociationRow(label, if (mode == active) "已选" else "", mode == active, description) {
                    try {
                        ComponentVersions.selectGraphics(context, space.id(), mode)
                        active = mode
                    } catch (error: java.io.IOException) {
                        Toast.makeText(context, error.message ?: "保存渲染方式失败", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }
    if (space.supportsFusionApps) Card(Modifier.fillMaxWidth()) {
        AssociationRow("按应用选择渲染方式", "›") { onAppGraphics() }
    }
}

// 切换空间时清除旧应用列表和展开中的菜单，避免将同名应用的选择写给另一个空间。
@Composable
internal fun AppGraphics(space: LinuxSpace, modifier: Modifier) = key(space.id()) {
    val context = LocalContext.current
    val options = remember(context) { graphicsOptions(ComponentVersions.availableDrivers(context)) }
    val modes = remember(options) { listOf("default") + options.map { it.id } }
    val labels = remember(options) { listOf("跟随空间") + options.map { it.label } }
    val prefs = context.devicePrefs(space)
    ApplicationOptions(space, modifier) { app ->
        val key = "graphics.${app.id()}"
        var selected by remember(prefs, key, modes) { mutableIntStateOf(modes.indexOf(prefs.getString(key, "default")).coerceAtLeast(0)) }
        SuperDropdown(title = app.title(),
            items = labels, selectedIndex = selected, showValue = true,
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
        SuperDropdown(title = app.title(),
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
    // 桌面和融合应用采用不同的窗口管理方式。按应用按钮只存 Ubuntu 的空间编号，
    // 旧页面重组时不能借用同号 Debian 或 Fedora 空间继续写这些偏好。
    if (!space.supportsFusionApps) return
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
