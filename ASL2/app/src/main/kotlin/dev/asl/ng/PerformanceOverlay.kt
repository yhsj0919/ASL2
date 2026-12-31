package dev.asl.ng

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.graphics.Region
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.LinearLayout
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
    private enum class Mode { COMPACT, SUMMARY, PROCESSES }
    @Volatile private var mode = Mode.SUMMARY
    private val info = TextView(host.context).apply {
        setTextColor(0xffeff6ff.toInt())
        typeface = Typeface.MONOSPACE
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setPadding(dp(10), dp(7), dp(10), dp(7))
        includeFontPadding = false
        setLineSpacing(dp(2).toFloat(), 1f)
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.END
        text = "FPS —   CPU —"
        isFocusable = false
    }
    private val processButton = TextView(host.context).apply {
        text = "进程"
        setTextColor(0xff90ccff.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setPadding(dp(10), 0, dp(10), 0)
        gravity = Gravity.CENTER
        minHeight = dp(40)
        minWidth = dp(50)
        isFocusable = false
    }
    private var dragging = false
    private val panel = object : LinearLayout(host.context) {
        private val location = IntArray(2)

        override fun gatherTransparentRegion(region: Region?): Boolean {
            if (!dragging || region == null) return super.gatherTransparentRegion(region)
            // SurfaceView 会把客体画面标成透明区。只平移面板时系统仍会按旧位置
            // 裁剪，出现网格状缺块。拖动期间一次性留出宿主内的移动范围，
            // 只改变透明区提示，不改 Surface 的尺寸、像素或输入坐标。
            host.getLocationInWindow(location)
            region.op(location[0], location[1], location[0] + host.width,
                location[1] + host.height, Region.Op.DIFFERENCE)
            return false
        }
    }.apply {
        orientation = LinearLayout.VERTICAL
        descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        isFocusable = false
        isClickable = true
        background = GradientDrawable().apply {
            setColor(0xe51a202b.toInt())
            cornerRadius = dp(12).toFloat()
            setStroke(dp(1), 0x33ffffff)
        }
        elevation = dp(4).toFloat()
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(info, LinearLayout.LayoutParams(-2, -2, 1f))
            addView(processButton, LinearLayout.LayoutParams(-2, -2))
        }, LinearLayout.LayoutParams(-1, -2))
    }
    private var processes: PerformanceProcesses? = null
    private var sampler: HandlerThread? = null
    private var firstLine = info.text.toString()
    private var details = ""
    private var anchorX = 0f
    private var anchorY = 0.10f
    private var frameQueued = false
    private val dragFrame = Runnable {
        frameQueued = false
        if (dragging) movePanel()
    }
    private val slop = ViewConfiguration.get(host.context).scaledTouchSlop
    private val layout = android.view.View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> position() }

    init {
        host.addView(panel, FrameLayout.LayoutParams(-2, -2))
        panel.addOnLayoutChangeListener(layout)
        host.addOnLayoutChangeListener(layout)
        info.setOnClickListener {
            switchTo(if (mode == Mode.COMPACT) Mode.SUMMARY else Mode.COMPACT)
        }
        processButton.setOnClickListener {
            switchTo(if (mode == Mode.PROCESSES) Mode.SUMMARY else Mode.PROCESSES)
        }
        enableDrag()
        render()
    }

    private fun switchTo(next: Mode) {
        mode = next
        processButton.visibility = if (next == Mode.COMPACT) View.GONE else View.VISIBLE
        processButton.text = if (next == Mode.PROCESSES) "收起" else "进程"
        if (next == Mode.PROCESSES) {
            processes = PerformanceProcesses(host.context).also {
                panel.addView(it, LinearLayout.LayoutParams(-1, 0, 1f))
            }
        } else {
            processes?.let { panel.removeView(it) }
            processes = null
        }
        position()
        render()
        host.requestTransparentRegion(panel)
    }

    private fun availableWidth() = host.width - host.paddingLeft - host.paddingRight - dp(16)
    private fun availableHeight() = host.height - host.paddingTop - host.paddingBottom - dp(16)
    private fun roomX() = (availableWidth() - panel.width).coerceAtLeast(0)
    private fun roomY() = (availableHeight() - panel.height).coerceAtLeast(0)
    private fun marginX() = dp(8) + (roomX() * anchorX).roundToInt()
    private fun marginY() = dp(8) + (roomY() * anchorY).roundToInt()

    private fun movePanel() {
        panel.x = (host.paddingLeft + marginX()).toFloat()
        panel.y = (host.paddingTop + marginY()).toFloat()
    }

    private fun position() {
        val wide = availableWidth()
        val tall = availableHeight()
        if (wide <= 0 || tall <= 0) return
        if (dragging) {
            movePanel()
            return
        }
        val open = mode == Mode.PROCESSES
        val width = if (open) minOf(dp(500), wide) else -2
        val height = if (open) minOf(dp(400), tall) else -2
        val maxLines = if (open && tall < dp(216)) 1 else 3
        if (info.maxLines != maxLines) info.maxLines = maxLines
        if (info.maxWidth != wide) info.maxWidth = wide
        val params = panel.layoutParams as FrameLayout.LayoutParams
        val x = marginX()
        val y = marginY()
        if (params.leftMargin != x || params.topMargin != y || params.width != width || params.height != height) {
            params.leftMargin = x
            params.topMargin = y
            params.width = width
            params.height = height
            panel.layoutParams = params
            host.requestTransparentRegion(panel)
        }
    }

    private fun finishDrag() {
        if (!dragging) return
        dragging = false
        if (frameQueued) panel.removeCallbacks(dragFrame)
        frameQueued = false
        panel.translationX = 0f
        panel.translationY = 0f
        panel.setLayerType(View.LAYER_TYPE_NONE, null)
        position()
        // 即使拖回原点、边距没变，也要恢复精确的透明区。
        host.requestTransparentRegion(panel)
        render()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun enableDrag() {
        var downX = 0f
        var downY = 0f
        var startX = 0f
        var startY = 0f
        fun updateAnchor(dx: Float, dy: Float) {
            anchorX = ((startX + dx) / roomX().coerceAtLeast(1)).coerceIn(0f, 1f)
            anchorY = ((startY + dy) / roomY().coerceAtLeast(1)).coerceIn(0f, 1f)
        }
        info.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    finishDrag()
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
                        panel.setLayerType(View.LAYER_TYPE_HARDWARE, null)
                        host.requestTransparentRegion(panel)
                    }
                    if (dragging) {
                        updateAnchor(dx, dy)
                        // 每个 MOVE 写边距、重算透明区会让宿主反复布局和整窗重绘。
                        // 同一帧只提交最后的坐标，松手时再把锚点写回布局。
                        if (!frameQueued) {
                            frameQueued = true
                            panel.postOnAnimation(dragFrame)
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        // 抬手前的最后一个 MOVE 可能被合并。直接落到抬手位置，
                        // CANCEL 则保持最后确认的坐标，避免来回拖动后逐次偏移。
                        if (event.actionMasked == MotionEvent.ACTION_UP)
                            updateAnchor(event.rawX - downX, event.rawY - downY)
                        finishDrag()
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) info.performClick()
                }
            }
            true
        }
    }

    private fun render() {
        if (dragging) return
        val compact = mode == Mode.COMPACT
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
                val current = mode
                val expanded = current != Mode.COMPACT
                // 明细与摘要共用同一轮 /proc 扫描。仅在展开列表时构造行数据。
                val includeProcesses = current == Mode.PROCESSES
                val reading = meter.sample(expanded, includeProcesses)
                val rows = if (includeProcesses) meter.processes() else null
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
                    else -> "—"
                }
                panel.post {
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
                    if (rows != null && !dragging) processes?.submit(rows)
                    // 前一帧采样已经显示才继续，主线程繁忙时也不会积压刷新任务。
                    worker.postDelayed(this, 1000)
                }
            }
        })
    }

    fun stop() {
        finishDrag()
        sampler?.quit()
        sampler = null
    }

    fun remove() {
        stop()
        host.removeOnLayoutChangeListener(layout)
        panel.removeOnLayoutChangeListener(layout)
        host.removeView(panel)
    }
}
