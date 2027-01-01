package dev.asl.ng

import androidx.activity.ComponentActivity
import android.os.Bundle
import android.system.Os
import android.util.Log
import android.view.Choreographer
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.droiddeck.launcher.wayland.WaylandCompositor
import dev.asl.ng.runtime.GuestFramePacer
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** wl_keyboard.keymap includes the terminating NUL in the advertised size. */
internal fun android.content.Context.ensureWaylandKeymap(directory: File) {
    val target = File(directory, "keymap.xkb").toPath()
    if (Files.isRegularFile(target)) return
    val staged = Files.createTempFile(directory.toPath(), ".keymap-", ".tmp")
    try {
        val data = assets.open("keymap.xkb").use { it.readBytes() }
        require(data.isNotEmpty())
        Files.newOutputStream(staged).use { output ->
            output.write(data)
            if (data.last() != 0.toByte()) output.write(0)
        }
        Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE)
    } finally {
        Files.deleteIfExists(staged)
    }
}

abstract class WaylandActivity : ComponentActivity(), SurfaceHolder.Callback, Choreographer.VsyncCallback {
    private companion object {
        // One native compositor per process. Reattachment replaces only its Android output.
        private lateinit var socketDirectory: File
        private var started = false
        private var owner: WaylandActivity? = null

        private fun prepareSocketDirectory(cache: File) {
            if (!::socketDirectory.isInitialized) {
                socketDirectory = Files.createTempDirectory(cache.toPath(), "wl-").toFile()
            }
        }
    }

    @JvmField protected var running = false
    private var desktopPacer: GuestFramePacer? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val acceptance = packageName == "dev.asl.ng.acceptance"
        if (this is WaylandQaActivity && !acceptance) {
            finish()
            return
        }
        try {
            prepareSocketDirectory(cacheDir)
            ensureWaylandKeymap(socketDirectory)
            if (acceptance) Os.setenv("NG_PRESENT_FENCE_TRACE", "1", true)
            if (acceptance && nestedOutput()) Os.setenv("NG_GBM_BUFFER_TRACE", "1", true)
            val nativeDir = applicationInfo.nativeLibraryDir
            System.load("$nativeDir/libwayland-server.so")
            WaylandCompositor.load("$nativeDir/libdroiddeckwayland.so")
        } catch (error: Exception) {
            failCompositor(error)
            return
        } catch (error: LinkageError) {
            failCompositor(error)
            return
        }
        val view = createRenderSurface()
        view.holder.addCallback(this)
        installView(view)
    }

    private fun failCompositor(error: Throwable) {
        Log.e("NGWayland", "Unable to initialize compositor", error)
        finish()
    }

    protected open fun createRenderSurface() = SurfaceView(this)
    protected open fun nestedOutput() = false
    protected open fun sessionDpi() = 96
    protected open fun installView(view: SurfaceView) { setContentView(view) }
    protected open fun connected(dir: File) = Unit

    override fun surfaceCreated(holder: SurfaceHolder) = Unit

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        desktopPacer?.onActivity()
        if (nestedOutput() && packageName == "dev.asl.ng.acceptance")
            Log.i("NGWayland", "screen=${display?.displayId} output=${width}x$height dpi=${sessionDpi()} hz=${display?.refreshRate}")
        WaylandCompositor.nativeResizeOutput(width, height)
        if (running) {
            if (nestedOutput()) display?.let { WaylandCompositor.nativeSetOutputRefreshRate(it.refreshRate) }
            return
        }
        WaylandCompositor.nativeSetSessionDpi(sessionDpi())
        WaylandCompositor.nativeSetOutputRefreshRate(display!!.refreshRate)
        WaylandCompositor.nativeSetZeroCopy(true)
        // 安卓可能缓存已结束桌面的进程。新会话需要重新协商输出，普通
        // Surface 重建仍沿用原会话，不能把正在运行的两个输出重新编号。
        if (this is KdeDesktopActivity) prepareOutputs(started)
        if (!started) {
            // 每个合成器进程独占一个显示类型。只在启动线程前设置，重连沿用原状态。
            WaylandCompositor.nativeSetDesktopDirect(nestedOutput())
            WaylandCompositor.nativeStartWithSurface(holder.surface, socketDirectory.path,
                null, null, applicationInfo.nativeLibraryDir, true)
            started = true
        } else {
            WaylandCompositor.nativeSetSurface(holder.surface)
        }
        owner = this
        if (nestedOutput()) {
            val clock = GuestFramePacer(this)
            desktopPacer = clock
            WaylandCompositor.frameListener = Runnable { clock.onActivity() }
        }
        WaylandCompositor.nativeSetRenderOnCommit(true)
        running = true
        connected(socketDirectory)
        Log.i("NGWayland", "socket=${File(socketDirectory, "wayland-0")}")
        Choreographer.getInstance().postVsyncCallback(this)
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        desktopPacer?.onActivity()
    }

    override fun onVsync(data: Choreographer.FrameData) {
        if (!running || owner !== this) return
        val clock = desktopPacer
        WaylandQaActivity.tagFrame(if (clock?.scheduleNext() == true) 0L else data.preferredFrameTimeline.vsyncId)
        WaylandCompositor.nativeVsync(data.frameTimeNanos)
        if (clock == null) Choreographer.getInstance().postVsyncCallback(this)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (!running) return
        running = false
        desktopPacer?.stop() ?: Choreographer.getInstance().removeVsyncCallback(this)
        desktopPacer = null
        if (owner === this) {
            WaylandCompositor.frameListener = null
            owner = null
            // 合成器可跨会话复用，上一套扩展桌面的偏好不能留给单屏。
            if (this is KdeDesktopActivity) WaylandCompositor.nativeSetLayerFrameRate(0f)
            WaylandCompositor.nativeSetSurface(null)
        }
    }
}

class WaylandQaActivity : WaylandActivity() {
    companion object {
        @JvmStatic external fun tagFrame(id: Long)
    }
}
