package dev.asl.ng

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.util.concurrent.TimeUnit

private const val MONITOR = "settings_enable_monitor_phantom_procs"
private const val INTRO_SEEN = "environmentIntroSeen"
private const val ASKED = "askedForNotifications"

private data class EnvironmentStatus(
    val childProcessesUnrestricted: Boolean?,
    val powerExempt: Boolean?,
    val notifications: Boolean,
) {
    val ready get() = childProcessesUnrestricted == true && powerExempt == true && notifications
}

// Android 的“停用子进程限制”与监控标志方向相反。按 FeatureFlagUtils 的优先级
// 先查 Global，再查开发者选项写入的持久属性。厂商未公开时不能用进程上限猜测。
private fun childProcessesUnrestricted(context: Context): Boolean? {
    val global = runCatching { Settings.Global.getString(context.contentResolver, MONITOR) }.getOrNull()
    val raw = global?.takeIf { it.isNotBlank() } ?: runCatching {
        val process = ProcessBuilder("/system/bin/getprop", "persist.sys.fflag.override.$MONITOR").start()
        try {
            if (!process.waitFor(500, TimeUnit.MILLISECONDS) || process.exitValue() != 0) return null
            process.inputStream.bufferedReader().use { it.readLine() }
        } finally {
            process.destroy()
        }
    }.getOrNull()
    return raw?.trim()?.lowercase()?.toBooleanStrictOrNull()?.not()
}

private fun readEnvironment(context: Context) = EnvironmentStatus(
    childProcessesUnrestricted(context),
    // 只反映 Android 的电池优化白名单，厂商独立的后台省电策略没有统一读取接口。
    runCatching { context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) }.getOrNull(),
    BackgroundSessionService.allowed(context),
)

private fun Context.openSetting(vararg targets: Intent) {
    for (target in targets) {
        if (runCatching { startActivity(target) }.isSuccess) return
    }
    Toast.makeText(this, "无法直接打开，请按提示在系统设置中查找", Toast.LENGTH_LONG).show()
}

private val xiaomiPowerPolicy = Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true) ||
    Build.BRAND.lowercase() in setOf("xiaomi", "redmi", "poco")

private fun Context.openPowerPolicy(pkg: Uri, appLabel: String) {
    val appInfo = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)
    if (xiaomiPowerPolicy) {
        // 澎湃 OS 的 Android 用电页只显示“允许后台使用”，即使开着也可能仍是智能限制。
        // 先打开安全中心的本应用省电策略，旧版由电量和性能管理，均不可用时从应用信息进入。
        openSetting(
            Intent().setClassName("com.miui.securitycenter", "com.miui.powercenter.legacypowerrank.PowerDetailActivity")
                .putExtra("package_name", packageName)
                .putExtra("iconPackage", packageName)
                .putExtra("title", appLabel)
                .putExtra("showMenus", false),
            Intent().setClassName("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity")
                .putExtra("package_name", packageName)
                .putExtra("package_label", appLabel),
            appInfo,
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
        )
    } else {
        openSetting(Intent("android.settings.VIEW_ADVANCED_POWER_USAGE_DETAIL", pkg),
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), appInfo)
    }
}

private fun Context.environmentPreferences() = getSharedPreferences("host-environment", Context.MODE_PRIVATE)

@Composable
internal fun FirstLaunchEnvironment(activity: ComponentActivity, hasSpaces: Boolean): Boolean {
    val prefs = remember(activity) { activity.environmentPreferences() }
    // 已有空间的升级用户和在旧引导点过跳过的用户，仍可从设置单独复查。
    var show by rememberSaveable {
        mutableStateOf(!hasSpaces && !prefs.getBoolean(INTRO_SEEN, false) && !prefs.getBoolean("skipSetupCheck", false))
    }
    LaunchedEffect(prefs) {
        if (!prefs.getBoolean(INTRO_SEEN, false)) prefs.edit().putBoolean(INTRO_SEEN, true).apply()
    }
    if (show) {
        BackHandler { show = false }
        HomeFrame(null, navigate = {}) {
            EnvironmentCheck(activity, Modifier.widthIn(max = 660.dp).fillMaxWidth().weight(1f)) { show = false }
        }
    }
    return show
}

