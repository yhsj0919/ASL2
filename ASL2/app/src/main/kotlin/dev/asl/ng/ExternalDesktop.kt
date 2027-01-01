package dev.asl.ng

import android.app.Activity
import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.view.Display
import dev.asl.ng.runtime.GuestOutput
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.extra.SuperDropdown

internal object ExternalDesktop {
    private const val MODE = "desktop-external"
    private const val SIZE = "external-edge"
    private const val DPI = "external-dpi"
    private const val RATE = "external-rate"
    fun enabled(c: Context) = FusionDisplay.readValue(c, MODE) == 1
    fun dual(c: Context) = FusionDisplay.readValue(c, MODE) == 2
    fun manager(c: Context) = requireNotNull(c.getSystemService(DisplayManager::class.java))

    // 显示编号会在热插拔后重用。每次都重新查询，排除私有录屏和无任务权限的输出。
    fun target(c: Activity, request: Intent): Display? =
        manager(c).getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).firstOrNull {
            it.displayId != Display.DEFAULT_DISPLAY && it.isValid && it.state != Display.STATE_OFF &&
                it.flags and Display.FLAG_PRIVATE == 0 &&
                c.getSystemService(ActivityManager::class.java)!!.isActivityStartAllowedOnDisplay(c, it.displayId, request)
        }

    fun launch(c: Activity, request: Intent, screen: Display? = if (enabled(c)) target(c, request) else null) {
        request.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val id = screen?.displayId ?: Display.DEFAULT_DISPLAY
        try {
            c.startActivity(request, ActivityOptions.makeBasic().setLaunchDisplayId(id).toBundle())
        } catch (failure: RuntimeException) {
            if (screen == null || failure !is SecurityException && failure !is IllegalArgumentException) throw failure
            Toast.makeText(c, "外屏不可用，返回内屏", Toast.LENGTH_SHORT).show()
            c.startActivity(request)
        }
    }

    fun panelMode(c: Context, display: Display): GuestOutput.Mode {
        // 每次换屏使用目标 Display 当前的密度和旋转尺寸，不读取内屏的 Resources。
        val metrics = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)
        return GuestOutput.mode(metrics.widthPixels, metrics.heightPixels, metrics.densityDpi,
            display.refreshRate, FusionDisplay.readValue(c, SIZE), FusionDisplay.readValue(c, DPI))
    }

    fun geometry(c: Context): FusionDisplay {
        val bounds = c.getSystemService(android.view.WindowManager::class.java)!!.maximumWindowMetrics.bounds
        val native = maxOf(bounds.width(), bounds.height()).coerceAtLeast(1)
        val edge = GuestOutput.renderEdge(FusionDisplay.readValue(c, SIZE), native)
        val dpi = FusionDisplay.readValue(c, DPI).takeIf { it in 96..384 }
            ?: (c.resources.displayMetrics.densityDpi * 96 / 160).coerceIn(96, 384)
        return FusionDisplay(edge, native, dpi)
    }

    fun applyRate(c: Activity) {
        val panel = c.display ?: return
        val rate = if (panel.displayId == 0) 0 else FusionDisplay.readValue(c, RATE)
        val preferred = GuestOutput.preferredMode(panel, rate)
        val params = c.window.attributes
        if (params.preferredDisplayModeId != preferred) {
            params.preferredDisplayModeId = preferred
            c.window.attributes = params
        }
    }

    @Composable
    fun Settings(c: Activity, modifier: Modifier) {
        var revision by remember { mutableIntStateOf(0) }
        DisposableEffect(c) {
            val listener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(id: Int) { revision++ }
                override fun onDisplayRemoved(id: Int) { revision++ }
                override fun onDisplayChanged(id: Int) { revision++ }
            }
            manager(c).registerDisplayListener(listener, null)
            onDispose { manager(c).unregisterDisplayListener(listener) }
        }
        val panel = remember(revision, c) { target(c, Intent(c, KdeDesktopActivity::class.java)) }
        Column(modifier.verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(panel?.let { "${it.name} · ${it.mode.physicalWidth} × ${it.mode.physicalHeight} · ${it.refreshRate} Hz" }
                ?: "未检测到可独立显示的外屏")
            Choice(c, MODE, "桌面输出", listOf(0, 1, 2), listOf("内屏 / 系统镜像", "扩展 · 外屏桌面", "双屏 · 同一 KDE（实验性）"))
            Text("选择双屏后新开 KDE，可随时接入外屏向右扩展，拔线后窗口自动回到内屏。")
            Text("扩展模式下，从看板打开桌面，内屏可继续使用安卓。无外屏时使用内屏。镜像由安卓系统控制。")
            Choice(c, SIZE, "外屏渲染长边", listOf(0,1280,1920,2560,3840),
                listOf("原生","1280 px","1920 px","2560 px","3840 px"))
            Choice(c, DPI, "外屏 DPI", listOf(0,96,120,144,168,192,240,288))
            Choice(c, RATE, "首选刷新率", listOf(0,50,60,75,90,100,120,144,165), suffix = " Hz")
            Text("双屏模式下，重新接入时按外屏规格和以上设置配置。选择原生分辨率和自动 DPI 可跟随不同显示器。刷新率以系统实际支持为准。")
        }
    }

    @Composable
    private fun Choice(c: Activity, key: String, title: String, values: List<Int>,
                       labels: List<String>? = null, suffix: String = "") {
        var value by remember(key) { mutableIntStateOf(FusionDisplay.readValue(c, key)) }
        Card(Modifier.fillMaxWidth()) {
            SuperDropdown(title = title, items = labels ?: values.map { if (it == 0) "自动" else "$it$suffix" },
                showValue = true, selectedIndex = values.indexOf(value).coerceAtLeast(0),
                onSelectedIndexChange = { i -> FusionDisplay.save(c, false) {
                    FusionDisplay.writeValue(c, key, values[i])
                    value = values[i]
                } })
        }
    }
}
