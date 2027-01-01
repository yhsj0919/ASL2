package dev.asl.ng

import android.view.InputDevice
import android.view.MotionEvent

// 只依赖 Android 的常量，来源判断和按键序列可在 JVM 上离线回归。
internal class FusionMouse(
    private val buttonState: Buttons = Buttons(),
    private val scene: (Int, Int, Int) -> Unit
) {
    companion object {
        // 外接触控板常用 SOURCE_MOUSE + TOOL_TYPE_FINGER。逐事件判断，避免鼠标
        // 插着时把屏幕触摸也变成鼠标。数位板可能同时带鼠标来源，笔仍走原通路。
        fun matches(source: Int, tool: Int): Boolean = when (tool) {
            MotionEvent.TOOL_TYPE_STYLUS, MotionEvent.TOOL_TYPE_ERASER -> false
            MotionEvent.TOOL_TYPE_MOUSE -> true
            else -> source and InputDevice.SOURCE_MOUSE == InputDevice.SOURCE_MOUSE
        }
    }

    // 同一个 Wayland seat 上两个 Android 窗口可以分别收到 DOWN 和 UP。
    // 共享快照，保留各自的事件出口，让副屏按下仍在副屏命中。
    class Buttons(var mask: Int = 0)

    // 部分实体鼠标按住时仍把事件发到起始窗口，且绝对坐标停在屏幕边缘。
    // 只在接缝处有持续相对位移时使用它，原本能送出越界坐标的输入保持原样。
    class Seam {
        private var last = Float.NaN
        private var virtual = Float.NaN
        fun reset() { last = Float.NaN; virtual = Float.NaN }
        fun move(x: Float, delta: Float, width: Int, otherWidth: Int, right: Boolean): Float {
            if (otherWidth <= 0 || x < 0f || x >= width) {
                reset()
                return x
            }
            val edge = if (right) width - 1f else 0f
            if (virtual.isNaN() && x == edge && last == edge && (if (right) delta > 0 else delta < 0))
                virtual = edge
            if (!virtual.isNaN()) {
                val dx = if (delta.isFinite() && delta != 0f) delta else x - last
                virtual = (virtual + dx).coerceIn(if (right) 0f else -otherWidth.toFloat(),
                    if (right) width + otherWidth - 1f else width - 1f)
            }
            last = x
            return if (virtual.isNaN()) x else virtual
        }
    }

    fun release() = update(0)

    // 同一次点击可同时经过触摸 DOWN/UP 和通用 BUTTON_PRESS/RELEASE。
    // 按快照差量转发，避免右键被附送左击，或松开组合键中的一个时结束全部拖动。
    fun buttons(action: Int, state: Int) {
        // 部分投屏端只送 DOWN/MOVE/UP，没有按钮位。保留这类单键点击和拖动。
        when (action) {
            MotionEvent.ACTION_DOWN -> update(if (state == 0) MotionEvent.BUTTON_PRIMARY else state)
            MotionEvent.ACTION_MOVE -> if (state != 0) update(state)
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> update(state)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> release()
        }
    }

    private fun update(state: Int) {
        val changed = buttonState.mask xor state
        buttonState.mask = state
        // Android 主、次、中、后退、前进键依次对应 evdev BTN_LEFT 到 BTN_EXTRA。
        for (index in 0..4) {
            val mask = 1 shl index
            if (changed and mask != 0) scene(3, 272 + index, if (state and mask != 0) 1 else 0)
        }
    }

    fun wheel(vertical: Float, horizontal: Float) {
        // 合成器 11 为物理滚轮，12 为手指滚动。Wayland 向下为正，每格 120。
        scene(11, (-120 * vertical).toInt(), (120 * horizontal).toInt())
    }
}
