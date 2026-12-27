package dev.asl.ng

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import android.graphics.Bitmap
import kotlin.math.roundToInt

internal data class TrayItem(val bus: LinuxNotifications, val id: String, val desktop: String,
    val name: String, val bitmap: Bitmap?)

/** The Android overlay is shared, but each icon belongs to one user and one session bus. */
internal object DesktopTrayOverlay {
    private val items = mutableMapOf<LinuxNotifications, List<TrayItem>>()
    private var view: ScrollView? = null
    private var windowManager: WindowManager? = null
    private var popup: PopupWindow? = null

    fun sync(app: Context, bus: LinuxNotifications, current: Collection<TrayItem>) {
        val next = if (bus.overlayEnabled()) ArrayList(current) else emptyList<TrayItem>()
        if (next.isEmpty()) {
            if (items.remove(bus) == null) return
        } else {
            items[bus] = next
        }
        refresh(app)
    }

    fun refresh(app: Context) {
        val visible = items.filterKeys { it.overlayEnabled() }.values.flatten()
        if (visible.isEmpty()) dismiss() else show(app, visible)
    }

    private fun show(app: Context, apps: List<TrayItem>) {
        if (apps.isEmpty() || !Settings.canDrawOverlays(app)) return
        val display = app.getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY) ?: return
        val windowContext = app.createDisplayContext(display)
            .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        val manager = windowContext.getSystemService(WindowManager::class.java) ?: return
        val entries = LinearLayout(windowContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(6), dp(4), dp(6))
            background = GradientDrawable().apply {
                setColor(if (isDark(windowContext)) Color.rgb(38, 40, 46) else Color.rgb(248, 249, 251))
                cornerRadii = floatArrayOf(dp(18).toFloat(), dp(18).toFloat(), 0f, 0f, 0f, 0f,
                    dp(18).toFloat(), dp(18).toFloat())
            }
        }
        val scroll = object : ScrollView(windowContext) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val height = (resources.displayMetrics.heightPixels * 0.65).roundToInt()
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST))
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            addView(entries)
        }
        for (application in apps) {
            val icon = ImageButton(windowContext).apply {
                contentDescription = "${application.name} 托盘"
                tooltipText = contentDescription
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                setPadding(dp(11), dp(11), dp(11), dp(11))
                setBackgroundColor(Color.TRANSPARENT)
                val bitmap = application.bitmap
                if (bitmap == null) setImageResource(android.R.drawable.ic_menu_view) else setImageBitmap(bitmap)
                setOnClickListener {
                    popup?.dismiss()
                    application.bus.showWindow(application, false)
                }
                setOnLongClickListener { showMenu(this, application) }
                setOnContextClickListener { showMenu(this, application) }
            }
            entries.addView(icon, LinearLayout.LayoutParams(entries.dp(48), entries.dp(48)))
        }
        val parameters = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            title = "ASL 桌面悬浮托盘"
        }
        dismiss()
        try {
            manager.addView(scroll, parameters)
            view = scroll
            windowManager = manager
        } catch (error: SecurityException) {
            android.util.Log.w("ASL", "Desktop tray overlay permission unavailable", error)
        } catch (error: WindowManager.BadTokenException) {
            android.util.Log.w("ASL", "Desktop tray overlay could not be attached", error)
        }
    }

    private fun showMenu(anchor: View, application: TrayItem): Boolean {
        if (!anchor.isAttachedToWindow || !application.bus.overlayEnabled()) return false
        popup?.dismiss()
        val context = anchor.context
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(5), 0, dp(5))
        }
        val menu = PopupWindow(actions, anchor.dp(168), WindowManager.LayoutParams.WRAP_CONTENT, true)
        menu.setBackgroundDrawable(GradientDrawable().apply {
            setColor(if (isDark(context)) Color.rgb(38, 40, 46) else Color.rgb(248, 249, 251))
            cornerRadius = anchor.dp(16).toFloat()
        })
        menu.elevation = anchor.dp(6).toFloat()
        menu.isOutsideTouchable = true
        menu.inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
        menu.setOnDismissListener { if (popup === menu) popup = null }
        fun add(label: String, action: () -> Unit) {
            actions.addView(menuAction(context, label) {
                menu.dismiss()
                action()
            })
        }
        add("打开窗口") { application.bus.showWindow(application, false) }
        add("显示托盘") { application.bus.activate(application, false) }
        add("托盘菜单") { application.bus.activate(application, true) }
        add("关闭运行窗口") { application.bus.showWindow(application, true) }
        try {
            menu.showAsDropDown(anchor, -anchor.width - anchor.dp(8), -anchor.height, Gravity.END)
            popup = menu
        } catch (error: WindowManager.BadTokenException) {
            android.util.Log.w("ASL", "Desktop tray menu could not be attached", error)
            return false
        }
        return true
    }

    private fun menuAction(context: Context, label: String, action: () -> Unit) = TextView(context).apply {
        text = label
        textSize = 14f
        setTextColor(if (isDark(context)) Color.WHITE else Color.rgb(28, 30, 35))
        minHeight = dp(46)
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(14), 0, dp(14), 0)
        setOnClickListener { action() }
    }

    private fun dismiss() {
        popup?.dismiss()
        popup = null
        view?.let { if (it.isAttachedToWindow) windowManager?.removeView(it) }
        view = null
        windowManager = null
    }

    private fun isDark(context: Context) =
        context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    private fun android.view.View.dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
}
