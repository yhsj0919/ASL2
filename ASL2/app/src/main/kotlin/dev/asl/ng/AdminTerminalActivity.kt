package dev.asl.ng

import android.os.Bundle
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.asl.ng.runtime.GuestExecution
import dev.asl.ng.runtime.LinuxSpace
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme

class AdminTerminalActivity : ComponentActivity() {
    private val notice = BackgroundTask("终端")
    private var displayStarted = false
    private var terminal: UbuntuTerminal? = null
    private val terminalView = mutableStateOf<View?>(null)
    private val status = mutableStateOf("root 管理终端")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
            MiuixTheme(colors) {
                Column(Modifier.fillMaxSize().background(colors.surface).safeDrawingPadding().imePadding()) {
                    Text(status.value, Modifier.padding(12.dp))
                    terminalView.value?.let { view ->
                        AndroidView(
                            factory = { view },
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            update = { if (!it.hasFocus()) it.requestFocus() },
                        )
                    }
                }
            }
        }
        Thread(::startTerminal, "ng-admin-terminal").start()
    }

    private fun startTerminal() {
        try {
            val distro = intent.getStringExtra("distribution")
            val space = if (distro != null && distro != "ubuntu") LinuxSpace.distribution(this, distro)
                else LinuxSpace(this, intent.getIntExtra("space", 1))
            space.prepare()
            val launch = GuestExecution.prepare(this, space.launch())
            runOnUiThread {
                if (isDestroyed || isFinishing) {
                    launch.discard()
                } else {
                    terminal = UbuntuTerminal(this, launch) {
                        notice.set(this, false)
                        finish()
                    }.also {
                        it.attach(this) {}
                        terminalView.value = it.view
                    }
                    // 准备用户环境时可能已按下 Home，不能只依赖 onStop。
                    notice.set(this, !displayStarted)
                }
            }
        } catch (failure: Exception) {
            runOnUiThread { status.value = "管理终端启动失败 · ${failure.message}" }
        }
    }

    override fun onStart() {
        super.onStart()
        displayStarted = true
        notice.set(this, false)
    }

    override fun onStop() {
        displayStarted = false
        notice.set(this, terminal != null && !isFinishing)
        super.onStop()
    }

    override fun onDestroy() {
        notice.set(this, false)
        terminal?.close()
        super.onDestroy()
    }
}
