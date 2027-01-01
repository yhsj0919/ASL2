package dev.asl.ng

import android.Manifest
import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.*
import android.system.ErrnoException
import android.system.Os
import android.util.Log
import android.view.*
import android.widget.*
import androidx.activity.addCallback
import com.droiddeck.launcher.wayland.WaylandCompositor as Compositor
import dev.asl.ng.runtime.Fusion
import dev.asl.ng.runtime.GuestExecution
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.X11Input
import java.io.File
import java.io.IOException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

open class FusionActivity : WaylandActivity() {
    private companion object {
        private val guestSlot = ReentrantLock()
        private const val MIB = 1024L * 1024L
        private const val MICROPHONE_PERMISSION = 75
        private const val HOST_PRESENTED = 4 // 同一次 nativeHostFlags 快照中，本轮独立输出已提交。
    }

    class SecondWindow : FusionActivity()

    private lateinit var stage: FrameLayout
    private lateinit var workspace: LinearLayout
    private lateinit var surface: SurfaceView
    private lateinit var displaySettings: FusionDisplay
    private lateinit var bar: LinearLayout
    private data class BackTarget(val adjacent: Boolean, val id: Long)
    private var pendingBack: BackTarget? = null
    private var backDeadline = 0L
    private var input: FusionInput? = null
    private var x11Input: X11Input? = null
    private var nestedXim: X11Input? = null
    private var ximFocused = false
    private var waylandFocused = false
    private var clipboardQaDistro: String? = null
    private val desktopDistro get() = if (this is KdeDesktopActivity)
        intent.getStringExtra("distribution") ?: "ubuntu" else null
    private val desktopX11 get() = this is KdeDesktopActivity && intent.getBooleanExtra("desktopX11", false)
    override fun nestedOutput() = this is KdeDesktopActivity && !desktopX11
    private var displayOnlyQa = false
    private var compositorSession: File? = null
    private val acceptance get() = packageName == "dev.asl.ng.acceptance"
    private var x11 = false
    private val primaryPane = X11Pane()
    private val x11Window get() = primaryPane.active
    private var x11Scene = false
    private var sceneSince = -1L
    private val x11Windows = linkedMapOf<Long, X11Window>()
    private var serverFrame = false
    private var showStatusBar = false
    private var appButtons = FusionChrome.Buttons.DEFAULT
    private var adjacentButtons = FusionChrome.Buttons.DEFAULT
    private var adjacentDesktopId: String? = null
    private var globalButtons = true
    private var primaryEnded = false
    private var primaryTextFocus = false
    private var tapSerial = 0
    private var editableUntil = 0L
    private var editableHit = false
    @Volatile private var closing = false
    @Volatile private var stopped = false
    @Volatile private var process: GuestExecution.Command? = null
    private var worker: Thread? = null
    private var firstFrameRecorded = false
    private var windowLease: AutoCloseable? = null
    private val windowNotice = BackgroundTask(if (this is KdeDesktopActivity) "桌面" else "融合应用")

    private fun recordFirstFrame(source: String) {
        val requested = intent.getLongExtra("requestedAtNanos", 0)
        if (!acceptance || firstFrameRecorded || requested <= 0) return
        firstFrameRecorded = true
        Log.i("NGFirstFrame", "app=$title source=$source elapsedMs=" +
            (SystemClock.elapsedRealtimeNanos() - requested) / 1_000_000.0)
    }

    private var adjacentPanel: LinearLayout? = null
    private var loadingApps = false
    private var adjacentSurface: SurfaceView? = null
    private var adjacentBootstrap: SurfaceView? = null
    private var adjacentDivider: View? = null
    private var adjacentChannel: Messenger? = null
    private var adjacentConnection: ServiceConnection? = null
    private var adjacentControls: LinearLayout? = null
    private var adjacentOutputs: FrameLayout? = null
    private var adjacentFocused = false
    private var adjacentX11 = false
    private var adjacentTextFocus = false
    private var adjacentServerFrame = false
    private val adjacentPane = X11Pane()
    private val adjacentHost get() = adjacentPane.active
    private var primaryFraction = 0.5f
    private data class AdjacentWindow(val tile: FrameLayout, val controls: LinearLayout,
                                      val view: SurfaceView, val window: X11Pane.Window)
    private val adjacentHosts = linkedMapOf<Long, AdjacentWindow>()

    private var foreground = false
    private var resizeCacheSupported = true
    private var performance: PerformanceOverlay? = null
    private var resizeCacheAllowed: Boolean? = null
    private var trimUntil = 0L
    @Volatile private var audioVisible = false
    @Volatile private var sessionAudio: SpaceAudio? = null
    private var events: SpaceEvents? = null
    private var openTarget: OpenTargetBridge? = null
    private var videoBridge: dev.asl.codec.VideoCodecBridge? = null
    @Volatile private var pulseServer: String? = null
    private var audioSpace: LinuxSpace? = null
    private var audioTrialRunning = false

    override fun onNewIntent(request: Intent) {
        super.onNewIntent(request)
        pendingBack = null
        if (this is KdeDesktopActivity && intent.getStringArrayExtra("args") == null &&
            request.getIntExtra("space", -1) > 0 && request.getStringArrayExtra("args") != null) {
            setIntent(request)
            // Android may restore the desktop task before delivering its launch arguments.
            claimWindow()
            if (running) compositorSession?.let(::connected)
            return
        }
        if (request.getIntExtra("space", -1) != intent.getIntExtra("space", -1) ||
            request.getStringExtra("distribution") != intent.getStringExtra("distribution") ||
            !request.getStringArrayExtra("args").contentEquals(intent.getStringArrayExtra("args"))) {
            toast("此窗口已有应用，可关闭后再打开其他应用")
        } else if (request.getBooleanExtra("closeFromTray", false)) closeApp()
        else if (!primaryEnded) {
            refreshButtons()
            layoutWindow()
        }
    }

    private fun windowSize(id: Long, size: Long, flags: Int) = X11Pane.Window(id,
        displaySettings.viewPixels((size ushr 32).toInt()).coerceAtLeast(1),
        displaySettings.viewPixels(size.toInt()).coerceAtLeast(1), flags)

