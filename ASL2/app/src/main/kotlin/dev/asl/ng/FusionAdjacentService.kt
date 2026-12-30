package dev.asl.ng

import android.app.Service
import android.content.Intent
import android.content.res.Configuration
import android.os.*
import android.system.Os
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import com.droiddeck.launcher.wayland.WaylandCompositor as Compositor
import dev.asl.ng.runtime.Fusion
import dev.asl.ng.runtime.GuestExecution
import dev.asl.ng.runtime.LinuxSpace
import dev.asl.ng.runtime.X11Input
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Owns the native Wayland compositor on the right side of an in-app split. */
class FusionAdjacentService : Service(), Choreographer.VsyncCallback {
    companion object {
        const val START = 1
        const val OUTPUT = 2
        const val POINTER = 3
        const val KEY = 4
        const val END = 5
        const val EXITED = 6
        const val HOST_OUTPUT = 7
        const val CLOSE_WINDOW = 8
        const val WINDOWS = 9
        const val TEXT_FOCUS = 10
        const val CLIPBOARD = 11
        const val TEXT = 12
        const val SERVER_FRAME = 13
        const val MINIMIZE = 14
        const val SCENE = 15
        const val EDITABLE_HIT = 16
        private val guestSlot = ReentrantLock()
    }

    private var x11Input: X11Input? = null
    private val handler = Handler(Looper.getMainLooper(), ::handle)
    private val channel = Messenger(handler)
    private var client: Messenger? = null
    private var socketDirectory: File? = null
    private var started = false
    private var drawing = false
    @Volatile private var generation = 0
    private var space = 0
    private var args: Array<String>? = null
    private var worker: Thread? = null
    private var child: GuestExecution.Command? = null
    private var x11 = false
    private var graphicsOverride: String? = null
    private var dpi = 0
    private var hostIds = LongArray(0)
    private var sceneVisible = false
    private var hostDecorations = IntArray(0)
    private var lastHostPoll = 0L
    private var lastWindowPoll = 0L
    private var lifetime = FusionWindowLifetime()

    override fun onBind(intent: Intent): IBinder = channel.binder

    override fun onUnbind(intent: Intent): Boolean {
        stopSession()
        return false
    }

    override fun onDestroy() {
        stopSession()
        super.onDestroy()
    }

    private fun handle(message: Message): Boolean {
        val data = message.data
        val id = data.getLong("id")
        try {
            when (message.what) {
                START -> {
                    stopSession()
                    lifetime = FusionWindowLifetime()
                    client = message.replyTo
                    space = data.getInt("space")
                    args = data.getStringArray("args")
                    graphicsOverride = data.getString("graphicsOverride")
                    x11 = data.getBoolean("x11")
                    dpi = data.getInt("dpi", 96)
                }
                OUTPUT -> attach(data)
                HOST_OUTPUT -> {
                    val surface = data.getParcelable("surface", Surface::class.java)
                    try {
                        if (x11 && id != 0L)
                            Compositor.nativeHostWindow(id, surface, data.getInt("width"), data.getInt("height"))
                    } finally { surface?.release() }
                }
                CLOSE_WINDOW -> {
                    if (x11 && id != 0L) Compositor.nativeCloseToplevel(id)
                    else if (started && (!x11 || sceneVisible)) Compositor.nativeCloseFocusedToplevel()
                }
                SCENE -> if (drawing) {
                    if (message.arg1 == 0) Compositor.nativeSetCursorComposite(message.arg2 != 0)
                    else Compositor.nativeSendSceneInput(message.arg1, message.arg2, data.getInt("second"))
                }
                POINTER -> {
                    if (drawing && x11 && id != 0L)
                        Compositor.nativeHostInput(id, 0, message.arg1, data.getInt("x"), data.getInt("y"))
                    else if (drawing && (!x11 || sceneVisible)) Compositor.nativeSendPointer(message.arg1, data.getInt("x"), data.getInt("y"))
                }
                EDITABLE_HIT -> if (drawing && x11) {
                    val token = generation
                    val serial = message.arg1
                    x11Input?.hit(serial, data.getFloat("x"), data.getFloat("y")) { result ->
                        publishInput(token, EDITABLE_HIT, serial, result)
                    }
                }
                KEY -> {
                    if (drawing && x11 && id != 0L) Compositor.nativeHostInput(id, 1, message.arg1, message.arg2, 0)
                    else if (drawing && (!x11 || sceneVisible)) Compositor.nativeSendKey(message.arg1, message.arg2)
                }
                CLIPBOARD -> if (started) {
                    val text = data.getString("text", "")
                    if (x11) x11Input?.sendClipboard(text) else Compositor.setClipboardText(text)
                }
                TEXT -> {
                    val text = data.getString("text", "")
                    val preedit = message.arg1 != 0
                    if (x11) x11Input?.send(text, preedit)
                    else if (preedit) Compositor.preeditText(text)
                    else Compositor.commitText(text)
                }
                END -> stopSession()
                else -> return false
            }
        } catch (error: Exception) {
            notifyExit(error.message)
        } catch (error: LinkageError) {
            notifyExit(error.message)
        }
        return true
    }

