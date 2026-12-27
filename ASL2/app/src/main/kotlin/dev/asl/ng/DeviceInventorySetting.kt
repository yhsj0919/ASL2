package dev.asl.ng

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import dev.asl.ng.runtime.LinuxSpace
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.util.Locale
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.extra.SuperSwitch

@Composable
internal fun HostDevelopmentSetting(space: LinuxSpace) {
    val context = LocalContext.current
    var hostDevelopment by remember(space.id()) { mutableStateOf(space.hostInfo().isPresent) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column {
            SuperSwitch(title = "Android 宿主开发调试",
                summary = "允许 Linux 枚举本机 Android。ADB 配对由 Android 无线调试授权。",
                checked = hostDevelopment,
                onCheckedChange = { enabled ->
                    runCatching { space.setHostDiscoveryAuthorized(enabled) }.onSuccess { hostDevelopment = enabled }.onFailure {
                        Toast.makeText(context, "无法更新 Linux 设备清单", Toast.LENGTH_SHORT).show()
                    }
                })
            if (hostDevelopment) {
                AssociationRow("打开 Android 开发者选项", "›",
                    subtitle = "可在无线调试中授权 Linux 的 ADB。断开或撤销配对请在系统设置中操作。") {
                    runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }.onFailure {
                        Toast.makeText(context, "请在系统设置中打开开发者选项", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }
}

@Composable
internal fun UsbStorageSetting(space: LinuxSpace) {
    val context = LocalContext.current
    fun connected() = context.getSystemService(UsbManager::class.java)?.deviceList?.values.orEmpty()
        .sortedBy { it.deviceId }
    var devices by remember(space.id()) { mutableStateOf(connected()) }
    var showUsb by remember { mutableStateOf(false) }
    val choose = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            context.startActivity(Intent(context, OpenFileActivity::class.java)
                .setAction(Intent.ACTION_VIEW).setData(uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }
    }
    DisposableEffect(context, space.id()) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                devices = connected()
                runCatching { space.refreshHostDiscovery() }.onFailure {
                    android.util.Log.w("ASL", "Could not refresh the Android device inventory", it)
                }
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        devices = connected()
        onDispose { context.unregisterReceiver(receiver) }
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column {
            AssociationRow("USB 外设", if (devices.isEmpty()) "未连接" else "${devices.size} 台",
                subtitle = "通过 USB 主机模式查看已连接的手机和外设。") {
                showUsb = !showUsb
                devices = connected()
                runCatching { space.refreshHostDiscovery() }.onFailure {
                    android.util.Log.w("ASL", "Could not refresh the Android device inventory", it)
                }
            }
            if (showUsb) devices.forEach { device ->
                val id = String.format(Locale.ROOT, "%04x:%04x", device.vendorId, device.productId)
                SettingsInfoRow(device.productName ?: "USB 设备", id)
            }
            AssociationRow("从外部存储导入文件", "›",
                subtitle = "选择 Android 文件选择器中可见的 USB 存储或其他位置。") {
                choose.launch(arrayOf("*/*"))
            }
        }
    }
}

@Composable
internal fun SettingsInfoRow(title: String, detail: String) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(title, modifier = Modifier.weight(1f))
        Text(detail, color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.65f))
    }
}
