package dev.asl.ng

import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme

@Composable
internal fun DeviceTerminalScreen(status: String, grant: String, enabled: Boolean, view: View?, change: () -> Unit) {
    val colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
    MiuixTheme(colors) {
        Column(Modifier.fillMaxSize().background(colors.surface).safeDrawingPadding().imePadding()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(status)
                Button(onClick = change, enabled = enabled) { Text(grant) }
            }
            if (view != null) AndroidView(factory = { view }, modifier = Modifier.weight(1f).fillMaxWidth())
        }
    }
}