    private fun attach(data: Bundle) {
        val surface = data.getParcelable("surface", Surface::class.java)
        if (surface == null) {
            detach()
            return
        }
        try {
            val command = args?.toList() ?: return
            if (x11) Os.setenv("NG_ADJACENT_X11_DIALOGS", "1", true) else Os.unsetenv("NG_ADJACENT_X11_DIALOGS")
            val width = data.getInt("width")
            val height = data.getInt("height")
            if (!started) {
                val directory = Files.createTempDirectory(cacheDir.toPath(), "wl-adjacent-").toFile()
                ensureWaylandKeymap(directory)
                socketDirectory = directory
                val libraries = applicationInfo.nativeLibraryDir
                System.load("$libraries/libwayland-server.so")
                Compositor.load("$libraries/libdroiddeckwayland.so")
                Compositor.nativeDialogBackground(FusionAppearance.chromeColor(FusionAppearance.isDark(this)))
                Compositor.nativeResizeOutput(width, height)
                Compositor.nativeSetSessionDpi(dpi)
                Compositor.nativeSetOutputRefreshRate(data.getFloat("refresh"))
                Compositor.nativeSetZeroCopy(true)
                Compositor.nativeStartWithSurface(surface, directory.path, null, null, libraries, true)
                started = true
            } else {
                Compositor.nativeResizeOutput(width, height)
                if (!drawing) Compositor.nativeSetSurface(surface)
            }
            if (!drawing) {
                drawing = true
                Compositor.nativeSetRenderOnCommit(true)
                Choreographer.getInstance().postVsyncCallback(this)
            }
            if (worker == null) launchClient(command, checkNotNull(socketDirectory))
        } finally {
            surface.release()
        }
    }

    private fun publishInput(token: Int, type: Int, active: Int, text: String? = null) {
        handler.post {
            if (generation != token) return@post
            val message = Message.obtain(null, type, active, 0)
            if (text != null) message.data.putString("text", text)
            send(client, message)
        }
    }

    private fun launchClient(command: List<String>, directory: File) {
        val token = generation
        val selected = space
        val useX11 = x11
        val override = graphicsOverride
        val density = dpi
        Compositor.setServerFrameListener { visible -> if (!useX11) publishInput(token, SERVER_FRAME, if (visible) 1 else 0) }
        Compositor.setMinimizeListener { publishInput(token, MINIMIZE, 0) }
        Compositor.setClipboardListener { text -> if (text.length <= 65536) publishInput(token, CLIPBOARD, 0, text) }
        Compositor.setTextFocusListener { active, _, _, _, _ ->
            if (!useX11) publishInput(token, TEXT_FOCUS, if (active) 1 else 0)
        }
        if (useX11) {
            try {
                x11Input = X11Input({ active -> publishInput(token, TEXT_FOCUS, if (active) 1 else 0) },
                    { text -> publishInput(token, CLIPBOARD, 0, text) })
            } catch (error: IOException) {
                Log.w("NGInput", "IBus bridge unavailable", error)
            }
        }
        val inputSocket = x11Input?.socketName
        worker = Thread({
            var failureKind = GuestExecution.Kind.START_FAILED
            val error = guestSlot.withLock {
                if (generation != token) return@Thread
                try {
                    val guest = LinuxSpace(this, selected)
                    SpaceAudio(this, guest, false).use { audio ->
                        val bridge = OpenTargetBridge(this, guest, directory)
                        val events = SpaceEvents(this, guest, false)
                        try {
                            val graphics = override?.takeIf { it in setOf("g2", "manet", "software") }
                                ?: graphicsMode(this, guest)
                            Fusion(guest, SpaceInitialization.driverPolicy, graphics).start(command, directory, false, useX11, inputSocket, density) {
                                FusionAppearance.environment(this, guest, directory).toMutableMap().apply {
                                    putAll(bridge.start())
                                    putAll(events.start())
                                    try { put("PULSE_SERVER", audio.start()) }
                                    catch (failure: IOException) { Log.w("NGMic", "Adjacent session audio unavailable", failure) }
                                }
                            }.use { process ->
                                failureKind = GuestExecution.Kind.INTERRUPTED
                                handler.post { if (generation == token) child = process else process.stop() }
                                readOutput(process, token)
                                val outcome = process.await()
                                Log.i("NGGuest", "FusionAdjacent ${guest.id()} $outcome")
                                if (!outcome.succeeded() && outcome.kind() != GuestExecution.Kind.STOPPED)
                                    "并排应用" + MainActivity.describeGuestOutcome(outcome) else null
                            }
                        } finally {
                            bridge.close()
                            events.close()
                        }
                    }
                } catch (failure: Exception) {
                    if (failure is InterruptedException) Thread.currentThread().interrupt()
                    Log.e("NGGuest", "FusionAdjacent $failureKind", failure)
                    failure.message
                }
            }
            handler.post { if (generation == token) notifyExit(error) }
        }, "fusion-adjacent-launch").also(Thread::start)
    }

