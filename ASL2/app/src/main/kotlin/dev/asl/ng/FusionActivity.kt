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
    }

    class SecondWindow : FusionActivity()

    private lateinit var stage: FrameLayout
    private lateinit var workspace: LinearLayout
    private lateinit var surface: SurfaceView
    private lateinit var displaySettings: FusionDisplay
    private lateinit var bar: LinearLayout
    private lateinit var operations: ImageButton
    private var input: FusionInput? = null
    private var x11Input: X11Input? = null
    private var clipboardQaDistro: String? = null
    private var displayOnlyQa = false
    private var compositorSession: File? = null
    private val acceptance get() = packageName == "dev.asl.ng.acceptance"
    private var x11 = false
    private var x11Window = 0L
    private val x11Windows = linkedMapOf<Long, X11Window>()
    private var serverFrame = false
    private var showStatusBar = false
    private var appButtons = FusionChrome.Buttons.DEFAULT
    private var adjacentButtons = FusionChrome.Buttons.DEFAULT
    private var adjacentDesktopId: String? = null
    private var globalButtons = true
    private var primaryEnded = false
    private var primaryTextFocus = false
    @Volatile private var closing = false
    @Volatile private var stopped = false
    @Volatile private var process: GuestExecution.Command? = null
    private var worker: Thread? = null
    private var firstFrameRecorded = false
    private var windowLease: AutoCloseable? = null

    private fun recordFirstFrame(source: String) {
        val requested = intent.getLongExtra("requestedAtNanos", 0)
        if (!acceptance || firstFrameRecorded || requested <= 0) return
        firstFrameRecorded = true
        Log.i("NGFirstFrame", "app=$title source=$source elapsedMs=" +
            (SystemClock.elapsedRealtimeNanos() - requested) / 1_000_000.0)
    }

    private var adjacentPanel: LinearLayout? = null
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
    private var adjacentHost = 0L
    private var primaryFraction = 0.5f
    private data class AdjacentWindow(val tile: FrameLayout, val controls: LinearLayout, var flags: Int = 0)
    private val adjacentHosts = linkedMapOf<Long, AdjacentWindow>()

    private var foreground = false
    private var resizeCacheSupported = true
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
        if (this is KdeDesktopActivity && intent.getStringArrayExtra("args") == null &&
            request.getIntExtra("space", -1) > 0 && request.getStringArrayExtra("args") != null) {
            setIntent(request)
            // Android may restore the desktop task before delivering its launch arguments.
            claimWindow()
            if (running) compositorSession?.let(::connected)
            return
        }
        if (request.getIntExtra("space", -1) != intent.getIntExtra("space", -1) ||
            !request.getStringArrayExtra("args").contentEquals(intent.getStringArrayExtra("args"))) {
            toast("此窗口已有应用，可关闭后再打开其他应用")
        } else if (request.getBooleanExtra("closeFromTray", false)) closeApp()
        else if (!primaryEnded) {
            refreshButtons()
            layoutWindow()
        }
    }

    private inner class X11Window(val id: Long, width: Int, height: Int) : SurfaceHolder.Callback {
        val width = maxOf(displaySettings.viewPixels(width), dp(360))
        val height = maxOf(displaySettings.viewPixels(height), dp(220))
        val view = displaySettings.newSurface(this@FusionActivity)
        var decorations = 0

        init {
            view.holder.addCallback(this)
            view.setOnTouchListener { target, event -> sendPointer(target, event, id) }
            stage.addView(view, stage.childCount - 1)
        }

        override fun surfaceCreated(holder: SurfaceHolder) = Unit
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) =
            Compositor.nativeHostWindow(id, holder.surface, width, height)
        override fun surfaceDestroyed(holder: SurfaceHolder) = Compositor.nativeHostWindow(id, null, 0, 0)
    }

    private val syncX11Windows = object : Runnable {
        override fun run() {
            if (stopped || !running) return
            val live = Compositor.nativeHostIds()
            var changed = false
            for (id in live) {
                if (!firstFrameRecorded && Compositor.nativeHostPresented(id)) recordFirstFrame("x11-presented")
                val decorations = (if (Compositor.nativeHostNeedsControls(id)) 1 else 0) or
                    (if (Compositor.nativeHostIsDialog(id)) 2 else 0)
                val known = x11Windows[id]
                if (known != null) {
                    if (known.decorations != decorations) {
                        known.decorations = decorations
                        changed = true
                    }
                    continue
                }
                val size = Compositor.nativeHostSize(id, false)
                val width = (size ushr 32).toInt()
                val height = size.toInt()
                if (width <= 0 || height <= 0) continue
                x11Windows[id] = X11Window(id, width, height).apply { this.decorations = decorations }
                x11Window = id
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
            if (x11Window !in x11Windows) x11Window = x11Windows.keys.lastOrNull() ?: 0L
            if (changed) layoutWindow()
            stage.postDelayed(this, 60)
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
        val entries = arrayOf("分屏", "键盘", "剪贴板", "应用", "关闭当前窗口", "麦克风与输入设备")
        WindowMenu.options(this, "窗口操作", entries, -1) { index ->
            when (index) {
                0 -> openAdjacent()
                1 -> input?.showKeyboard()
                2 -> input?.toggleClipboard()
                3 -> startActivity(Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
                4 -> closeWithConfirmation(adjacentFocused, if (adjacentFocused) adjacentHost else x11Window)
                5 -> showMicrophoneControls()
            }
        }
    }

    private fun backgroundWindow() { moveTaskToBack(true) }

    private fun closeWithConfirmation(adjacent: Boolean, id: Long) {
        val close = if (adjacent) Runnable { sendAdjacent(FusionAdjacentService.CLOSE_WINDOW, 0, 0, adjacentTarget(id)) }
            else Runnable(::closeApp)
        if (!adjacent && id != 0L && Compositor.nativeHostIsDialog(id)) close.run()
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
        displaySettings = FusionDisplay.read(this)
        return if (intent.getBooleanExtra("x11", false)) super.createRenderSurface() else displaySettings.newSurface(this)
    }

    override fun sessionDpi() = displaySettings.dpi()

    private fun selectedGraphics(space: LinuxSpace) =
        intent.getStringExtra("graphicsOverride")?.takeIf { it in setOf("g2", "manet", "software") }
            ?: graphicsMode(this, space)

    private fun sessionEnvironment(space: LinuxSpace, session: File, videoRequest: Fusion.VideoRequest): Map<String, String> {
        val requestVideo = videoRequest != Fusion.VideoRequest.AUTO
        val environment = if (this is KdeDesktopActivity) mutableMapOf<String, String>().apply {
            put("ASL_KDE_SCALE", (sessionDpi() / 96.0).coerceIn(0.5, 5.0).toString())
            x11Input?.let { put("ASL_KDE_INPUT", it.socketName) }
        } else FusionAppearance.environment(this, space, session).toMutableMap()
        if (this !is KdeDesktopActivity) {
            openTarget = OpenTargetBridge(this, space, session).also { environment.putAll(it.start()) }
            events = SpaceEvents(this, space, false).also { environment.putAll(it.start()) }
            intent.getStringExtra("desktopId")?.let { environment["ASL_DESKTOP_ID"] = it }
        }
        environment.putAll(LinuxCamera.environment(this, space))
        val graphics = selectedGraphics(space)
        if (graphics == "software") {
            environment["LIBGL_ALWAYS_SOFTWARE"] = "1"
            environment["GALLIUM_DRIVER"] = "llvmpipe"
            environment["MESA_LOADER_DRIVER_OVERRIDE"] = "swrast"
            environment["VK_DRIVER_FILES"] = "/usr/share/vulkan/icd.d/lvp_icd.json"
        }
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
        audioVisible = true
        sessionAudio?.visible(true)
        LinuxCamera.enter(this, intent.getIntExtra("space", -1), if (x11) "ubuntu" else clipboardQaDistro ?: "ubuntu")
    }

    override fun onStop() {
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
                        intent.getLongExtra("accountUid", -1), intent.getStringExtra("desktopId")))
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
        if (!x11) view.setOnTouchListener { target, event -> sendPointer(target, event, 0) }
        workspace = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(stage, LinearLayout.LayoutParams(0, -1, 1f))
        }
        operations = FusionChrome.button(this, "窗口操作", 3, ::showOperations)
        setContentView(FrameLayout(this).apply {
            setOnApplyWindowInsetsListener { frame, insets ->
                val bars = when {
                    isInMultiWindowMode -> insets.getInsets(WindowInsets.Type.systemBars())
                    showStatusBar -> insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars())
                    else -> android.graphics.Insets.NONE
                }
                frame.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
            addView(workspace)
            addView(operations, FrameLayout.LayoutParams(dp(48), dp(40), Gravity.BOTTOM or Gravity.RIGHT).apply {
                setMargins(0, 0, dp(8), dp(12))
            })
        })
        val input = FusionInput(this)
        this.input = input
        val distro = intent.getStringExtra("qaClipboardDistro")
        if (acceptance && (distro == "debian" || distro == "fedora")) {
            clipboardQaDistro = distro
            displayOnlyQa = intent.getBooleanExtra("qaDisplayOnly", false)
        }
        stage.addView(input.editor(), 0, FrameLayout.LayoutParams(1, 1))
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
    private fun sendPointer(view: View, event: MotionEvent, id: Long, adjacent: Boolean = false): Boolean {
        if ((!running && !adjacent) || view.width == 0 || view.height == 0) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            if (adjacent) adjacentHost = id
            else if (id != 0L && x11Window != id) {
                x11Window = id
                layoutWindow()
            }
            focusInput(adjacent)
        }
        fun pointer(px: Float, py: Float, kind: Int) {
            if (view.width == 0 || view.height == 0) return
            val x = (px * 1920 / view.width).toInt().coerceIn(0, 1919)
            val y = (py * 1080 / view.height).toInt().coerceIn(0, 1079)
            if (adjacent) sendAdjacent(FusionAdjacentService.POINTER, kind, 0,
                adjacentTarget(id).apply { putInt("x", x); putInt("y", y) })
            else if (id != 0L) Compositor.nativeHostInput(id, 0, kind, x, y)
            else Compositor.nativeSendPointer(kind, x, y)
        }
        if (event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER) {
            val key = System.identityHashCode(view)
            val handler = gestures[key] ?: FusionTouch(view, ::pointer, { type, first, second ->
                if (adjacent) sendAdjacent(FusionAdjacentService.SCENE, type, first,
                    adjacentTarget(id).apply { putInt("second", second) })
                else if (type == 0) Compositor.nativeSetCursorComposite(first != 0)
                else Compositor.nativeSendSceneInput(type, first, second)
            }, { input?.showKeyboard() }).also {
                gestures.put(key, it)
                view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) = Unit
                    override fun onViewDetachedFromWindow(v: View) {
                        gestures.remove(key)
                        v.removeOnAttachStateChangeListener(this)
                    }
                })
            }
            return handler.finger(event)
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
        if (x11) return
        foreground = true
        stage.removeCallbacks(checkResizeMemory)
        stage.post(checkResizeMemory)
    }

    override fun onPause() {
        foreground = false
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
        Thread({
            try {
                val apps = Fusion(LinuxSpace(this, number)).apps()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    WindowMenu.options(this, "分屏打开", apps.map { it.title() }.toTypedArray(), -1) { index ->
                        val app = apps[index]
                        if (x11 != app.x11()) showAdjacent(app, number)
                        else {
                            val target = if (this is SecondWindow) FusionActivity::class.java else SecondWindow::class.java
                            startActivity(Intent(this, target)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT)
                                .putExtra("desktopId", app.id())
                                .putExtra("space", number).putExtra("title", app.title())
                                .putExtra("x11", app.x11()).putExtra("args", app.args().toTypedArray()))
                        }
                    }
                }
            } catch (error: IOException) {
                runOnUiThread { toast(error.message) }
            }
        }, "fusion-adjacent-apps").start()
    }

    private fun showAdjacent(app: Fusion.App, number: Int) {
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
                holder.setFixedSize(1920, 1080)
            }
            outputs.addView(bootstrap, FrameLayout.LayoutParams(16, 16))
            adjacentBootstrap = bootstrap
            watchAdjacentSurface(bootstrap, FusionAdjacentService.OUTPUT)
        } else {
            outputs.addView(peer, FrameLayout.LayoutParams(-1, -1))
            watchAdjacentSurface(peer, FusionAdjacentService.OUTPUT)
            peer.setOnTouchListener { target, event -> sendAdjacentPointer(target, event, 0) }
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

    private fun sendAdjacentPointer(view: View, event: MotionEvent, id: Long) =
        sendPointer(view, event, id, adjacent = true)

    private fun adjacentTarget(id: Long) = Bundle().apply { putLong("id", id) }

    private fun refreshButtons() {
        val number = intent.getIntExtra("space", -1)
        appButtons = FusionChrome.buttons(this, number, intent.getStringExtra("desktopId"))
        adjacentButtons = FusionChrome.buttons(this, number, adjacentDesktopId)
        globalButtons = FusionChrome.closeEnabled(this)
        adjacentHosts.forEach { (id, host) -> updateHostButtons(id, host) }
    }

    private fun updateHostButtons(id: Long, host: AdjacentWindow) {
        val auxiliary = host.flags and 2 != 0
        val visible = auxiliary || adjacentButtons.visible(host.flags and 1 != 0, globalButtons)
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
        for ((index, id) in ids.withIndex()) {
            val host = adjacentHosts.getOrPut(id) { createAdjacentHost(outputs, id) }
            host.flags = decorations?.getOrNull(index) ?: 0
            updateHostButtons(id, host)
        }
        val entries = adjacentHosts.iterator()
        while (entries.hasNext()) {
            val entry = entries.next()
            if (entry.key !in ids) {
                outputs.removeView(entry.value.tile)
                entries.remove()
            }
        }
        if (adjacentHost !in adjacentHosts) adjacentHost = ids.lastOrNull() ?: 0L
        layoutAdjacentHosts()
    }

    private fun createAdjacentHost(outputs: FrameLayout, id: Long): AdjacentWindow {
        val tile = FrameLayout(this)
        val view = displaySettings.newSurface(this)
        tile.addView(view, FrameLayout.LayoutParams(-1, -1))
        val controls = FusionChrome.controls(this)
        tile.addView(controls, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.RIGHT))
        view.setOnTouchListener { target, event -> sendAdjacentPointer(target, event, id) }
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
        adjacentHost = id
        return AdjacentWindow(tile, controls)
    }

    private fun layoutAdjacentHosts() {
        val outputs = adjacentOutputs ?: return
        val width = outputs.width
        val height = outputs.height
        if (adjacentHosts.isEmpty() || width <= 0 || height <= 0) return
        val columns = if (width >= dp(760) && adjacentHosts.size > 1) 2 else 1
        val rows = (adjacentHosts.size + columns - 1) / columns
        val cellWidth = width / columns
        val cellHeight = height / rows
        adjacentHosts.values.forEachIndexed { index, host ->
            val dialog = host.flags and 2 != 0
            val tileWidth = if (dialog) minOf(cellWidth, dp(360)) else cellWidth
            val tileHeight = if (dialog) minOf(cellHeight, dp(256)) else cellHeight
            host.tile.layoutParams = FrameLayout.LayoutParams(tileWidth, tileHeight).apply {
                leftMargin = index % columns * cellWidth + (cellWidth - tileWidth) / 2
                topMargin = index / columns * cellHeight + (cellHeight - tileHeight) / 2
            }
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
        adjacentHost = 0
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
            val mapped = if (x11) x11Windows.isNotEmpty() else Compositor.nativeHasMappedToplevels()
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
                opening?.let(stage::removeView)
                opening = null
            } else if (!lifetime.seen && opening == null && !displayOnlyQa && lifetime.waiting(now)) {
                opening = TextView(this@FusionActivity).apply {
                    text = "正在打开 $title…"
                    setTextColor(android.graphics.Color.WHITE)
                    setBackgroundColor(android.graphics.Color.BLACK)
                    gravity = Gravity.CENTER
                    stage.addView(this, FrameLayout.LayoutParams(-1, -1))
                }
            }
            stage.postDelayed(this, 120)
        }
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
        if (!::operations.isInitialized) return
        operations.visibility = if (this is KdeDesktopActivity) View.GONE else View.VISIBLE
        val w = stage.width
        val h = stage.height
        if (w == 0 || h == 0) return
        if (x11) {
            layoutX11Windows(w, h)
            return
        }
        val bounds = FrameLayout.LayoutParams(w, h)
        surface.layoutParams = bounds
        surface.visibility = View.VISIBLE
        positionPrimaryControls(bounds, this !is KdeDesktopActivity && appButtons.visible(serverFrame, globalButtons), false)
    }

    private fun layoutX11Windows(width: Int, height: Int) {
        if (surface.visibility != View.VISIBLE) {
            surface.holder.setFixedSize(1920, 1080)
            surface.layoutParams = FrameLayout.LayoutParams(16, 16)
            surface.alpha = 0f
            surface.visibility = View.VISIBLE
        }
        if (x11Windows.isEmpty()) {
            bar.visibility = View.GONE
            return
        }
        val columns = if (width >= height && x11Windows.size > 1) 2 else 1
        val rows = (x11Windows.size + columns - 1) / columns
        val tileWidth = width / columns
        val tileHeight = height / rows
        x11Windows.values.forEachIndexed { index, peer ->
            val active = peer.id == x11Window
            val auxiliary = peer.decorations and 2 != 0
            val w = if (auxiliary) minOf(tileWidth, peer.width) else tileWidth
            val h = if (auxiliary) minOf(tileHeight, peer.height) else tileHeight
            val bounds = FrameLayout.LayoutParams(w, h).apply {
                leftMargin = index % columns * tileWidth + (tileWidth - w) / 2
                topMargin = index / columns * tileHeight + (tileHeight - h) / 2
            }
            peer.view.layoutParams = bounds
            peer.view.visibility = View.VISIBLE
            if (active) {
                positionPrimaryControls(bounds, auxiliary || appButtons.visible(peer.decorations and 1 != 0, globalButtons), auxiliary)
            }
        }
    }

    override fun connected(dir: File) {
        compositorSession = dir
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
                x11Input = X11Input({ active -> onTextFocus(false, active) },
                    { text -> if (!adjacentFocused) input?.fromGuest(text) })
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
                    val distro = clipboardQaDistro
                    val space = if (distro == null || x11) LinuxSpace(this, intent.getIntExtra("space", -1))
                        else LinuxSpace.distribution(this, distro)
                    val runtime = if (acceptance && intent.getBooleanExtra("qaUseSpaceDriver", false))
                        Fusion(space, dev.asl.ng.runtime.ComponentVersions.DriverPolicy.SPACE_SELECTION)
                    else Fusion(space, SpaceInitialization.driverPolicy, selectedGraphics(space) == "manet")
                    val token = if (this is KdeDesktopActivity) KdeBrowser.prepare(space, dir) else null
                    runtime.start(command, dir, acceptance, x11, inputSocket, sessionDpi(),
                        intent.getLongExtra("accountUid", -1)) {
                        sessionEnvironment(space, dir, it)
                    }.use { child ->
                        failureKind = GuestExecution.Kind.INTERRUPTED
                        process = child
                        if (stopped) child.stop()
                        val browser = if (token != null)
                            KdeBrowser(dir, runtime, sessionDpi(), intent.getLongExtra("accountUid", -1), pulseServer, videoBridge?.environment.orEmpty(), token)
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
                lines.forEach { if (browser?.consume(it) != true && acceptance) Log.i("NGFusion", it) }
            }
        } catch (error: IOException) {
            if (!stopped) {
                Log.w("NGFusion", "Unable to read guest output", error)
                child.stop()
            }
        }
    }

    protected open fun handleSessionBack() {
        if (adjacentFocused || lifetime.seen) editKey(EvdevKeys.fromKeyCode(KeyEvent.KEYCODE_BACK))
        else closeWithConfirmation(false, x11Window)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!::stage.isInitialized) return
        updateSystemBars()
        val dark = FusionAppearance.isDark(this)
        stage.setBackgroundColor(FusionAppearance.chromeColor(dark))
        adjacentPanel?.setBackgroundColor(FusionAppearance.chromeColor(dark))
        adjacentDivider?.setBackgroundColor(dividerColor(dark))
        operations.setImageDrawable(FusionChrome.icon(this, 3))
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

    private fun onTextFocus(adjacent: Boolean, active: Boolean) {
        if (stopped) return
        val changed = active != if (adjacent) adjacentTextFocus else primaryTextFocus
        if (adjacent) adjacentTextFocus = active else primaryTextFocus = active
        if (changed && adjacent == adjacentFocused) {
            input?.focusChanged()
            if (active) input?.showKeyboard()
        }
    }

    override fun onWindowFocusChanged(focused: Boolean) {
        super.onWindowFocusChanged(focused)
        if (!focused) return
        if (!displayOnlyQa && running) clipboardQaDistro?.let { input?.startClipboardRegression(it, x11) }
        input?.syncClipboard()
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
        stopped = true
        closeAdjacent()
        input?.close()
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
