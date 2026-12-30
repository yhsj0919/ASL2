package dev.asl.ng

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.TextView
import com.droiddeck.launcher.wayland.WaylandCompositor
import dev.asl.ng.runtime.GuestPerformance
import java.util.Locale
import kotlin.math.roundToInt

/** 只在自己的窗口绘制。保留客体 Surface 的尺寸、输入坐标和直出路径，不申请悬浮窗权限。 */
internal class PerformanceOverlay(
    private val host: FrameLayout,
    private val canCountFrames: () -> Boolean
) {
    private val density = host.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).roundToInt()
    private val info = TextView(host.context).apply {
        setTextColor(0xffeff6ff.toInt())
        typeface = Typeface.MONOSPACE
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setPadding(dp(10), dp(7), dp(10), dp(7))
        includeFontPadding = false
        setLineSpacing(dp(2).toFloat(), 1f)
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.END
        background = GradientDrawable().apply {
            setColor(0xe51a202b.toInt())
            cornerRadius = dp(12).toFloat()
            setStroke(dp(1), 0x33ffffff)
        }
        elevation = dp(4).toFloat()
        text = "FPS —   CPU —"
        isFocusable = false
    }
    private var sampler: HandlerThread? = null
    @Volatile private var compact = false
    private var firstLine = info.text.toString()
    private var details = ""
    private var anchorX = 0f
    private var anchorY = 0.10f
    private var dragging = false
    private val slop = ViewConfiguration.get(host.context).scaledTouchSlop
    private val layout = android.view.View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> position() }

    init {
        host.addView(info, FrameLayout.LayoutParams(-2, -2))
        info.addOnLayoutChangeListener(layout)
        host.addOnLayoutChangeListener(layout)
        info.setOnClickListener {
            compact = !compact
            render()
        }
        enableDrag()
    }

    private fun roomX() = (host.width - host.paddingLeft - host.paddingRight - info.width - dp(16)).coerceAtLeast(0)
    private fun roomY() = (host.height - host.paddingTop - host.paddingBottom - info.height - dp(16)).coerceAtLeast(0)
    private fun position() {
        val max = host.width - host.paddingLeft - host.paddingRight - dp(16)
        if (max > 0 && info.maxWidth != max) info.maxWidth = max
        // SurfaceView 会把宿主窗口的透明区域交给系统合成。仅修改 translation
        // 会留下旧的可见区域，拖出原位置时面板被裁掉。同步布局和透明区域。
        val params = info.layoutParams as FrameLayout.LayoutParams
        val x = dp(8) + (roomX() * anchorX).roundToInt()
        val y = dp(8) + (roomY() * anchorY).roundToInt()
        if (params.leftMargin != x || params.topMargin != y) {
            params.leftMargin = x
            params.topMargin = y
            info.layoutParams = params
            host.requestTransparentRegion(info)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun enableDrag() {
        var downX = 0f
        var downY = 0f
        var startX = 0f
        var startY = 0f
        info.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragging = false
                    downX = event.rawX
                    downY = event.rawY
                    startX = anchorX * roomX()
                    startY = anchorY * roomY()
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!dragging && dx * dx + dy * dy > slop * slop) {
                        dragging = true
                        // 拖动时只平移整块面板，避免采样刷新改变文字宽度和阴影边界。
                        info.setLayerType(android.view.View.LAYER_TYPE_HARDWARE, null)
                    }
                    if (dragging) {
                        anchorX = ((startX + dx) / roomX().coerceAtLeast(1)).coerceIn(0f, 1f)
                        anchorY = ((startY + dy) / roomY().coerceAtLeast(1)).coerceIn(0f, 1f)
                        position()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        dragging = false
                        info.setLayerType(android.view.View.LAYER_TYPE_NONE, null)
                        render()
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) info.performClick()
                }
            }
            true
        }
    }

    private fun render() {
        if (dragging) return
        val text = if (compact) firstLine else firstLine + details
        if (text != info.text) info.text = text
        val description = text + if (compact) "，点按展开" else "，点按收起"
        if (description != info.contentDescription) info.contentDescription = description
    }

    fun start() {
        if (sampler != null) return
        val thread = HandlerThread("NG-Performance", android.os.Process.THREAD_PRIORITY_BACKGROUND)
        sampler = thread
        thread.start()
        val worker = Handler(thread.looper)
        val memory = ActivityManager.MemoryInfo()
        val manager = host.context.getSystemService(ActivityManager::class.java)
        val previous = FloatArray(1)
        var lastTime = 0L
        var lastFrames = -1L
        // 屏幕熄灭或应用切到后台时丢弃整个采样周期，避免重连后出现虚假的低帧率。
        val meter = GuestPerformance()
        worker.post(object : Runnable {
            override fun run() {
                val expanded = !compact
                val reading = meter.sample(expanded)
                if (expanded) {
                    try {
                        manager?.getMemoryInfo(memory)
                    } catch (_: RuntimeException) {
                        memory.availMem = 0
                    }
                }
                val pss = if (reading.pssBytes() < 0) "—" else "${reading.pssBytes() / 1048576} MiB"
                val free = if (!expanded || memory.availMem <= 0) "—" else String.format(Locale.ROOT, "%.1f GiB", memory.availMem / 1073741824.0)
                val cpu = if (reading.cpuPercent() < 0) "—" else "${reading.cpuPercent().roundToInt()}%"
                // 图形内存由系统汇总。收起时或已有 GPU 百分比时避免不必要的进程内存查询。
                val graphics = if (expanded && reading.gpuPercent() < 0)
                    meter.compositorGraphicsBytes(manager) else -1L
                val gpu = when {
                    reading.gpuPercent() >= 0 -> "${reading.gpuPercent()}%"
                    graphics > 0 -> "合成图形 ${graphics / 1048576} MiB"
                    else -> "占用未知"
                }
                info.post {
                    if (sampler !== thread) return@post
                    val frames = if (canCountFrames()) WaylandCompositor.nativeHudFrameTimes(previous) else -1
                    val now = SystemClock.elapsedRealtimeNanos()
                    val fps = if (frames > 0 && lastFrames >= 0 && frames >= lastFrames && now > lastTime)
                        ((frames - lastFrames) * 1e9 / (now - lastTime)).roundToInt().toString() else "—"
                    lastFrames = frames
                    lastTime = now
                    val model = WaylandCompositor.compositorGpu?.substringBefore(" MC")?.take(18)?.plus(" ") ?: ""
                    firstLine = "FPS $fps   CPU $cpu"
                    details = if (expanded) "\nGPU $model$gpu\nPSS $pss  可用 $free" else ""
                    render()
                    // 前一帧采样已经显示才继续，主线程繁忙时也不会积压刷新任务。
                    worker.postDelayed(this, 1000)
                }
            }
        })
    }

    fun stop() {
        sampler?.quit()
        sampler = null
    }

    fun remove() {
        stop()
        host.removeOnLayoutChangeListener(layout)
        info.removeOnLayoutChangeListener(layout)
        host.removeView(info)
    }
}