@Composable
internal fun EnvironmentCheck(activity: ComponentActivity, modifier: Modifier, onContinue: (() -> Unit)? = null) {
    val prefs = remember(activity) { activity.environmentPreferences() }
    val intro = onContinue != null
    var status by remember { mutableStateOf<EnvironmentStatus?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var manual by remember { mutableStateOf(false) }
    // 从系统设置返回时只更新本页，避免重建 Activity 或重置当前空间。
    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) revision++
        }
        activity.lifecycle.addObserver(observer)
        onDispose { activity.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(revision) {
        val result = withContext(Dispatchers.IO) { readEnvironment(activity.applicationContext) }
        status = result
        BackgroundSessionService.refresh()
        if (result.ready && intro) {
            onContinue?.invoke()
            return@LaunchedEffect
        }
        if (manual) {
            manual = false
            Toast.makeText(activity, "已重新检测运行环境", Toast.LENGTH_SHORT).show()
        }
    }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        revision++
    }
    val state = status ?: return
    if (intro && state.ready) return
    val colors = MiuixTheme.colorScheme
    val pkg = Uri.fromParts("package", activity.packageName, null)
    val appLabel = remember(activity) { activity.applicationInfo.loadLabel(activity.packageManager).toString() }
    Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (intro) {
            Text("环境检测", style = MiuixTheme.textStyles.title1)
            Text("以下设置有助于 Linux 会话在后台稳定运行。可以跳过，稍后在「设置」中重新检测。",
                color = colors.onSurface.copy(alpha = .65f))
        }
        Card(Modifier.fillMaxWidth()) {
            Column {
                if (!intro || state.childProcessesUnrestricted != true) {
                    val detail = when (state.childProcessesUnrestricted) {
                        true -> "已停用"
                        false -> "去设置 ›"
                        null -> "需核对 ›"
                    }
                    AssociationRow("子进程限制", detail, subtitle = if (state.childProcessesUnrestricted == true) null
                        else "在开发者选项中开启「停用子进程限制」，减少桌面或浏览器意外退出。此设置影响所有应用。") {
                        activity.openSetting(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
                            Intent(Settings.ACTION_SETTINGS))
                    }
                }
                if (!intro || state.powerExempt != true) {
                    val detail = when {
                        state.powerExempt == true -> "系统已豁免"
                        xiaomiPowerPolicy -> "核对策略 ›"
                        state.powerExempt == false -> "去设置 ›"
                        else -> "需核对 ›"
                    }
                    val guide = when {
                        xiaomiPowerPolicy -> "在「$appLabel」的省电策略中选择「无限制」。若打开应用信息，请点「省电策略」。"
                        state.powerExempt == true -> null
                        else -> "在「$appLabel」的电池设置中点按「允许后台使用」，选择「无限制」或「不优化」。"
                    }
                    AssociationRow("电池优化", detail, subtitle = guide) {
                        activity.openPowerPolicy(pkg, appLabel)
                    }
                }
                if (!intro || !state.notifications) {
                    AssociationRow("后台运行通知", if (state.notifications) "已开启" else "去开启 ›",
                        subtitle = if (state.notifications) null else "在通知栏查看仍在后台运行的 Linux 会话，点按可返回应用。") {
                        val permission = Manifest.permission.POST_NOTIFICATIONS
                        when {
                            !prefs.getBoolean(ASKED, false) &&
                                activity.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED -> {
                                prefs.edit().putBoolean(ASKED, true).apply()
                                notificationPermission.launch(permission)
                            }
                            LinuxNotifications.allowed(activity) -> {
                                BackgroundSessionService.ensureChannel(activity)
                                activity.openSetting(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                                    .putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
                                    .putExtra(Settings.EXTRA_CHANNEL_ID, BackgroundSessionService.CHANNEL),
                                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName))
                            }
                            else -> activity.openSetting(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName),
                                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg))
                        }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (onContinue != null) Button(onClick = onContinue, modifier = Modifier.weight(1f)) { Text("跳过") }
            Button(onClick = { manual = true; revision++ }, modifier = Modifier.weight(1.4f),
                colors = ButtonDefaults.buttonColors(color = colors.primary)) {
                Text("重新检测", color = colors.onPrimary)
            }
        }
    }
}
