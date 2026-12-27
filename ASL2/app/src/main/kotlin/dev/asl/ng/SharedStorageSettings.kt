package dev.asl.ng

import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.*
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import top.yukonga.miuix.kmp.basic.Card

@Composable
internal fun SharedStorageSettings() {
    val context = LocalContext.current
    var granted by remember { mutableStateOf(Environment.isExternalStorageManager()) }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        granted = Environment.isExternalStorageManager()
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        AssociationRow(
            title = "全部共享存储",
            detail = if (granted) "已授权  ›" else "未授权  ›",
            subtitle = if (granted) "Linux 空间可通过 /mnt/android 读写 Android 共享文件。"
                else "授权后，Linux 空间可通过 /mnt/android 读写 Android 共享文件。",
        ) {
            settings.launch(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.fromParts("package", context.packageName, null)))
        }
    }
}

@Composable
internal fun AssociationRow(title: String, detail: String = "", selected: Boolean = false, subtitle: String? = null, leading: (@Composable () -> Unit)? = null, enabled: Boolean = true, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).heightIn(min = 52.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        leading?.invoke()
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, color = when {
                !enabled -> MiuixTheme.colorScheme.onSurface.copy(alpha = .38f)
                selected -> Color(0xFF3280F5)
                else -> MiuixTheme.colorScheme.onSurface
            })
            if (subtitle != null) Text(
                subtitle,
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.65f),
            )
        }
        if (detail.isNotEmpty()) Text(detail, color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.65f))
    }
}
