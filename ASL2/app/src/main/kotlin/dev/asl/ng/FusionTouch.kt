package dev.asl.ng

import android.content.Context
import android.system.Os
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.compose.runtime.*
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import top.yukonga.miuix.kmp.basic.Card
import androidx.compose.ui.platform.LocalContext
import java.io.File

internal enum class TouchMode(val label: String, val description: String) {
    // 沿用已保存的 DIRECT 名称。下面两种手动偏好只改变屏幕手势，外接鼠标始终独立。
    DIRECT("自动（直接触摸）", "手指点按、滑动滚动、长按拖动、双指轻点右键。使用外接鼠标时自动切换。"),
    TOUCHPAD("触摸板", "单指移动指针，轻点或双击，长按拖动。双指轻点右键、滑动滚动。"),
    MOUSE("鼠标模式", "单指点按或双击，直接拖动选择。双指轻点右键、滑动滚动。");

    companion object {
        private fun file(context: Context) = File(context.filesDir, "touch-mode")
        fun read(context: Context): TouchMode =
            file(context).takeIf { it.isFile }?.readText()?.let { value -> entries.firstOrNull { it.name == value } }
                ?: DIRECT

        fun save(context: Context, mode: TouchMode) {
            val pending = File.createTempFile("touch-mode-", ".tmp", context.filesDir)
            try {
                pending.writeText(mode.name)
                Os.rename(pending.path, file(context).path)
            } finally {
                pending.delete()
            }
        }
    }
}

@Composable
internal fun TouchModeSetting() {
    val context = LocalContext.current
    var active by remember { mutableStateOf(TouchMode.read(context)) }
    Card(Modifier.fillMaxWidth()) {
        Column {
            for (mode in TouchMode.entries) AssociationRow(
                title = mode.label,
                subtitle = mode.description,
                detail = if (mode == active) "已选" else "",
                selected = mode == active,
            ) {
                TouchMode.save(context, mode)
                active = mode
            }
        }
    }
}