    private inner class X11Window(val window: X11Pane.Window) : SurfaceHolder.Callback {
        val id = window.id
        val view = displaySettings.newSurface(this@FusionActivity, window.margin)
        private val createdAt = SystemClock.uptimeMillis()
        var awaitingFrame = true
            private set
        private var attachedAt = 0L
        // 有的 X11 客户端先映射启动弹窗，主窗在弹窗退出时才完成最大化重绘。
        private val launchDialog = !window.dialog && x11Windows.values.any {
            it.window.dialog && it.awaitingFrame
        }

        init {
            if (acceptance) Log.i("NGWindow", "host=$id dialog=${window.dialog} frame=${window.serverFrame} size=${window.width}x${window.height}")
            // X11 映射早于独立输出首帧。主窗先让主题背景可见，避免刚创建的黑色
            // SurfaceView 穿透。保留 VISIBLE 和完整布局，合成器仍能拿到 Surface。
            // 透明弹窗沿用自己的阴影及混合方式，不遮住已显示的文档。
            if (!window.dialog) view.alpha = 0f
            // 启动图的透明边缘需要合成到宿主窗口上。主窗尚无可见帧时，
            // media overlay 会把宿主挖空，透明区域只能看到更底层的内容。
            if (window.dialog && window.margin > 0 && !x11OutputShown)
                view.setZOrderOnTop(true)
            else view.setZOrderMediaOverlay(window.dialog)
            view.holder.addCallback(this)
            view.bindPointer(id) { view.alpha != 0f }
            stage.addView(view, stage.indexOfChild(bar))
        }

        fun checkPresentation(flags: Int, now: Long) {
            if (!awaitingFrame || attachedAt == 0L) return
            val submitted = flags and HOST_PRESENTED != 0
            // bit 4 是瞬时值。从后台恢复时可能漏读，沿用合成器弹窗回退的 1.4 秒
            // 上限，仅撤掉遮挡，不把超时记作提交成功。后续缺帧、转屏改尺寸均不重新遮挡。
            if (!submitted && now - attachedAt < 1400L) return
            // 启动时客户端可先用欢迎页的小缓冲提交，最大化后才有完整内容。
            // 给首次 configure 留出交接时间。固定尺寸应用也必须能自行显示。
            if (!window.dialog && now - attachedAt < 550L &&
                (window.width < view.width || window.height < view.height)) {
                if (launchDialog && x11Windows.values.any { it.window.dialog }) return
                val size = Compositor.nativeHostSize(id, false)
                if (displaySettings.viewPixels((size ushr 32).toInt()) < view.width ||
                    displaySettings.viewPixels(size.toInt()) < view.height) {
                    if (now - attachedAt < 220L) return
                }
            }
            awaitingFrame = false
            view.alpha = 1f
            // 同时保持 View 树中的启动图高于延迟出现的“正在打开”文字。
            if (window.dialog && !x11OutputShown && opening != null) view.bringToFront()
            if (acceptance && submitted) {
                Log.i("NGWindow", "host=$id presentedMs=${now - createdAt}")
                recordFirstFrame("x11-presented")
            }
        }

        fun pollNextFrame(now: Long) = awaitingFrame && now - createdAt < 500L

        override fun surfaceCreated(holder: SurfaceHolder) = Unit
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            if (attachedAt == 0L) attachedAt = SystemClock.uptimeMillis()
            Compositor.nativeHostWindow(id, holder.surface, width, height)
        }
        override fun surfaceDestroyed(holder: SurfaceHolder) {
            attachedAt = 0L
            Compositor.nativeHostWindow(id, null, 0, 0)
        }
    }

    // 映射事件可能早于启动图和主窗的 Surface，且二者顺序不固定。
    // lifetime.seen 用于退出判断，不能代替首次可见帧，否则启动图周围会闪黑。
    private var x11OutputShown = false
    private val syncX11Windows = object : Runnable {
        override fun run() {
            if (stopped || !running) return
            val live = Compositor.nativeHostIds()
            val now = SystemClock.uptimeMillis()
            var changed = false
            for (id in live) {
                val flags = Compositor.nativeHostFlags(id)
                val decorations = flags and X11Pane.LAYOUT_FLAGS
                val known = x11Windows[id]
                if (known != null && !known.window.needsNewOutput(decorations)) {
                    known.checkPresentation(flags, now)
                    if (known.window.flags != decorations) {
                        known.window.flags = decorations
                        known.view.setZOrderMediaOverlay(known.window.dialog)
                        changed = true
                    }
                    continue
                }
                val size = Compositor.nativeHostSize(id, false)
                val width = (size ushr 32).toInt()
                val height = size.toInt()
                if (width <= 0 || height <= 0) continue
                // X11 角色可在映射后补发。先交还旧 Surface，再创建透明输出。
                if (known != null) stage.removeView(known.view)
                x11Windows[id] = X11Window(windowSize(id, size, decorations))
                changed = true
            }
            val entries = x11Windows.iterator()
            while (entries.hasNext()) {
                val entry = entries.next()
                if (entry.key in live) continue
                stage.removeView(entry.value.view)
                entries.remove()
                changed = true
            }
            // map 时已有顶层，但独立窗口列表可能在多帧后才发布。只在首次等待，
            // 避免把空场景从 16 像素放大到全屏。无父窗的启动弹窗仍走原场景。
            val standalone = live.isEmpty() && Compositor.nativeHasMappedToplevels()
            if (!standalone) sceneSince = -1L else if (sceneSince < 0) sceneSince = now
            // 冷启动时启动页可能比独立输出早 350ms 以上。只给没有独立输出
            // 的首个场景设置兜底期限，收到真实窗口立即交接，后续重映射不延时。
            val scene = standalone && (x11OutputShown || now - sceneSince >= 750L)
            val x11ScenePending = standalone && !scene
            if (x11Scene != scene) {
                x11Scene = scene
                changed = true
            }
            if (changed) {
                primaryPane.sync(x11Windows.values.map { it.window })
                layoutWindow()
            }
            if (!x11OutputShown && (scene || (x11Windows.values.any { !it.awaitingFrame } &&
                    x11Windows.values.none { !it.window.dialog && it.awaitingFrame }))) {
                x11OutputShown = true
                hideOpening()
            }
            if (x11ScenePending || x11Windows.values.any { it.pollNextFrame(now) }) stage.postOnAnimation(this)
            else stage.postDelayed(this, 60)
        }
    }

    private val checkResizeMemory = object : Runnable {
        override fun run() {
            if (!foreground || !resizeCacheSupported) return
            val manager = getSystemService(ActivityManager::class.java)
            val memory = ActivityManager.MemoryInfo()
            manager?.getMemoryInfo(memory)
            val reserve = maxOf(512 * MIB, memory.threshold + 256 * MIB)
            val testPressure = acceptance && File(filesDir, "qa-resize-memory-pressure").isFile
            allowResizeCache(manager != null && !memory.lowMemory && memory.availMem >= reserve &&
                SystemClock.uptimeMillis() >= trimUntil && !testPressure, memory.availMem / MIB)
            if (foreground && resizeCacheSupported) stage.postDelayed(this, 2000)
        }
    }

    private fun dp(value: Int) = FusionChrome.dp(this, value)
    private fun toast(message: CharSequence?, duration: Int = Toast.LENGTH_SHORT) =
        Toast.makeText(this, message, duration).show()

    private fun showOperations() {
        val adjacent = adjacentFocused
        val target = if (adjacent) adjacentHost else x11Window
        val sync = clipboardEnabled(this)
        // 菜单打开时固定目标。主窗退出后仅剩副窗，不能再通过分屏替换掉它。
        val actions = buildList {
            if (adjacentPanel == null && !primaryEnded && intent.getIntExtra("space", -1) > 0)
                add(HomeAction("分屏打开应用", Runnable(::openAdjacent)))
            input?.let { endpoint ->
                add(HomeAction("打开键盘", Runnable { endpoint.showKeyboard() }))
                add(HomeAction(if (sync) "关闭双向剪贴板" else "开启双向剪贴板",
                    Runnable { endpoint.setClipboardSync(!sync) }))
            }
            add(HomeAction("应用中心", Runnable { startActivity(MainActivity.applicationsIntent(this@FusionActivity)) }))
            add(HomeAction("关闭当前窗口", Runnable { closeWithConfirmation(adjacent, target) }))
            if (sessionAudio != null && pulseServer != null)
                add(HomeAction("麦克风与输入设备", Runnable(::showMicrophoneControls)))
        }
        WindowMenu.show(this, SpaceDialog("窗口操作", actions = actions))
    }

    private fun backgroundWindow() { moveTaskToBack(true) }

    private fun closeWithConfirmation(adjacent: Boolean, id: Long) {
        val channel = adjacentChannel
        val close = Runnable {
            when {
                adjacent && (channel == null || channel !== adjacentChannel ||
                    (adjacentX11 && id != adjacentHost)) -> toast("当前窗口已变化，请重新选择")
                adjacent -> sendAdjacent(FusionAdjacentService.CLOSE_WINDOW, 0, 0, adjacentTarget(id))
                primaryEnded || id != x11Window -> toast("当前窗口已变化，请重新选择")
                id == 0L -> closeApp()
                !Compositor.nativeCloseToplevel(id) -> toast("窗口已关闭或无法响应关闭请求")
            }
        }
        val dialog = if (adjacent) adjacentHosts[id]?.window?.dialog else x11Windows[id]?.window?.dialog
        if (dialog == true) close.run()
        else FusionChrome.confirmClose(this, title, ::backgroundWindow, close)
    }

    private fun positionPrimaryControls(bounds: FrameLayout.LayoutParams, visible: Boolean, dialog: Boolean) {
        FusionChrome.update(this, bar, visible, dialog, ::backgroundWindow,
            null, { closeWithConfirmation(false, x11Window) })
        if (visible) bar.layoutParams = FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.RIGHT).apply {
            topMargin = bounds.topMargin
            rightMargin = maxOf(0, stage.width - bounds.leftMargin - bounds.width)
        }
    }

    override fun createRenderSurface(): SurfaceView {
        // 仅独立验收包可限定当次输出，避免覆盖用户保存的窗口缩放和分辨率。
        displaySettings = if (acceptance && intent.getBooleanExtra("qaBenchmarkOutput", false)) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            // 验收 4K 与 1080p 仅改变交换链像素数。保持同一视口和 DPI，避免双重缩放。
            val pixels = when {
                intent.getBooleanExtra("qaBenchmark800", false) -> 800
                intent.getBooleanExtra("qaBenchmark4k", false) -> 3840
                else -> 1920
            }
            val edge = if (pixels == 800) minOf(bounds.width() / 4, bounds.height() / 3) * 4
                else minOf(bounds.width() / 16, bounds.height() / 9) * 16
            FusionDisplay(pixels, edge.coerceAtLeast(1), 96)
        } else if (this is KdeDesktopActivity && nestedOutput()) {
            // 热插拔后外屏尺寸可能已经改变，不能把上一块屏的比例继续乘到新输出上。
            fun currentOutput() = if ((display?.displayId ?: 0) != 0)
                ExternalDesktop.geometry(this) else FusionDisplay.read(this)
            displaySettings = currentOutput()
            val outputView = displaySettings.newSurface(this) {
                currentOutput().also { displaySettings = it }
            }
            // SurfaceView 首次布局可能先发布面板原生尺寸，KWin 会据此创建交换链。
            // 在 attach 之前先提交期望尺寸，后续旋转和换屏仍由 onSizeChanged 处理。
            if ((display?.displayId ?: 0) != 0) {
                val bounds = windowManager.currentWindowMetrics.bounds
                displaySettings.sizeOutput(outputView, bounds.width(), bounds.height())
            }
            return outputView
        } else FusionDisplay.read(this)
        return if (intent.getBooleanExtra("x11", false)) super.createRenderSurface() else displaySettings.newSurface(this)
    }

    // 独立包对照 GTK 整数缓冲和 250% 屏幕缩放的内存差异。
    // 只替换本次会话的 DPI，保持输出像素数和用户设置不变。
    override fun sessionDpi() =
        if (acceptance && intent.getBooleanExtra("qaIntegerScale", false)) 192 else displaySettings.dpi()

    private fun selectedGraphics(space: LinuxSpace) =
        graphicsMode(this, space, intent.getStringExtra("graphicsOverride"))

    private fun sessionEnvironment(space: LinuxSpace, session: File, videoRequest: Fusion.VideoRequest,
                                   graphics: String): Map<String, String> {
        val requestVideo = videoRequest != Fusion.VideoRequest.AUTO
        val environment = if (this is KdeDesktopActivity) mutableMapOf<String, String>().apply {
            if (desktopX11) put("NG_X11_DESKTOP", "1")
            if (nestedOutput()) put("NG_NESTED_OUTPUT", "1")
            panelScale?.let { put("ASL_KDE_SECOND_SCALE", it) }
            put("ASL_KDE_SCALE", (sessionDpi() / 96.0).coerceIn(0.5, 5.0).toString())
            x11Input?.let { put("ASL_KDE_INPUT", it.socketName) }
            nestedXim?.let { put("ASL_IBUS_SOCKET", it.socketName) }
        } else FusionAppearance.environment(this, space, session).toMutableMap()
        if (this !is KdeDesktopActivity) {
            openTarget = OpenTargetBridge(this, space, session).also { environment.putAll(it.start()) }
            events = SpaceEvents(this, space, false).also { environment.putAll(it.start()) }
            intent.getStringExtra("desktopId")?.let { environment["ASL_DESKTOP_ID"] = it }
        }
        environment.putAll(LinuxCamera.environment(this, space))
        if (requestVideo || graphics != "software") {
            try {
                val bridge = dev.asl.codec.VideoCodecBridge.open(this, session, space::guestPath,
                    useM2m = videoRequest == Fusion.VideoRequest.V4L2_M2M)
                videoBridge = bridge
                environment.putAll(bridge.environment)
            } catch (failure: IOException) {
                if (requestVideo) throw failure
                Log.w("NGFusion", "硬解设备不可用，保留应用默认解码", failure)
            }
        }
        audioSpace = space
        val audio = SpaceAudio(this, space, audioVisible)
        sessionAudio = audio
        audio.visible(audioVisible)
        try {
            if (stopped) throw IOException("窗口已结束")
            val server = audio.start()
            audio.tcti?.let { environment["TPM2TOOLS_TCTI"] = it }
            pulseServer = server
            environment["PULSE_SERVER"] = server
        } catch (error: IOException) {
            Log.w("NGMic", "Graphical session audio unavailable", error)
        }
        return environment
    }

    override fun onStart() {
        super.onStart()
        windowNotice.set(this, false)
        audioVisible = true
        sessionAudio?.visible(true)
        LinuxCamera.enter(this, intent.getIntExtra("space", -1), desktopDistro ?: if (x11) "ubuntu" else clipboardQaDistro ?: "ubuntu")
    }

    override fun onStop() {
        // 分屏失焦或重建 Surface 时窗口仍可见，等整个显示进入后台再提示。
        windowNotice.set(this, windowLease != null && !isFinishing)
        audioVisible = false
        LinuxCamera.leave(this)
        sessionAudio?.visible(false)
        super.onStop()
    }

    protected fun showMicrophoneControls() {
        val audio = sessionAudio
        val server = pulseServer
        if (audio == null || server == null) {
            toast("当前窗口的音频端点尚未就绪")
            return
        }
        try {
            val authorized = audio.status().authorized
            val items = mutableListOf(if (authorized) "撤销麦克风授权" else "授权麦克风", "选择输入设备")
            if (authorized && acceptance) items += "录放验收"
            WindowMenu.options(this, "当前 Linux 空间的麦克风", items.toTypedArray(), -1) { index ->
                when (index) {
                    0 -> setMicrophoneGrant(!authorized)
                    1 -> showAudioInputs(audio)
                    else -> runAudioTrial(audio, server)
                }
            }
        } catch (error: IOException) {
            toast(error.message, Toast.LENGTH_LONG)
        }
    }

    private fun showAudioInputs(audio: SpaceAudio) {
        try {
            val inputs = audio.inputs()
            val ids = inputs.getIntArray("ids") ?: return
            val names = inputs.getStringArray("names") ?: return
            val state = audio.status()
            val options = listOf("跟随 Android") + ids.mapIndexed { index, id ->
                names[index] + if (id == state.routedInput) "（正在使用）" else ""
            }
            val checked = if (state.preferredInput == 0) 0
                else ids.indexOf(state.preferredInput).let { if (it < 0) -1 else it + 1 }
            WindowMenu.options(this, "麦克风输入设备", options.toTypedArray(), checked) { index ->
                try { audio.selectInput(if (index == 0) 0 else ids[index - 1]) }
                catch (error: IOException) { toast(error.message, Toast.LENGTH_LONG) }
            }
        } catch (error: IOException) {
            toast(error.message, Toast.LENGTH_LONG)
        }
    }

    private fun setMicrophoneGrant(enable: Boolean) {
        val audio = sessionAudio ?: return
        if (!audioVisible) return
        if (enable && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE_PERMISSION)
            return
        }
        try {
            if (enable) audio.authorize() else audio.revoke()
            toast(if (enable) "当前空间已授权麦克风" else "当前空间已撤销麦克风授权")
        } catch (error: IOException) {
            toast(error.message, Toast.LENGTH_LONG)
        }
    }

    override fun onRequestPermissionsResult(request: Int, permissions: Array<String>, result: IntArray) {
        super.onRequestPermissionsResult(request, permissions, result)
        if (request == MICROPHONE_PERMISSION && result.firstOrNull() == PackageManager.PERMISSION_GRANTED)
            setMicrophoneGrant(true)
    }

    private fun runAudioTrial(audio: SpaceAudio, server: String) {
        val space = audioSpace ?: return
        if (audioTrialRunning) return
        audioTrialRunning = true
        Thread({
            try {
                Log.i("NGMicQA", "ENTRY ${javaClass.simpleName} ${space.id()}")
                MicrophoneTrial.run(this, space, audio, server)
            } catch (error: Exception) {
                Log.e("NGMicQA", "Graphical microphone trial failed", error)
            } finally {
                try { audio.revoke() } catch (error: IOException) { Log.w("NGMicQA", "Test microphone revoke failed", error) }
                runOnUiThread { audioTrialRunning = false }
            }
        }, "ng-graphics-audio-qa").start()
    }

    private fun claimWindow() {
        val slot = if (this is KdeDesktopActivity) FusionWindowRegistry.DESKTOP_SLOT
            else FusionWindowRegistry.slots.indexOf(javaClass)
        val args = intent.getStringArrayExtra("args")
        if (slot >= 0 && args != null && windowLease == null) {
            try {
                windowLease = FusionWindowRegistry.claim(this, slot,
                    FusionWindowRegistry.Window(intent.getIntExtra("space", -1), args.toList(),
                        intent.getLongExtra("accountUid", -1), intent.getStringExtra("desktopId"),
                        desktopDistro ?: "ubuntu", intent.getStringExtra("title")))
            } catch (error: Exception) {
                Log.w("NGFusion", "Could not register fusion window", error)
            }
        }
    }

    override fun installView(view: SurfaceView) {
        claimWindow()
        onBackPressedDispatcher.addCallback(this) { handleSessionBack() }
        try {
            if (acceptance && File(filesDir, "qa-resize-hold").isFile) Os.unsetenv("NG_FUSION_RESIZE_DIRECT")
            else Os.setenv("NG_FUSION_RESIZE_DIRECT", "1", true)
            if (acceptance && File(filesDir, "qa-no-resize-warm").isFile) Os.unsetenv("NG_FUSION_RESIZE_WARM")
            else Os.setenv("NG_FUSION_RESIZE_WARM", "1", true)
        } catch (error: ErrnoException) {
            Log.w("NGFusion", "Could not configure resize presentation", error)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setDecorFitsSystemWindows(false)
        stage = FrameLayout(this).apply { setBackgroundColor(FusionAppearance.chromeColor(FusionAppearance.isDark(this@FusionActivity))) }
        surface = view
        surface.visibility = View.INVISIBLE
        stage.addView(view)
        x11 = intent.getBooleanExtra("x11", false)
        bar = FusionChrome.controls(this)
        title = intent.getStringExtra("title")
        stage.addView(bar)
        stage.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, oldRight, ob ->
            if (r - l != oldRight - ol || b - t != ob - ot) layoutWindow()
        }
        view.bindPointer(0) { !x11 || x11Scene }
        workspace = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(stage, LinearLayout.LayoutParams(0, -1, 1f))
        }
        val input = FusionInput(this)
        this.input = input
        setContentView(FrameLayout(this).apply {
            setOnApplyWindowInsetsListener { frame, insets ->
                // 系统输入法通常会先消费返回键，键盘显示期间不能沿用上一次返回。
                if (insets.isVisible(WindowInsets.Type.ime())) pendingBack = null
                val bars = when {
                    isInMultiWindowMode -> insets.getInsets(WindowInsets.Type.systemBars())
                    showStatusBar -> insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars())
                    else -> android.graphics.Insets.NONE
                }
                frame.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
            // 主窗关闭后 stage 会隐藏，仍在运行的另一侧需要同一个可见的输入代理。
            addView(input.editor(), FrameLayout.LayoutParams(1, 1))
            addView(workspace)
        })
        val distro = intent.getStringExtra("qaClipboardDistro")
        if (acceptance && (distro == "debian" || distro == "fedora")) {
            clipboardQaDistro = distro
            displayOnlyQa = intent.getBooleanExtra("qaDisplayOnly", false)
        }
        if (acceptance && intent.getLongExtra("requestedAtNanos", 0) > 0) {
            Compositor.setFirstFrameListener {
                runOnUiThread { if (!stopped && !x11) recordFirstFrame("wayland-frame-submitted") }
            }
        }
        Compositor.setServerFrameListener { visible -> runOnUiThread {
            if (stopped || serverFrame == visible) return@runOnUiThread
            serverFrame = visible
            if (!x11) layoutWindow()
        } }
        Compositor.setMinimizeListener { runOnUiThread { if (!stopped && hasWindowFocus()) backgroundWindow() } }
        Compositor.setClipboardListener { text -> runOnUiThread { if (!adjacentFocused) this.input?.fromGuest(text) } }
        Compositor.setTextFocusListener { active, _, _, _, _ -> if (!x11) runOnUiThread { onTextFocus(false, active) } }
        updateSystemBars()
    }

    private val gestures = android.util.SparseArray<FusionTouch>()
    internal val desktopButtons = FusionMouse.Buttons()
    internal val mainOutputWidth get() = if (::surface.isInitialized) surface.width else 0

    internal fun dragFromPanel(x: Float, y: Float): Boolean {
        if (!::surface.isInitialized || surface.width == 0 || surface.height == 0 || desktopButtons.mask == 0) return false
        Compositor.nativeSendPointer(1, (1920 * (surface.width + x) / surface.width).toInt().coerceIn(0, 1919),
            (1080 * y / surface.height).toInt().coerceIn(0, 1079))
        return true
    }

    // 跨显示器焦点变更会先回调原窗口失焦，待两侧焦点稳定后再决定是否结束抓取。
    internal fun releaseMouseOutsideDesktop() {
        if (this !is KdeDesktopActivity || desktopButtons.mask == 0) return
        window.decorView.postDelayed({
            if (!hasWindowFocus() && second?.hasWindowFocus() != true)
                FusionMouse(desktopButtons) { t, a, b -> Compositor.nativeSendSceneInput(t, a, b) }.release()
        }, 100)
    }
    // Android 把鼠标悬停、滚轮和部分按键分给不同回调。桌面及左右两侧的
    // Wayland/X11 窗口均在实际输出视图接收，沿用各自的坐标变换和焦点检查。
    private fun View.bindPointer(id: Long, adjacent: Boolean = false, enabled: () -> Boolean = { true }) {
        setOnTouchListener { target, event -> enabled() && sendPointer(target, event, id, adjacent) }
        fun generic(target: View, event: MotionEvent) = enabled() &&
            FusionMouse.matches(event.source, event.getToolType(0)) && sendPointer(target, event, id, adjacent)
        setOnHoverListener(::generic)
        setOnGenericMotionListener(::generic)
    }

    private fun sendPointer(view: View, event: MotionEvent, id: Long, adjacent: Boolean): Boolean {
        if ((!running && !adjacent) || view.width == 0 || view.height == 0) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val pane = if (adjacent) adjacentPane else primaryPane
            val previous = pane.active
            if (id != 0L && !pane.select(id)) return true
            tapSerial++
            editableHit = false
            editableUntil = 0
            if (!adjacent && previous != pane.active) layoutWindow()
            focusInput(adjacent)
        }
        if (id != 0L && id != (if (adjacent) adjacentHost else x11Window)) return true
        fun pointer(px: Float, py: Float, kind: Int) {
            if (view.width == 0 || view.height == 0) return
            // 部分 Android 输入源在按住时继续向原窗口发送越界 MOVE，而非切换
            // 到另一台显示器。钳位前先将跨过接缝的物理坐标交给另一屏。
            if (kind == 1 && px >= view.width && this is KdeDesktopActivity && desktopButtons.mask != 0 &&
                !adjacent && id == 0L && second?.dragFromMain(px - view.width, py) == true) return
            val x = (px * 1920 / view.width).toInt().coerceIn(0, 1919)
            val y = (py * 1080 / view.height).toInt().coerceIn(0, 1079)
            if (adjacent) sendAdjacent(FusionAdjacentService.POINTER, kind, 0,
                adjacentTarget(id).apply { putInt("x", x); putInt("y", y) })
            else if (id != 0L) Compositor.nativeHostInput(id, 0, kind, x, y)
            else Compositor.nativeSendPointer(kind, x, y)
        }
        val mouse = FusionMouse.matches(event.source, event.getToolType(0))
        if (mouse || event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER) {
            val key = System.identityHashCode(view)
            val handler = gestures[key] ?: FusionTouch(view, ::pointer, { type, first, second ->
                if (adjacent) sendAdjacent(FusionAdjacentService.SCENE, type, first,
                    adjacentTarget(id).apply { putInt("second", second) })
                else if (type == 0) Compositor.nativeSetCursorComposite(first != 0)
                else Compositor.nativeSendSceneInput(type, first, second)
            }, { x, y -> checkEditableTap(adjacent, x, y) },
                if (this is KdeDesktopActivity && !adjacent && id == 0L) desktopButtons else FusionMouse.Buttons(),
                if (this is KdeDesktopActivity && !adjacent && id == 0L) ({ second?.panelWidth ?: 0 }) else null).also {
                gestures.put(key, it)
                view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) = Unit
                    override fun onViewDetachedFromWindow(v: View) {
                        gestures.remove(key)
                        v.removeOnAttachStateChangeListener(this)
                    }
                })
            }
            return if (mouse) handler.mouse(event) else handler.finger(event)
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> pointer(event.x,event.y,0)
            MotionEvent.ACTION_MOVE -> pointer(event.x,event.y,1)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> pointer(event.x,event.y,2)
        }
        return true
    }

    override fun onMultiWindowModeChanged(multiWindow: Boolean, configuration: Configuration) {
        super.onMultiWindowModeChanged(multiWindow, configuration)
        updateSystemBars()
    }

    private fun updateSystemBars() {
        if (!::workspace.isInitialized) return
        val controller = window.insetsController ?: return
        showStatusBar = this !is KdeDesktopActivity && FusionDisplay.showStatusBar(this)
        val dark = FusionAppearance.isDark(this)
        (workspace.parent as? View)?.apply {
            setBackgroundColor(FusionAppearance.chromeColor(dark))
            requestApplyInsets()
        }
        val light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
        controller.setSystemBarsAppearance(if (dark) 0 else light, light)
        if (isInMultiWindowMode) controller.show(WindowInsets.Type.systemBars())
        else {
            controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (showStatusBar) {
                controller.hide(WindowInsets.Type.navigationBars())
                controller.show(WindowInsets.Type.statusBars())
            } else controller.hide(WindowInsets.Type.systemBars())
        }
    }

    override fun onResume() {
        super.onResume()
        if (!::stage.isInitialized) return
        updateSystemBars()
        refreshButtons()
        layoutWindow()
        updateAdjacentControls()
        if (FusionDisplay.showPerformance(this) || acceptance && intent.getBooleanExtra("qaHud", false)) {
            if (performance == null) {
                performance = PerformanceOverlay(workspace.parent as FrameLayout) { running && (!x11 || x11Scene) && !primaryEnded }
            }
            performance?.start()
        } else {
            performance?.remove()
            performance = null
        }
        if (x11) return
        foreground = true
        stage.removeCallbacks(checkResizeMemory)
        stage.post(checkResizeMemory)
    }

    override fun onPause() {
        performance?.stop()
        pendingBack = null
        foreground = false
        input?.cancelKeyboardRequest()
        if (::stage.isInitialized) stage.removeCallbacks(checkResizeMemory)
        allowResizeCache(false, -1)
        super.onPause()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            trimUntil = SystemClock.uptimeMillis() + 15000
            allowResizeCache(false, -1)
        }
    }

    private fun allowResizeCache(allowed: Boolean, availableMiB: Long) {
        if (!::stage.isInitialized || x11 || !resizeCacheSupported || resizeCacheAllowed == allowed) return
        try {
            Compositor.nativeSetResizeCacheAllowed(allowed)
            resizeCacheAllowed = allowed
            if (acceptance) Log.i("NGFusion", "resize cache allowed=$allowed available_mib=$availableMiB")
        } catch (_: UnsatisfiedLinkError) {
            resizeCacheSupported = false
        }
    }

    private fun openAdjacent() {
        val number = intent.getIntExtra("space", -1)
        if (adjacentPanel != null || primaryEnded) return
        if (loadingApps) return toast("正在读取可分屏的应用…")
        loadingApps = true
        val loading = Runnable { toast("正在读取可分屏的应用…") }
        stage.postDelayed(loading, 350)
        Thread({
            try {
                val space = LinuxSpace(this, number)
                val apps = Fusion(space).apps()
                runOnUiThread {
                    if (isFinishing || isDestroyed || !audioVisible || primaryEnded || adjacentPanel != null) return@runOnUiThread
                    if (apps.isEmpty()) return@runOnUiThread toast("当前空间没有可分屏的应用")
                    WindowMenu.options(this, "分屏打开", apps.map { it.title() }.toTypedArray(), -1) { index ->
                        if (primaryEnded || adjacentPanel != null) return@options
                        val app = apps[index]
                        val graphics = devicePrefs(space).getString("graphics.${app.id()}", "default")
                        if (x11 != app.x11()) showAdjacent(app, number, graphics)
                        else {
                            val target = if (this is SecondWindow) FusionActivity::class.java else SecondWindow::class.java
                            startActivity(Intent(this, target)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT)
                                .putExtra("desktopId", app.id())
                                .putExtra("graphicsOverride", graphics)
                                .putExtra("space", number).putExtra("title", app.title())
                                .putExtra("x11", app.x11()).putExtra("args", app.args().toTypedArray()))
                        }
                    }
                }
            } catch (error: IOException) {
                runOnUiThread { toast(error.message ?: "读取应用列表失败") }
            } finally {
                runOnUiThread {
                    stage.removeCallbacks(loading)
                    loadingApps = false
                }
            }
        }, "fusion-adjacent-apps").start()
    }

    private fun showAdjacent(app: Fusion.App, number: Int, graphics: String?) {
        closeAdjacent()
        adjacentDesktopId = app.id()
        refreshButtons()
        adjacentX11 = app.x11()
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), 0, 0, 0)
            setBackgroundColor(FusionAppearance.chromeColor(FusionAppearance.isDark(this@FusionActivity)))
        }
        val peer = displaySettings.newSurface(this)
        val outputs = FrameLayout(this)
        adjacentOutputs = outputs
        if (adjacentX11) {
            outputs.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> layoutAdjacentHosts() }
            val bootstrap = SurfaceView(this).apply {
                alpha = 0f
                visibility = View.INVISIBLE
                bindPointer(0, adjacent = true) { alpha != 0f }
            }
            outputs.addView(bootstrap, FrameLayout.LayoutParams(16, 16))
            adjacentBootstrap = bootstrap
            watchAdjacentSurface(bootstrap, FusionAdjacentService.OUTPUT)
        } else {
            outputs.addView(peer, FrameLayout.LayoutParams(-1, -1))
            watchAdjacentSurface(peer, FusionAdjacentService.OUTPUT)
            peer.bindPointer(0, adjacent = true)
            adjacentControls = FusionChrome.controls(this).also {
                outputs.addView(it, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.RIGHT))
            }
        }
        panel.addView(outputs, LinearLayout.LayoutParams(-1, 0, 1f))
        adjacentPanel = panel
        adjacentSurface = peer
        adjacentDivider = View(this).apply {
            setBackgroundColor(dividerColor(FusionAppearance.isDark(this@FusionActivity)))
            contentDescription = "调整并排窗口宽度"
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_MOVE && workspace.width > 0) {
                    val location = IntArray(2)
                    workspace.getLocationOnScreen(location)
                    primaryFraction = ((event.rawX - location[0]) / workspace.width).coerceIn(0.25f, 0.75f)
                    applySplitWeights()
                }
                true
            }
            workspace.addView(this, LinearLayout.LayoutParams(dp(12), -1))
        }
        workspace.addView(panel, LinearLayout.LayoutParams(0, -1, 1f))
        applySplitWeights()
        val response = Messenger(Handler(Looper.getMainLooper()) { message -> receiveAdjacent(peer, message) })
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (peer !== adjacentSurface) return
                val channel = Messenger(binder)
                adjacentChannel = channel
                val start = Message.obtain(null, FusionAdjacentService.START).apply {
                    data = Bundle().apply {
                        putInt("space", number)
                        putString("graphicsOverride", graphics)
                        putStringArray("args", app.args().toTypedArray())
                        putBoolean("x11", adjacentX11)
                        putInt("dpi", sessionDpi())
                    }
                    replyTo = response
                }
                try { channel.send(start) }
                catch (_: RemoteException) { closeAdjacent(); return }
                sendAdjacentOutput((adjacentBootstrap ?: peer).holder, FusionAdjacentService.OUTPUT)
            }

            override fun onServiceDisconnected(name: ComponentName) {
                if (peer === adjacentSurface) closeAdjacent()
            }
        }
        adjacentConnection = connection
        if (!bindService(Intent(this, FusionAdjacentService::class.java), connection, BIND_AUTO_CREATE)) {
            adjacentConnection = null
            closeAdjacent()
            toast("无法启动并排应用")
        }
    }

    private fun receiveAdjacent(peer: SurfaceView, message: Message): Boolean {
        val current = peer === adjacentSurface
        when (message.what) {
            FusionAdjacentService.WINDOWS -> if (current) syncAdjacentHosts(message.data)
            FusionAdjacentService.SERVER_FRAME -> if (current) {
                adjacentServerFrame = message.arg1 != 0
                updateAdjacentControls()
            }
            FusionAdjacentService.MINIMIZE -> if (current && hasWindowFocus()) backgroundWindow()
            FusionAdjacentService.TEXT_FOCUS -> if (current) onTextFocus(true, message.arg1 != 0)
            FusionAdjacentService.EDITABLE_HIT -> if (current)
                editableResult(true, message.arg1, message.data.getString("text", "unknown"))
            FusionAdjacentService.CLIPBOARD -> if (current && adjacentFocused) input?.fromGuest(message.data.getString("text", ""))
            FusionAdjacentService.EXITED -> if (current) {
                val error = message.data.getString("error")
                closeAdjacent()
                if (error != null) toast(error, Toast.LENGTH_LONG)
            }
            else -> return false
        }
        return true
    }

    private fun dividerColor(dark: Boolean) = (if (dark) 0xff464649 else 0xffd2d2d4).toInt()

    private fun adjacentTarget(id: Long) = Bundle().apply { putLong("id", id) }

    private fun refreshButtons() {
        val number = intent.getIntExtra("space", -1)
        appButtons = FusionChrome.buttons(this, number, intent.getStringExtra("desktopId"))
        adjacentButtons = FusionChrome.buttons(this, number, adjacentDesktopId)
        globalButtons = FusionChrome.closeEnabled(this)
        adjacentHosts.forEach { (id, host) -> updateHostButtons(id, host) }
    }

    private fun updateHostButtons(id: Long, host: AdjacentWindow) {
        val auxiliary = host.window.dialog
        val visible = adjacentPane.acceptsInput(id) &&
            adjacentButtons.visible(host.window.serverFrame, globalButtons)
        FusionChrome.update(this, host.controls, visible, auxiliary, ::backgroundWindow, null) {
            if (auxiliary) sendAdjacent(FusionAdjacentService.CLOSE_WINDOW, 0, 0, adjacentTarget(id))
            else closeWithConfirmation(true, id)
        }
    }

    private fun updateAdjacentControls() {
        val controls = adjacentControls ?: return
        FusionChrome.update(this, controls, adjacentButtons.visible(adjacentServerFrame, globalButtons),
            false, ::backgroundWindow, null) { closeWithConfirmation(true, 0) }
    }

    private fun syncAdjacentHosts(snapshot: Bundle) {
        val ids = snapshot.getLongArray("ids") ?: return
        val outputs = adjacentOutputs ?: return
        val decorations = snapshot.getIntArray("decorations")
        val sizes = snapshot.getLongArray("sizes") ?: return
        for ((index, id) in ids.withIndex()) {
            val flags = decorations?.getOrNull(index) ?: 0
            val host = adjacentHosts[id]
            if (host == null || host.window.needsNewOutput(flags)) {
                if (host != null) outputs.removeView(host.tile)
                adjacentHosts[id] = createAdjacentHost(outputs, windowSize(id, sizes[index], flags))
                continue
            }
            if (host.window.flags != flags) {
                host.window.flags = flags
                host.view.setZOrderMediaOverlay(host.window.dialog)
            }
        }
        val entries = adjacentHosts.iterator()
        while (entries.hasNext()) {
            val entry = entries.next()
            if (entry.key !in ids) {
                outputs.removeView(entry.value.tile)
                entries.remove()
            }
        }
        adjacentPane.sync(adjacentHosts.values.map { it.window })
        adjacentHosts.forEach { (id, host) -> updateHostButtons(id, host) }
        adjacentBootstrap?.alpha = if (ids.isEmpty() && snapshot.getBoolean("scene")) 1f else 0f
        layoutAdjacentHosts()
    }

    private fun createAdjacentHost(outputs: FrameLayout, window: X11Pane.Window): AdjacentWindow {
        val id = window.id
        val tile = FrameLayout(this)
        val view = displaySettings.newSurface(this, window.margin)
        view.setZOrderMediaOverlay(window.dialog)
        tile.addView(view, FrameLayout.LayoutParams(-1, -1))
        val controls = FusionChrome.controls(this)
        val inset = displaySettings.viewPixels(window.margin)
        tile.addView(controls, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.RIGHT).apply {
            rightMargin = inset
            topMargin = inset
        })
        view.bindPointer(id, adjacent = true)
        view.holder.addCallback(object : SurfaceHolder.Callback {
            private fun current() = adjacentHosts[id]?.tile === tile
            override fun surfaceCreated(holder: SurfaceHolder) = Unit
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                if (current()) sendAdjacentOutput(holder, FusionAdjacentService.HOST_OUTPUT, id)
            }
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                if (current()) sendAdjacent(FusionAdjacentService.HOST_OUTPUT, 0, 0, adjacentTarget(id))
            }
        })
        outputs.addView(tile)
        return AdjacentWindow(tile, controls, view, window)
    }

    private fun X11Pane.Bounds.params() = FrameLayout.LayoutParams(width, height).also {
        it.leftMargin = left
        it.topMargin = top
    }

    private fun layoutAdjacentHosts() {
        val outputs = adjacentOutputs ?: return
        val width = outputs.width
        val height = outputs.height
        if (width <= 0 || height <= 0) return
        adjacentBootstrap?.let { layoutScene(it, width, height, it.alpha != 0f) }
        val frames = adjacentPane.layout(width, height, width >= dp(760))
        for ((id, bounds) in frames) {
            val host = adjacentHosts[id] ?: continue
            host.tile.layoutParams = bounds.output(displaySettings.viewPixels(host.window.margin)).params()
        }
    }

    private fun applySplitWeights() {
        val panel = adjacentPanel ?: return
        if (primaryEnded) return
        stage.layoutParams = LinearLayout.LayoutParams(0, -1, primaryFraction)
        panel.layoutParams = LinearLayout.LayoutParams(0, -1, 1f - primaryFraction)
    }

    private fun watchAdjacentSurface(view: SurfaceView, message: Int) {
        view.holder.addCallback(object : SurfaceHolder.Callback {
            private fun current() = view === adjacentSurface || view === adjacentBootstrap
            override fun surfaceCreated(holder: SurfaceHolder) = Unit
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                if (current()) sendAdjacentOutput(holder, message)
            }
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                if (current()) sendAdjacent(message, 0, 0, Bundle())
            }
        })
    }

    private fun sendAdjacentOutput(holder: SurfaceHolder, message: Int, id: Long = 0) {
        val frame = holder.surfaceFrame
        if (!holder.surface.isValid || frame.width() <= 0 || frame.height() <= 0) return
        val data = adjacentTarget(id).apply {
            putParcelable("surface", holder.surface)
            putInt("width", frame.width())
            putInt("height", frame.height())
            putFloat("refresh", display!!.refreshRate)
        }
        sendAdjacent(message, 0, 0, data)
    }

    private fun sendAdjacent(what: Int, first: Int, second: Int, data: Bundle) {
        val channel = adjacentChannel ?: return
        val message = Message.obtain(null, what, first, second).apply { this.data = data }
        try { channel.send(message) }
        catch (error: RemoteException) { Log.w("NGFusion", "Adjacent session ended", error) }
    }

    private fun closeAdjacent() {
        adjacentDesktopId = null
        sendAdjacent(FusionAdjacentService.END, 0, 0, Bundle())
        adjacentChannel = null
        adjacentControls = null
        adjacentServerFrame = false
        adjacentTextFocus = false
        focusInput(false)
        adjacentSurface = null
        adjacentBootstrap = null
        adjacentOutputs = null
        adjacentPane.sync(emptyList())
        adjacentHosts.clear()
        adjacentConnection?.let(::unbindService)
        adjacentConnection = null
        adjacentPanel?.let(workspace::removeView)
        adjacentPanel = null
        adjacentDivider?.let(workspace::removeView)
        adjacentDivider = null
        if (primaryEnded && !stopped) finish()
    }

    private val lifetime = FusionWindowLifetime()
    private var opening: TextView? = null
    private val monitorWindows = object : Runnable {
        override fun run() {
            if (!running || stopped || primaryEnded || isFinishing || isDestroyed) return
            val mapped = if (x11) x11Scene || x11Windows.isNotEmpty() else Compositor.nativeHasMappedToplevels()
            val now = SystemClock.uptimeMillis()
            if (lifetime.ended(mapped, now, closing)) {
                val desktopId = intent.getStringExtra("desktopId")
                if (!closing && desktopId != null && events?.hasTray(desktopId) == true) {
                    backgroundWindow()
                    return
                }
                // No visible window remains. A browser can still have running
                // helpers and an open stdout pipe long after the shell vanished.
                closing = true
                Log.i("NGFusion", "Last mapped window closed")
                process?.stop()
                primaryExited()
                return
            }
            if (mapped) {
                // X11 的 ID 只表示映射，遮罩由 syncX11Windows 在输出可见时撤掉。
                if (!x11) hideOpening()
            } else if (!lifetime.seen && !x11OutputShown && opening == null && !displayOnlyQa && lifetime.waiting(now)) {
                opening = TextView(this@FusionActivity).apply {
                    text = "正在打开 $title…"
                    applyOpeningColors(FusionAppearance.isDark(this@FusionActivity))
                    gravity = Gravity.CENTER
                    stage.addView(this, FrameLayout.LayoutParams(-1, -1))
                }
            }
            stage.postDelayed(this, 120)
        }
    }

    private fun hideOpening() {
        opening?.let(stage::removeView)
        opening = null
    }

    private fun TextView.applyOpeningColors(dark: Boolean) {
        setTextColor(if (dark) android.graphics.Color.WHITE else android.graphics.Color.BLACK)
        setBackgroundColor(FusionAppearance.chromeColor(dark))
    }

    private fun primaryExited() {
        if (stopped || primaryEnded || isFinishing) return
        stage.removeCallbacks(monitorWindows)
        input?.restoreRegressionClipboard()
        val panel = adjacentPanel
        if (panel == null) {
            finish()
            return
        }
        primaryEnded = true
        focusInput(true)
        stage.visibility = View.GONE
        adjacentDivider?.visibility = View.GONE
        panel.setPadding(0, 0, 0, 0)
        panel.layoutParams = LinearLayout.LayoutParams(-1, -1)
    }

    private fun layoutWindow() {
        if (!::bar.isInitialized) return
        val w = stage.width
        val h = stage.height
        if (w == 0 || h == 0) return
        if (x11) {
            layoutX11Windows(w, h)
            return
        }
        // glmark2 的 Wayland 最大化会覆盖 --size。验收窗口按目标宽高比居中。
        val bounds = if (acceptance && intent.getBooleanExtra("qaBenchmarkOutput", false)) {
            val small = intent.getBooleanExtra("qaBenchmark800", false)
            val dx = if (small) 4 else 16
            val dy = if (small) 3 else 9
            val unit = minOf(w / dx, h / dy).coerceAtLeast(1)
            FrameLayout.LayoutParams(unit * dx, unit * dy, Gravity.CENTER)
        } else FrameLayout.LayoutParams(w, h)
        surface.layoutParams = bounds
        surface.visibility = View.VISIBLE
        positionPrimaryControls(bounds, this !is KdeDesktopActivity && appButtons.visible(serverFrame, globalButtons), false)
    }

    // Startup dialogs without an independent host window use this output.
    // 1920×1080 is only the pointer coordinate range. Stretching a buffer
    // of that size to the panel would apply a second scale after Xft.dpi.
    private fun layoutScene(view: SurfaceView, width: Int, height: Int, visible: Boolean) {
        displaySettings.sizeOutput(view, width, height)
        val w = if (visible) width else 16
        val h = if (visible) height else 16
        view.alpha = if (visible) 1f else 0f
        if (view.layoutParams.width != w || view.layoutParams.height != h)
            view.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
        view.visibility = View.VISIBLE
    }

    private fun layoutX11Windows(width: Int, height: Int) {
        layoutScene(surface, width, height, x11Scene && x11Windows.isEmpty())
        if (x11Windows.isEmpty()) {
            bar.visibility = View.GONE
            return
        }
        val frames = primaryPane.layout(width, height, width >= height)
        for ((id, frame) in frames) {
            val peer = x11Windows[id] ?: continue
            peer.view.layoutParams = frame.output(displaySettings.viewPixels(peer.window.margin)).params()
            peer.view.visibility = View.VISIBLE
            if (id == x11Window) {
                val auxiliary = peer.window.dialog
                positionPrimaryControls(frame.params(), appButtons.visible(peer.window.serverFrame, globalButtons), auxiliary)
            }
        }
    }

    override fun connected(dir: File) {
        compositorSession = dir
        if (x11) Compositor.nativeDialogBackground(FusionAppearance.chromeColor(FusionAppearance.isDark(this)))
        val command = intent.getStringArrayExtra("args")?.toList() ?: return
        if (x11) {
            stage.removeCallbacks(syncX11Windows)
            stage.post(syncX11Windows)
        }
        if (this !is KdeDesktopActivity) {
            stage.removeCallbacks(monitorWindows)
            stage.postDelayed(monitorWindows, 120)
        }
        if (worker != null) return
        if (!displayOnlyQa && hasWindowFocus()) clipboardQaDistro?.let { input?.startClipboardRegression(it, x11) }
        if (x11 || this is KdeDesktopActivity) {
            try {
                x11Input = X11Input({ active ->
                    waylandFocused = active
                    onTextFocus(false, active || ximFocused)
                },
                    { text -> if (!adjacentFocused) input?.fromGuest(text) })
                // KWin 的原生输入上下文不覆盖 XWayland 的 XIM 编辑器。
                // 两个通道独立连接，避免后到的 blur 清掉另一通道的焦点。
                if (nestedOutput()) nestedXim = X11Input({ active ->
                    ximFocused = active
                    onTextFocus(false, active || waylandFocused)
                }, {})
            } catch (error: IOException) {
                Log.w("NGFusion", "Could not start IBus bridge", error)
            }
        }
        val inputSocket = x11Input?.socketName
        worker = Thread({
            var failureKind = GuestExecution.Kind.START_FAILED
            guestSlot.withLock {
                try {
                    if (stopped) return@withLock
                    val distro = desktopDistro ?: clipboardQaDistro
                    val number = intent.getIntExtra("space", -1)
                    val space = when {
                        desktopDistro != null -> LinuxSpace.distribution(this, checkNotNull(distro), number)
                        distro == null || distro == "ubuntu" || x11 -> LinuxSpace(this, number)
                        else -> LinuxSpace.distribution(this, distro)
                    }
                    // 共享 Mesa 的测试版本与应用选择的 Vulkan 后端相互独立。
                    val policy = if (acceptance && intent.getBooleanExtra("qaUseSpaceDriver", false))
                        dev.asl.ng.runtime.ComponentVersions.DriverPolicy.SPACE_SELECTION
                    else dev.asl.ng.runtime.ComponentVersions.launchPolicy(this)
                    val graphics = selectedGraphics(space)
                    val runtime = Fusion(space, policy, graphics)
                    val token = if (this is KdeDesktopActivity && intent.getBooleanExtra("plasma", true)) {
                        KdeDesktopActivity.prepareSessionTools(this, space, dir)
                        if (dualOutput) {
                            hotplug = dev.asl.ng.runtime.GuestOutput.Hotplug(runtime, dir, sessionDpi(),
                                intent.getLongExtra("accountUid", -1)) {
                                val parked = dev.asl.ng.runtime.GuestOutput.Mode.PARKED
                                Compositor.nativeHostInput(2L, 94, parked.width(), parked.height(), parked.dpi())
                            }
                            hotplug?.configure(panelMode)
                        } else {
                            dev.asl.ng.runtime.GuestOutput.prepareSingle(dir)
                        }
                        KdeBrowser.prepare(this, dir, runtime)
                    } else null
                    runtime.start(command, dir, acceptance, x11 || desktopX11, inputSocket, sessionDpi(),
                        intent.getLongExtra("accountUid", -1)) {
                        sessionEnvironment(space, dir, it, graphics)
                    }.use { child ->
                        failureKind = GuestExecution.Kind.INTERRUPTED
                        process = child
                        if (stopped) child.stop()
                        val browser = if (token != null)
                            KdeBrowser(dir, runtime, sessionDpi(), intent.getLongExtra("accountUid", -1),
                                pulseServer, videoBridge?.environment.orEmpty(), token, acceptance)
                        else null
                        browser.use { readGuestOutput(child, it) }
                        val outcome = child.await()
                        Log.i("NGGuest", "${javaClass.simpleName} ${space.id()} $outcome")
                        if (!outcome.succeeded() && outcome.kind() != GuestExecution.Kind.STOPPED && !closing && !stopped) {
                            runOnUiThread { toast("应用" + MainActivity.describeGuestOutcome(outcome), Toast.LENGTH_LONG) }
                        }
                    }
                } catch (error: Exception) {
                    if (error is InterruptedException) Thread.currentThread().interrupt()
                    Log.e("NGGuest", "${javaClass.simpleName} $failureKind", error)
                    if (!stopped) runOnUiThread { toast(error.message, Toast.LENGTH_LONG) }
                } finally {
                    if (this is KdeDesktopActivity) {
                        hotplug?.close()
                        hotplug = null
                    }
                    process = null
                    pulseServer = null
                    openTarget?.close()
                    openTarget = null
                    events?.close()
                    events = null
                    videoBridge?.close()
                    videoBridge = null
                    sessionAudio?.close()
                    sessionAudio = null
                    runOnUiThread(::primaryExited)
                }
            }
        }, "fusion-launch").also(Thread::start)
    }

    private fun readGuestOutput(child: GuestExecution.Command, browser: KdeBrowser?) {
        try {
            child.output().bufferedReader().useLines { lines ->
                lines.forEach {
                    if ((this as? KdeDesktopActivity)?.hotplug?.consume(it) != true &&
                        browser?.consume(it) != true && acceptance) Log.i("NGFusion", it)
                }
            }
        } catch (error: IOException) {
            if (!stopped) {
                Log.w("NGFusion", "Unable to read guest output", error)
                child.stop()
            }
        }
    }

    protected open fun handleSessionBack() {
        if (stopped || isFinishing || isDestroyed) return
        input?.cancelKeyboardRequest()
        if (stage.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true) {
            pendingBack = null
            window.insetsController?.hide(WindowInsets.Type.ime())
            return
        }
        val target = BackTarget(adjacentFocused, if (adjacentFocused) adjacentHost else x11Window)
        val now = SystemClock.elapsedRealtime()
        // 第一次仍传给客体（例如浏览器后退）。弹窗或焦点变化后不能误关另一窗口。
        if (pendingBack != target || now >= backDeadline) {
            pendingBack = target
            backDeadline = now + 1500L
            editKey(EvdevKeys.fromKeyCode(KeyEvent.KEYCODE_BACK))
            return
        }
        pendingBack = null
        // 只请求关闭当前顶层，由应用决定是否先保存。启动中或暂时没有窗口时
        // 也不能把双返回当成停止整个进程树的指令。
        when {
            target.adjacent -> sendAdjacent(FusionAdjacentService.CLOSE_WINDOW, 0, 0, adjacentTarget(target.id))
            !running || primaryEnded -> return
            target.id != 0L -> Compositor.nativeCloseToplevel(target.id)
            Compositor.nativeHasMappedToplevels() -> Compositor.nativeCloseFocusedToplevel()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!::stage.isInitialized) return
        updateSystemBars()
        val dark = FusionAppearance.isDark(this)
        stage.setBackgroundColor(FusionAppearance.chromeColor(dark))
        opening?.applyOpeningColors(dark)
        if (x11 && compositorSession != null) Compositor.nativeDialogBackground(FusionAppearance.chromeColor(dark))
        adjacentPanel?.setBackgroundColor(FusionAppearance.chromeColor(dark))
        adjacentDivider?.setBackgroundColor(dividerColor(dark))
        updateAdjacentControls()
        adjacentHosts.values.forEach { FusionChrome.refresh(this, it.controls) }
        layoutWindow()
        if (this !is KdeDesktopActivity) compositorSession?.let { directory ->
            try { FusionAppearance.update(this, directory) }
            catch (error: IOException) { Log.w("NGFusion", "Could not update fusion appearance", error) }
        }
    }

    internal var menuPoint = androidx.compose.ui.unit.IntOffset.Zero
        private set

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        // 系统边缘返回手势可能先下发 DOWN 再 CANCEL，只在真正完成点按后取消连按。
        if (event.actionMasked == MotionEvent.ACTION_UP) pendingBack = null
        if (event.actionMasked == MotionEvent.ACTION_DOWN)
            menuPoint = androidx.compose.ui.unit.IntOffset(event.x.toInt(), event.y.toInt())
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchKeyEvent(key: KeyEvent): Boolean {
        if (this is KdeDesktopActivity && when (key.keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE -> true
                else -> false
            }) return super.dispatchKeyEvent(key)
        if (key.keyCode == KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(key)
        if (key.action == KeyEvent.ACTION_DOWN) pendingBack = null
        if (key.keyCode == KeyEvent.KEYCODE_MENU && key.action == KeyEvent.ACTION_UP) {
            showOperations()
            return true
        }
        if (input?.handlePaste(key) == true) return true
        // Escape and F11 belong to the guest. The Android surface always fills its pane.
        val linux = key.scanCode.takeIf { it != 0 } ?: EvdevKeys.fromKeyCode(key.keyCode)
        if ((running || adjacentFocused) && linux > 0 && key.action <= KeyEvent.ACTION_UP) {
            sendGuestKey(linux, if (key.action == KeyEvent.ACTION_DOWN) 1 else 0)
            return true
        }
        return super.dispatchKeyEvent(key)
    }

    private fun focusInput(adjacent: Boolean) {
        if (adjacentFocused == adjacent) return
        if (textTargetReady()) sendText("", true)
        adjacentFocused = adjacent
        input?.focusChanged()
    }

    private fun checkEditableTap(adjacent: Boolean, x: Float, y: Float) {
        val usesX11 = if (adjacent) adjacentX11 else x11 || (nestedXim != null && !waylandFocused)
        if (!usesX11) {
            showKeyboardAutomatically(adjacent)
            return
        }
        val serial = tapSerial
        editableUntil = SystemClock.uptimeMillis() + 750
        // 等客户处理指针移动后再查命中。弹窗关闭、分屏切焦点和下一次
        // 手势都会使老结果失效，不能拿激活窗口的 XIM 焦点代替文本焦点。
        stage.postDelayed({
            if (stopped || serial != tapSerial || adjacentFocused != adjacent ||
                !hasWindowFocus() || SystemClock.uptimeMillis() > editableUntil) return@postDelayed
            if (adjacent) sendAdjacent(FusionAdjacentService.EDITABLE_HIT, serial, 0,
                Bundle().apply { putFloat("x", x); putFloat("y", y) })
            else (nestedXim ?: x11Input)?.hit(serial, x, y) {
                if (!nestedOutput() || !waylandFocused) editableResult(false, serial, it)
            }
        }, 85)
    }

    private fun editableResult(adjacent: Boolean, serial: Int, result: String) {
        if (serial != tapSerial || adjacent != adjacentFocused || stopped || !hasWindowFocus() ||
            SystemClock.uptimeMillis() > editableUntil) return
        if (acceptance) Log.d("NGInput", "X11 tap $serial hit=$result focus=${textTargetReady()}")
        editableHit = result == "yes"
        if (editableHit) showKeyboardAutomatically(adjacent)
        else input?.hideAutomaticKeyboard()
    }

    private fun showKeyboardAutomatically(adjacent: Boolean) {
        if (adjacent != adjacentFocused) return
        if ((if (adjacent) adjacentX11 else x11 || (nestedXim != null && !waylandFocused)) &&
            (!editableHit || SystemClock.uptimeMillis() > editableUntil)) return
        // XIM 在只有启动弹窗时也会取得窗口焦点。此时没有可独立定位的
        // 编辑器，不能把窗口激活、点按只读正文或勾选框当作输入请求。
        // 主副窗独立判断。保留输入连接，菜单唤起和实体键盘仍可用。
        val sceneOnly = if (adjacent) adjacentX11 && adjacentHosts.isEmpty()
                        else x11 && x11Windows.isEmpty()
        if (!sceneOnly && textTargetReady()) {
            editableHit = false
            input?.showKeyboard(automatic = true)
        }
    }

    private fun onTextFocus(adjacent: Boolean, active: Boolean) {
        if (stopped) return
        val changed = active != if (adjacent) adjacentTextFocus else primaryTextFocus
        if (adjacent) adjacentTextFocus = active else primaryTextFocus = active
        if (changed && adjacent == adjacentFocused) {
            input?.focusChanged()
            if (active) showKeyboardAutomatically(adjacent)
        }
    }

    override fun onWindowFocusChanged(focused: Boolean) {
        super.onWindowFocusChanged(focused)
        if (!focused) {
            // 切出应用后 Android 可能不再投递本轮抬起事件，不能把拖动留给客体。
            val sharedSeat = this is KdeDesktopActivity && second != null
            for (index in 0 until gestures.size()) gestures.valueAt(index).cancel(releaseMouse = !sharedSeat)
            if (sharedSeat) releaseMouseOutsideDesktop()
            pendingBack = null
            tapSerial++
            editableHit = false
            editableUntil = 0
            return
        }
        if (!displayOnlyQa && running) clipboardQaDistro?.let { input?.startClipboardRegression(it, x11) }
        input?.resumeKeyboardRequest()
        input?.refreshClipboard()
    }

    fun textTargetReady(): Boolean =
        if (adjacentFocused) adjacentChannel != null && adjacentTextFocus else running && !primaryEnded && primaryTextFocus

    fun sendClipboard(text: String): Boolean {
        if (adjacentFocused) {
            if (adjacentChannel == null) return false
            sendAdjacent(FusionAdjacentService.CLIPBOARD, 0, 0, Bundle().apply { putString("text", text) })
        } else {
            if (!running || primaryEnded) return false
            if (x11) return x11Input?.sendClipboard(text) == true
            Compositor.setClipboardText(text)
        }
        return true
    }

    fun sendText(text: String, preedit: Boolean) {
        if (adjacentFocused) sendAdjacent(FusionAdjacentService.TEXT, if (preedit) 1 else 0, 0,
            Bundle().apply { putString("text", text) })
        else if (ximFocused && !waylandFocused) nestedXim?.send(text, preedit)
        else if (x11 || this is KdeDesktopActivity) x11Input?.send(text, preedit)
        else if (preedit) Compositor.preeditText(text)
        else Compositor.commitText(text)
    }

    private fun sendGuestKey(key: Int, pressed: Int) {
        if (adjacentFocused) sendAdjacent(FusionAdjacentService.KEY, key, pressed, adjacentTarget(adjacentHost))
        else if (x11Window != 0L) Compositor.nativeHostInput(x11Window, 1, key, pressed, 0)
        else if (running) Compositor.nativeSendKey(key, pressed)
    }

    fun editKey(key: Int) {
        sendGuestKey(key, 1)
        sendGuestKey(key, 0)
    }

    fun pasteKey() {
        val terminal = if (adjacentFocused) adjacentX11 else x11
        val modifier = if (terminal) 42 else 29
        sendGuestKey(modifier, 1)
        editKey(if (terminal) 110 else 47)
        sendGuestKey(modifier, 0)
    }

    private fun closeApp() {
        if (x11Window != 0L) {
            Compositor.nativeCloseToplevel(x11Window)
            return
        }
        if (closing) return
        closing = true
        if (!running || !Compositor.nativeHasMappedToplevels()) {
            process?.stop()
            primaryExited()
            return
        }
        Compositor.nativeCloseFocusedToplevel()
        stage.postDelayed({
            if (!isDestroyed && !isFinishing && !primaryEnded) {
                closing = false
                toast("请先在应用中确认关闭")
            }
        }, 2000)
    }

    override fun onDestroy() {
        windowNotice.set(this, false)
        performance?.remove()
        performance = null
        stopped = true
        closeAdjacent()
        input?.close()
        nestedXim?.close()
        x11Input?.close()
        Compositor.setClipboardListener(null)
        Compositor.setServerFrameListener(null)
        Compositor.setFirstFrameListener(null)
        Compositor.setMinimizeListener(null)
        Compositor.setTextFocusListener(null)
        if (::stage.isInitialized) {
            stage.removeCallbacks(syncX11Windows)
            stage.removeCallbacks(monitorWindows)
        }
        process?.stop()
        runCatching { windowLease?.close() }
        super.onDestroy()
    }
}