    private fun readOutput(process: GuestExecution.Command, token: Int) {
        try {
            process.output().use { output ->
                if (packageName == "dev.asl.ng.acceptance")
                    output.bufferedReader().useLines { lines -> lines.forEach { Log.i("NGInput", it) } }
                else output.transferTo(OutputStream.nullOutputStream())
            }
        } catch (error: IOException) {
            if (generation == token) {
                Log.w("NGGuest", "Unable to read adjacent guest output", error)
                process.stop()
            }
        }
    }

    override fun onVsync(frame: Choreographer.FrameData) {
        if (!drawing) return
        if (x11 && frame.frameTimeNanos - lastHostPoll >= 60_000_000L) {
            lastHostPoll = frame.frameTimeNanos
            val current = Compositor.nativeHostIds()
            val decorations = IntArray(current.size) {
                Compositor.nativeHostFlags(current[it]) and X11Pane.LAYOUT_FLAGS
            }
            val scene = current.isEmpty() && Compositor.nativeHasMappedToplevels()
            if (!hostIds.contentEquals(current) || !hostDecorations.contentEquals(decorations) || scene != sceneVisible) {
                // 只在窗口列表变化时取尺寸。首帧还没映射的窗口留到下一轮，
                // 避免把 0 或分屏后反向配置的尺寸缓存为对话框原始大小。
                val sizes = LongArray(current.size) { Compositor.nativeHostSize(current[it], false) }
                if (sizes.all { (it shr 32) > 0 && it.toInt() > 0 }) {
                    hostIds = current
                    sceneVisible = scene
                    hostDecorations = decorations
                    val message = Message.obtain(null, WINDOWS)
                    message.data.putLongArray("ids", current)
                    message.data.putLongArray("sizes", sizes)
                    message.data.putBoolean("scene", scene)
                    message.data.putIntArray("decorations", decorations)
                    send(client, message)
                }
            }
        }
        if (child != null && frame.frameTimeNanos - lastWindowPoll >= 120_000_000L) {
            lastWindowPoll = frame.frameTimeNanos
            val mapped = if (x11) sceneVisible || hostIds.isNotEmpty() else Compositor.nativeHasMappedToplevels()
            if (lifetime.ended(mapped, frame.frameTimeNanos / 1_000_000L, false)) {
                notifyExit(null)
                return
            }
        }
        WaylandQaActivity.tagFrame(frame.preferredFrameTimeline.vsyncId)
        Compositor.nativeVsync(frame.frameTimeNanos)
        Choreographer.getInstance().postVsyncCallback(this)
    }

    private fun send(receiver: Messenger?, message: Message) {
        try { receiver?.send(message) } catch (_: RemoteException) { /* Owner has left. */ }
    }

    private fun notifyExit(error: String?) {
        val receiver = client
        stopSession()
        val response = Message.obtain(null, EXITED)
        response.data.putString("error", error)
        send(receiver, response)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val directory = socketDirectory ?: return
        if (started) Compositor.nativeDialogBackground(FusionAppearance.chromeColor(FusionAppearance.isDark(this)))
        try { FusionAppearance.update(this, directory) }
        catch (error: IOException) { Log.w("NGFusion", "Could not update adjacent appearance", error) }
    }

    private fun detach() {
        if (!drawing) return
        drawing = false
        Choreographer.getInstance().removeVsyncCallback(this)
        Compositor.nativeSetSurface(null)
    }

    private fun stopSession() {
        generation++
        Compositor.setClipboardListener(null)
        Compositor.setServerFrameListener(null)
        Compositor.setMinimizeListener(null)
        Compositor.setTextFocusListener(null)
        x11Input?.close()
        x11Input = null
        args = null
        client = null
        for (id in hostIds) Compositor.nativeHostWindow(id, null, 0, 0)
        hostIds = LongArray(0)
        sceneVisible = false
        hostDecorations = IntArray(0)
        detach()
        child?.stop()
        child = null
        worker = null
    }
}