internal class FusionTouch(private val view: View,
    private val pointerAt: (Float, Float, Int) -> Unit,
    private val scene: (Int, Int, Int) -> Unit,
    private val keyboard: (Float, Float) -> Unit,
    private val buttons: FusionMouse.Buttons = FusionMouse.Buttons(),
    private val adjacentWidth: (() -> Int)? = null
) {
    private val width get() = view.width
    private val height get() = view.height
    private val resources get() = view.resources
    private val context get() = view.context
    init {
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) = cancel()
        })
    }
    private fun pointer(event: MotionEvent, action: Int) = pointerAt(event.x,event.y,action)
    private var touchMode = TouchMode.DIRECT
    private var padX = Float.NaN
    private var padY = Float.NaN
    private var lastX = 0f
    private var padHasMoved = false
    private var gestureX = 0f
    private var gestureY = 0f
    private var centerStartX = 0f
    private var centerStartY = 0f
    private var held = false

    private val hold = Runnable {
        held = true
        scene(3, 272, 1)
    }

    private val mouse = FusionMouse(buttons, scene)
    private val seam = FusionMouse.Seam()

    fun cancel(releaseMouse: Boolean = true) {
        seam.reset()
        finishGesture()
        if (releaseMouse) mouse.release()
    }

    fun mouse(event: MotionEvent): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_CANCEL) {
            mouse.release()
            return true
        }
        if (action == MotionEvent.ACTION_HOVER_EXIT) return false
        if (action == MotionEvent.ACTION_DOWN) finishGesture()
        // Android 已绘制外接鼠标光标。离开手动触摸板模式时关闭客体的第二个光标。
        scene(0, 0, 0)
        if (adjacentWidth != null && buttons.mask != 0 &&
            (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP)) {
            val other = adjacentWidth()
            for (i in 0 until event.historySize)
                seam.move(event.getHistoricalX(i), event.getHistoricalAxisValue(MotionEvent.AXIS_RELATIVE_X, i),
                    width, kotlin.math.abs(other), other > 0)
            val x = seam.move(event.x, event.getAxisValue(MotionEvent.AXIS_RELATIVE_X), width, kotlin.math.abs(other), other > 0)
            pointerAt(x, event.y, 1)
        } else {
            if (action == MotionEvent.ACTION_DOWN) seam.reset()
            pointer(event, 1)
        }
        when (action) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> Unit
            MotionEvent.ACTION_SCROLL -> mouse.wheel(event.getAxisValue(MotionEvent.AXIS_VSCROLL),
                event.getAxisValue(MotionEvent.AXIS_HSCROLL))
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP,
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> mouse.buttons(action, event.buttonState)
            else -> return false
        }
        return true
    }

    private fun finishGesture() {
        view.removeCallbacks(hold)
        if (held) scene(3, 272, 0)
        if (scrolling) scene(12, 0, 0)
        held = false
        scrolling = false
        cancelledTap = true
    }

    private fun scroll(dx: Float, dy: Float) {
        val scale = 120f / (32 * resources.displayMetrics.density)
        val h = (dx * scale).toInt()
        val v = (dy * scale).toInt()
        if (h != 0 || v != 0) scene(12, v, h)
    }

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var lastY = 0f
    private var scrolling = false
    private var twoFingers = false
    private var cancelledTap = false

    fun finger(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                mouse.release()
                touchMode = TouchMode.read(context)
                downX = event.x
                downY = event.y
                lastY = downY
                finishGesture()
                lastX = downX
                view.postDelayed(hold, ViewConfiguration.getLongPressTimeout().toLong())
                scrolling = false
                twoFingers = false
                cancelledTap = false
                val touchpad = touchMode == TouchMode.TOUCHPAD
                scene(0, if (touchpad) 1 else 0, 0)
                padHasMoved = false
                if (touchpad) {
                    if (padX.isNaN()) padX = width / 2f
                    if (padY.isNaN()) padY = height / 2f
                    padX = padX.coerceIn(0f, width.toFloat())
                    padY = padY.coerceIn(0f, height.toFloat())
                    lastX = event.x
                    pointerAt(padX, padY, 1)
                } else {
                    pointer(event, 1)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                view.removeCallbacks(hold)
                if (event.pointerCount != 2 || held || scrolling || twoFingers || padHasMoved) {
                    finishGesture()
                    return true
                }
                twoFingers = true
                centerStartX = (event.getX(0) + event.getX(1)) / 2
                centerStartY = (event.getY(0) + event.getY(1)) / 2
                gestureX = centerStartX
                gestureY = centerStartY
            }
            MotionEvent.ACTION_MOVE -> {
                if (cancelledTap) return true
                if (twoFingers) {
                    if (event.pointerCount != 2) return true
                    val x = (event.getX(0) + event.getX(1)) / 2
                    val y = (event.getY(0) + event.getY(1)) / 2
                    if (!scrolling && kotlin.math.abs(x - centerStartX) <= touchSlop &&
                        kotlin.math.abs(y - centerStartY) <= touchSlop) return true
                    scrolling = true
                    scroll(gestureX - x, gestureY - y)
                    gestureX = x
                    gestureY = y
                    return true
                }
                val moved = kotlin.math.abs(event.y - downY) > touchSlop ||
                    kotlin.math.abs(event.x - downX) > touchSlop
                if (!held && !moved && !scrolling && !padHasMoved) return true
                view.removeCallbacks(hold)
                if (touchMode == TouchMode.TOUCHPAD) {
                    padHasMoved = true
                    padX = (padX + event.x - lastX).coerceIn(0f, width.toFloat())
                    padY = (padY + event.y - lastY).coerceIn(0f, height.toFloat())
                    pointerAt(padX, padY, 1)
                } else if (held || touchMode == TouchMode.MOUSE) {
                    if (!held) hold.run()
                    pointer(event, 1)
                } else {
                    scrolling = true
                    scroll(lastX - event.x, lastY - event.y)
                }
                lastX = event.x
                lastY = event.y
            }
            MotionEvent.ACTION_UP -> {
                if (!held && !scrolling && !cancelledTap && !padHasMoved) {
                    if (twoFingers) {
                        if (event.eventTime - event.downTime <= ViewConfiguration.getLongPressTimeout()) {

                            scene(3, 273, 1)
                            scene(3, 273, 0)
                        }
                    } else {

                        val x = if (touchMode == TouchMode.TOUCHPAD) padX else event.x
                        val y = if (touchMode == TouchMode.TOUCHPAD) padY else event.y
                        pointerAt(x, y, 0)
                        pointerAt(x, y, 2)
                        if (width > 0 && height > 0) keyboard(x / width, y / height)
                    }
                }
                finishGesture()
            }
            MotionEvent.ACTION_CANCEL -> finishGesture()
        }
        return true
    }

}
