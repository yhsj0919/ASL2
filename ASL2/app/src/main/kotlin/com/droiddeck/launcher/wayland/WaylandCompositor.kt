package com.droiddeck.launcher.wayland

import android.view.Surface
import java.util.function.Consumer

object WaylandCompositor {
    @JvmStatic fun load(path: String) { System.load(path) }

    @JvmStatic external fun nativeStartWithSurface(surface: Surface?, runtime: String?, driver: String?, library: String?, nativeLibDir: String?, fallback: Boolean)
    @JvmStatic external fun nativeSetSurface(surface: Surface?)
    @JvmStatic external fun nativeResizeOutput(width: Int, height: Int)
    @JvmStatic external fun nativeSetResizeCacheAllowed(allowed: Boolean)
    // 累计有新画面且完成合成的帧间隔数。不能用 Android UI 的刷新回调代替客体帧率。
    @JvmStatic external fun nativeHudFrameTimes(out: FloatArray): Long
    @Volatile var compositorGpu: String? = null
        private set
    @JvmStatic external fun nativeSetSessionDpi(dpi: Int)
    @JvmStatic external fun nativeSetOutputRefreshRate(hz: Float)
    // 只影响主直出层的 SurfaceControl 刷新偏好，0 撤回偏好。
    @JvmStatic external fun nativeSetLayerFrameRate(hz: Float)
    @JvmStatic external fun nativeSetRenderOnCommit(enabled: Boolean)
    @JvmStatic external fun nativeSetZeroCopy(enabled: Boolean)
    @JvmStatic external fun nativeSetDesktopDirect(enabled: Boolean)
    @JvmStatic external fun nativeSetHdrRequest(mode: Int, source: String?, dxvkHdr: Boolean, zeroCopyForced: Boolean)
    @JvmStatic external fun nativeSetHdrDisplay(displayId: Int, name: String?, formats: String?, hdr10: Boolean, maxLuminance: Float, maxAverageLuminance: Float, minLuminance: Float, hdrSdrRatioAvailable: Boolean, hdrSdrRatio: Float, apiLevel: Int)
    @JvmStatic external fun nativeSetHdrOutput(enabled: Boolean)
    @JvmStatic external fun nativeSetWideColorOutput(enabled: Boolean)
    @JvmStatic external fun nativeVsync(nanos: Long)
    @JvmStatic external fun nativeSetCursorComposite(enabled: Boolean)
    @JvmStatic external fun nativeSendPointer(action: Int, x: Int, y: Int)
    @JvmStatic external fun nativeSendSceneInput(type: Int, first: Int, second: Int)
    @JvmStatic external fun nativeSendKey(key: Int, pressed: Int)
    @JvmStatic external fun nativeCloseFocusedToplevel()
    @JvmStatic external fun nativeHasMappedToplevels(): Boolean
    @JvmStatic external fun nativeHostIds(): LongArray
    @JvmStatic external fun nativeHostFlags(id: Long): Int
    @JvmStatic external fun nativeDialogBackground(color: Int)
    @JvmStatic external fun nativeHostNeedsControls(id: Long): Boolean
    @JvmStatic external fun nativeHostIsDialog(id: Long): Boolean
    @JvmStatic external fun nativeHostPresented(id: Long): Boolean
    @JvmStatic external fun nativeHostSize(id: Long, minimum: Boolean): Long
    @JvmStatic external fun nativeHostTitle(id: Long): ByteArray?
    @JvmStatic external fun nativeHostWindow(id: Long, surface: Surface?, width: Int, height: Int)
    @JvmStatic external fun nativeHostInput(id: Long, type: Int, a: Int, b: Int, c: Int)
    @JvmStatic external fun nativeCloseToplevel(id: Long): Boolean
    @JvmStatic external fun nativeRequestStop(): Boolean
    @JvmStatic external fun nativeFinish()
    @JvmStatic private fun onFirstFramePresented() { firstFrameListener?.run() }
    @JvmStatic private fun onGameSurface(title: String?, gpu: String?) {
        compositorGpu = gpu?.takeIf { it.isNotBlank() }
    }
    @Volatile internal var frameListener: Runnable? = null
    @JvmStatic private fun onGameFrame() { frameListener?.run() }
    @JvmStatic private fun onCompositorFrame() { frameListener?.run() }
    @JvmStatic private fun onGameProgram(pid: Int, name: String?) = Unit
    @JvmStatic private fun onPointerLock(locked: Boolean, x: Int, y: Int) = Unit
    @JvmStatic private external fun nativeSetClipboardText(utf8: ByteArray)
    @JvmStatic private external fun nativeTextInputCommit(utf8: ByteArray)
    @JvmStatic private external fun nativeTextInputPreedit(utf8: ByteArray, cursorBegin: Int, cursorEnd: Int)
    @JvmStatic private fun onOverlayPlanes(count: Int) = Unit
    @JvmStatic private fun onRefreshTarget(hz: Int, fps: Int) = Unit
    @JvmStatic private fun onContentRate(fps: Int) = Unit

    fun interface ClipboardListener { fun onText(text: String) }
    fun interface TextFocusListener { fun onTextFocus(active: Boolean, x: Int, y: Int, width: Int, height: Int) }
    @Volatile private var clipboardListener: ClipboardListener? = null
    @Volatile private var textFocusListener: TextFocusListener? = null
    @Volatile private var minimizeListener: Runnable? = null
    @Volatile private var serverFrameListener: Consumer<Boolean>? = null
    @Volatile private var firstFrameListener: Runnable? = null

    @JvmStatic fun setClipboardListener(listener: ClipboardListener?) { clipboardListener = listener }
    @JvmStatic fun setTextFocusListener(listener: TextFocusListener?) { textFocusListener = listener }
    @JvmStatic fun setMinimizeListener(listener: Runnable?) { minimizeListener = listener }
    @JvmStatic fun setServerFrameListener(listener: Consumer<Boolean>?) { serverFrameListener = listener }
    @JvmStatic fun setFirstFrameListener(listener: Runnable?) { firstFrameListener = listener }
    @JvmStatic fun setClipboardText(text: String) { nativeSetClipboardText(text.toByteArray()) }
    @JvmStatic fun commitText(text: String) { nativeTextInputCommit(text.toByteArray()) }
    @JvmStatic fun preeditText(text: String) {
        val bytes = text.toByteArray()
        nativeTextInputPreedit(bytes, bytes.size, bytes.size)
    }

    @JvmStatic private fun onClipboardText(utf8: ByteArray?) {
        if (utf8 != null) clipboardListener?.onText(utf8.toString(Charsets.UTF_8))
    }
    @JvmStatic private fun onServerFrame(visible: Boolean) { serverFrameListener?.accept(visible) }
    @JvmStatic private fun onMinimizeRequested() { minimizeListener?.run() }
    @JvmStatic private fun onTextInput(active: Boolean, text: String?, a: Int, b: Int, c: Int, d: Int) {
        textFocusListener?.onTextFocus(active, a, b, c, d)
    }
}
