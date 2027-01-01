package dev.asl.ng

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxWidth
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.extra.SuperDropdown
import top.yukonga.miuix.kmp.extra.SuperSwitch
import android.content.Context
import android.graphics.PixelFormat
import android.util.AtomicFile
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.Toast
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

internal class FusionDisplay(private val edge: Int, private val nativeEdge: Int, private val dpi: Int) {
    fun dpi() = dpi
    fun viewPixels(pixels: Int) = (pixels.toFloat() * nativeEdge / edge).roundToInt()

    // Match the compositor buffer to the same render scale as the guest DPI.
    // A hidden X11 scene has a tiny placeholder view, so use its pane's size.
    fun sizeOutput(view: SurfaceView, width: Int, height: Int, margin: Int = 0) {
        if (width <= 0 || height <= 0) return
        val longer = maxOf(width, height)
        val target = (longer * edge.toFloat() / nativeEdge).roundToInt().coerceAtLeast(1)
        val shorter = (minOf(width, height) * target.toFloat() / longer).roundToInt().coerceAtLeast(1)
        if (width >= height) view.holder.setFixedSize(target + 2 * margin, shorter + 2 * margin)
        else view.holder.setFixedSize(shorter + 2 * margin, target + 2 * margin)
    }

    fun newSurface(context: Context, margin: Int = 0, output: (() -> FusionDisplay)? = null): SurfaceView {
        val inset = viewPixels(margin)
        val surface = if (edge == nativeEdge && output == null) SurfaceView(context) else object : SurfaceView(context) {
            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                // 单独换算内容，避免分屏或降分辨率时把取整误差带回客体。
                val profile = output?.invoke() ?: this@FusionDisplay
                if (profile.edge == profile.nativeEdge) holder.setSizeFromLayout()
                else profile.sizeOutput(this, w - 2 * inset, h - 2 * inset, margin)
                super.onSizeChanged(w, h, oldw, oldh)
            }
        }
        if (margin > 0) surface.holder.setFormat(PixelFormat.TRANSLUCENT)
        return surface
    }

    companion object {
        private const val BASE_DPI = 96
        private const val RESOLUTION = "render-resolution"
        private const val SCALE = "window-scale-percent"
        private const val STATUS_BAR = "fusion-status-bar"
        private const val MONITOR = "fusion-performance-monitor"
        fun showPerformance(context: Context) = readValue(context, MONITOR) == 1
        fun showStatusBar(context: Context) = readValue(context, STATUS_BAR) == 1
        private val scales = listOf(0, 100, 120, 125, 150, 175, 200, 225, 250, 275, 300, 350, 400, 450, 500)

        @JvmStatic
        fun read(context: Context): FusionDisplay {
            val bounds = context.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            val nativeEdge = maxOf(bounds.width(), bounds.height())
            val edge = readValue(context, RESOLUTION).takeIf { it in edges(nativeEdge) } ?: nativeEdge
            val percent = readValue(context, SCALE)
            val dpi = if (percent in 100..500) (BASE_DPI * percent / 100f).roundToInt()
                else automaticDpi(context, edge, nativeEdge)
            return FusionDisplay(edge, nativeEdge, dpi)
        }

        @Composable
        fun WindowSettings(context: android.app.Activity, hasApps: Boolean, onAppButtons: () -> Unit) {
            val bounds = remember(LocalConfiguration.current) {
                context.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            }
            val native = maxOf(bounds.width(), bounds.height())
            val choices = edges(native)
            var edge by remember(native) { mutableIntStateOf(read(context).edge) }
            var percent by remember { mutableIntStateOf(readValue(context, SCALE)) }
            var close by remember { mutableStateOf(FusionChrome.closeEnabled(context)) }
            var statusBar by remember { mutableStateOf(showStatusBar(context)) }
            var monitor by remember { mutableStateOf(showPerformance(context)) }
            val automatic = (100f * automaticDpi(context, edge, native) / BASE_DPI).roundToInt()
            Card(Modifier.fillMaxWidth()) {
                SuperSwitch(title = "自动补充右上角按钮", summary = "为使用系统窗口装饰的应用显示最小化和关闭按钮。",
                    checked = close, onCheckedChange = {
                        FusionChrome.setCloseEnabled(context, it)
                        close = FusionChrome.closeEnabled(context)
                    })
            }
            if (hasApps) Card(Modifier.fillMaxWidth()) {
                AssociationRow("按应用设置右上角按钮", "›") { onAppButtons() }
            }
            Card(Modifier.fillMaxWidth()) {
                SuperSwitch(title = "显示安卓状态栏", summary = "仅在融合应用中显示，桌面模式仍然全屏。",
                    checked = statusBar, onCheckedChange = { show -> save(context, notify = false) {
                        writeValue(context, STATUS_BAR, if (show) 1 else 0)
                        statusBar = show
                    } })
            }
            Card(Modifier.fillMaxWidth()) {
                SuperSwitch(title = "性能监视框", summary = "显示合成帧率、CPU（单核 100%）和分摊内存（PSS）。GPU 负载不可用时显示合成图形内存。拖动摘要移位，点按收起。点「进程」查看当前宿主进程树，点 CPU 或 PSS 按降序排列。",
                    checked = monitor, onCheckedChange = { show -> save(context, notify = false) {
                        writeValue(context, MONITOR, if (show) 1 else 0)
                        monitor = show
                    } })
            }
            Card(Modifier.fillMaxWidth()) {
                SuperDropdown(title = "Linux 界面缩放", summary = "自动跟随渲染分辨率，手动保持所选比例",
                    items = scales.map { if (it == 0) "自动 · $automatic%" else "$it%" },
                    selectedIndex = scales.indexOf(percent).coerceAtLeast(0), showValue = true,
                    onSelectedIndexChange = { i -> save(context) {
                        writeValue(context, SCALE, scales[i])
                        percent = scales[i]
                    } })
            }
            Card(Modifier.fillMaxWidth()) {
                SuperDropdown(title = "渲染分辨率", summary = "保持窗口宽高比，降低分辨率会降低画面清晰度",
                    items = choices.map {
                        val ratio = it.toFloat() / native
                        val label = if (it == native) "原生（推荐）" else "${(100 * ratio).roundToInt()}%"
                        "${(bounds.width() * ratio).roundToInt()} × ${(bounds.height() * ratio).roundToInt()} · $label"
                    }, selectedIndex = choices.indexOf(edge), showValue = true,
                    onSelectedIndexChange = { i -> save(context) {
                        writeValue(context, RESOLUTION, if (choices[i] == native) 0 else choices[i])
                        edge = choices[i]
                    } })
            }
        }

        private fun automaticDpi(context: Context, edge: Int, nativeEdge: Int): Int {
            val nativeDpi = (context.resources.displayMetrics.densityDpi * BASE_DPI + 80) / 160
            return (nativeDpi * edge.toFloat() / nativeEdge).roundToInt().coerceAtLeast(1)
        }

        private fun edges(nativeEdge: Int): List<Int> = buildList {
            add(nativeEdge)
            if (nativeEdge > 800) {
                for (percent in 90 downTo 10 step 10) {
                    val target = (nativeEdge * percent / 100f).roundToInt()
                    if (target - 800 < nativeEdge * 0.05f) break
                    add(target)
                }
                if (nativeEdge - 800 >= nativeEdge * 0.05f) add(800)
            }
        }

        private fun file(context: Context, name: String) = AtomicFile(File(context.filesDir, name))

        internal fun readValue(context: Context, name: String): Int = try {
            file(context, name).readFully().toString(Charsets.US_ASCII).toIntOrNull() ?: 0
        } catch (_: IOException) { 0 }

        internal fun writeValue(context: Context, name: String, value: Int) {
            val file = file(context, name)
            val stream = file.startWrite()
            try {
                stream.write(value.toString().toByteArray(Charsets.US_ASCII))
                file.finishWrite(stream)
            } catch (error: IOException) {
                file.failWrite(stream)
                throw error
            }
        }

        internal fun save(context: Context, notify: Boolean = true, change: () -> Unit) {
            try {
                change()
                if (notify) Toast.makeText(context, "重新打开融合应用后生效", Toast.LENGTH_SHORT).show()
            } catch (_: IOException) {
                Toast.makeText(context, "保存显示设置失败", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
