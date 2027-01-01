package dev.asl.ng

import android.app.Activity
import android.os.Bundle
import android.view.*
import com.droiddeck.launcher.wayland.WaylandCompositor as Native
import dev.asl.ng.runtime.GuestOutput

// 第二个 KWin 顶层窗口属于同一个 Wayland 连接。显示器移除时只交还
// Surface，不能结束整个桌面或再启动一次 Plasma。
internal class DesktopPanel : Activity(), SurfaceHolder.Callback {
    companion object {
        var owner = java.lang.ref.WeakReference<KdeDesktopActivity>(null)
        // 快速换屏时旧 Activity 的销毁可能晚于新 Surface 的接管，不能解绑新屏。
        private var bound = java.lang.ref.WeakReference<DesktopPanel>(null)
    }
    internal var panelId = -1
    private lateinit var view: SurfaceView
    internal val panelWidth get() = if (::view.isInitialized && host != 0L) view.width else 0
    private var host = 0L
    private var currentMode: GuestOutput.Mode? = null
    private val bind = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed || owner.get()?.second !== this@DesktopPanel || !view.holder.surface.isValid) return
            val id = Native.nativeHostIds()?.firstOrNull { it == 2L } ?: 0L
            if (id == 0L) { view.postDelayed(this, 250); return }
            val size = view.holder.surfaceFrame
            host = id
            Native.nativeHostWindow(id, view.holder.surface, size.width(), size.height())
            bound = java.lang.ref.WeakReference(this@DesktopPanel)
            android.util.Log.i("NGWayland", "second host=$id output=$size")
        }
    }
    fun updateMode() {
        val output = display?.takeIf { it.isValid && it.displayId == panelId } ?: return
        val mode = ExternalDesktop.panelMode(this, output)
        if (mode == currentMode) return
        val old = currentMode
        currentMode = mode
        if (old?.width() != mode.width() || old.height() != mode.height())
            view.holder.setFixedSize(mode.width(), mode.height())
        owner.get()?.configurePanel(panelId, mode)
    }
    override fun onConfigurationChanged(config: android.content.res.Configuration) {
        super.onConfigurationChanged(config)
        updateMode()
    }
    fun dragFromMain(x: Float, y: Float): Boolean {
        if (host == 0L || view.width == 0 || view.height == 0) return false
        Native.nativeHostInput(host, 0, 1, (1920*x/view.width).toInt().coerceIn(0,1919),
            (1080*y/view.height).toInt().coerceIn(0,1079))
        return true
    }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val desktop = owner.get()
        panelId = display?.displayId ?: 0
        if (desktop == null || desktop.isDestroyed || panelId == 0) { finish(); return }
        desktop.second = this
        window?.apply {
            setDecorFitsSystemWindows(false)
            addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            attributes = attributes.apply {
                preferredDisplayModeId = GuestOutput.preferredMode(this@DesktopPanel.display!!,
                    FusionDisplay.readValue(desktop, "external-rate"))
            }
        }
        view = SurfaceView(this)
        updateMode()
        view.holder.addCallback(this)
        // 1920 × 1080 是输入协议的归一化坐标，合成器按当前 Surface 实际大小反变换。
        val touch = FusionTouch(view, { x,y,kind ->
            if (host != 0L && view.width > 0 && view.height > 0 &&
                !(kind == 1 && x < 0 && desktop.dragFromPanel(x, y)))
                Native.nativeHostInput(host, 0, kind, (1920*x/view.width).toInt(), (1080*y/view.height).toInt())
        }, { type,a,b ->
            // 副屏鼠标按下必须和刚发出的坐标使用同一输出。抬起由 seat 发给原抓取目标，
            // 即使此时副屏已移除也要送达。
            if (type == 3 && b != 0 && host != 0L) Native.nativeHostInput(host, type, a, b, 0)
            else if (type != 0) Native.nativeSendSceneInput(type,a,b)
        }, { _,_ -> }, desktop.desktopButtons, { -desktop.mainOutputWidth })
        view.setOnTouchListener { _,e -> if (FusionMouse.matches(e.source,e.getToolType(0))) touch.mouse(e) else touch.finger(e) }
        view.setOnGenericMotionListener { _,e -> touch.mouse(e) }
        setContentView(view)
        window?.insetsController?.hide(WindowInsets.Type.systemBars())
    }
    override fun dispatchKeyEvent(event: KeyEvent) = owner.get()?.dispatchKeyEvent(event) ?: super.dispatchKeyEvent(event)
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) owner.get()?.releaseMouseOutsideDesktop()
    }
    override fun onDestroy() {
        owner.get()?.let { if (it.second === this) it.second = null }
        super.onDestroy()
    }
    override fun surfaceCreated(holder: SurfaceHolder) = Unit
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        view.removeCallbacks(bind)
        view.post(bind)
    }
    override fun surfaceDestroyed(holder: SurfaceHolder) {
        view.removeCallbacks(bind)
        if (host != 0L && bound.get() === this) {
            bound.clear()
            Native.nativeHostWindow(host, null, 0, 0)
        }
        host = 0L
    }
}
