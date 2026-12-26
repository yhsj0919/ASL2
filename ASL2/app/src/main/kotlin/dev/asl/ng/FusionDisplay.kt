package dev.asl.ng

import android.app.Activity
import android.content.Context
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

    fun newSurface(context: Context): SurfaceView {
        if (edge == nativeEdge) return SurfaceView(context)
        return object : SurfaceView(context) {
            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                if (w > 0 && h > 0) {
                    val longer = maxOf(w, h)
                    val target = (longer * edge.toFloat() / nativeEdge).roundToInt().coerceAtLeast(1)
                    val shorter = (minOf(w, h) * target.toFloat() / longer).roundToInt().coerceAtLeast(1)
                    if (w >= h) holder.setFixedSize(target, shorter) else holder.setFixedSize(shorter, target)
                }
                super.onSizeChanged(w, h, oldw, oldh)
            }
        }
    }

    companion object {
        private const val BASE_DPI = 96
        private const val RESOLUTION = "render-resolution"
        private const val SCALE = "window-scale-percent"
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

        fun settings(context: Activity, show: (SpaceDialog) -> Unit): SpaceDialog {
            val selectScale = HomeAction("Linux 界面缩放", Runnable {
                val current = read(context)
                val selected = readValue(context, SCALE).takeIf { it in scales } ?: 0
                val automatic = (100f * automaticDpi(context, current.edge, current.nativeEdge) / BASE_DPI).roundToInt()
                show(SpaceDialog("Linux 界面缩放", actions = scales.map { value ->
                    option(if (value == 0) "自动 · $automatic%" else "$value%", selected == value) {
                        save(context) { writeValue(context, SCALE, value) }
                    }
                }))
            })
            val selectResolution = HomeAction("渲染分辨率", Runnable {
                val bounds = context.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
                val current = read(context)
                show(SpaceDialog("渲染分辨率", actions = edges(current.nativeEdge).map { target ->
                    val scale = target.toFloat() / current.nativeEdge
                    val label = "${(bounds.width() * scale).roundToInt()} × ${(bounds.height() * scale).roundToInt()}" +
                        if (target == current.nativeEdge) " · 原生（推荐）" else " · ${(scale * 100).roundToInt()}%"
                    option(label, current.edge == target) {
                        save(context) { writeValue(context, RESOLUTION, if (target == current.nativeEdge) 0 else target) }
                    }
                }))
            })
            val closeButton = HomeAction("自动补充关闭按钮", Runnable {
                val enabled = FusionChrome.closeEnabled(context)
                show(SpaceDialog("自动补充关闭按钮", actions = listOf(true, false).map { value ->
                    option(if (value) "开启" else "关闭", enabled == value) {
                        save(context, notify = false) { FusionChrome.setCloseEnabled(context, value) }
                    }
                }))
            })
            return SpaceDialog("显示设置", actions = listOf(selectScale, selectResolution, closeButton))
        }

        private fun option(label: String, selected: Boolean, change: () -> Unit) =
            HomeAction(if (selected) "$label · 已选" else label, Runnable(change))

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

        private fun readValue(context: Context, name: String): Int = try {
            file(context, name).readFully().toString(Charsets.US_ASCII).toIntOrNull() ?: 0
        } catch (_: IOException) { 0 }

        private fun writeValue(context: Context, name: String, value: Int) {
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

        private fun save(context: Context, notify: Boolean = true, change: () -> Unit) {
            try {
                change()
                if (notify) Toast.makeText(context, "重新打开融合应用后生效", Toast.LENGTH_SHORT).show()
            } catch (_: IOException) {
                Toast.makeText(context, "保存显示设置失败", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
