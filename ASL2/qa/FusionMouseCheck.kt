package dev.asl.ng

import android.view.InputDevice
import android.view.MotionEvent

// 与 FusionMouse.kt 一起编译，编译时带 Android SDK 的 android.jar，运行只用 Kotlin/JVM。
fun main() {
    val finger = MotionEvent.TOOL_TYPE_FINGER
    check(!FusionMouse.matches(InputDevice.SOURCE_TOUCHSCREEN, finger))
    check(FusionMouse.matches(InputDevice.SOURCE_MOUSE, MotionEvent.TOOL_TYPE_MOUSE))
    check(FusionMouse.matches(InputDevice.SOURCE_MOUSE or InputDevice.SOURCE_TOUCHPAD, finger))
    check(!FusionMouse.matches(InputDevice.SOURCE_TOUCHSCREEN, finger))
    check(FusionMouse.matches(InputDevice.SOURCE_UNKNOWN, MotionEvent.TOOL_TYPE_MOUSE))
    check(!FusionMouse.matches(InputDevice.SOURCE_MOUSE or InputDevice.SOURCE_STYLUS, MotionEvent.TOOL_TYPE_STYLUS))
    check(!FusionMouse.matches(InputDevice.SOURCE_MOUSE, MotionEvent.TOOL_TYPE_ERASER))

    val messages = mutableListOf<Triple<Int, Int, Int>>()
    val mouse = FusionMouse { type, first, second -> messages.add(Triple(type, first, second)) }
    val left = MotionEvent.BUTTON_PRIMARY
    val right = MotionEvent.BUTTON_SECONDARY
    mouse.buttons(MotionEvent.ACTION_DOWN, right)
    mouse.buttons(MotionEvent.ACTION_BUTTON_PRESS, right)
    mouse.buttons(MotionEvent.ACTION_BUTTON_PRESS, right or left)
    mouse.buttons(MotionEvent.ACTION_BUTTON_RELEASE, left)
    mouse.buttons(MotionEvent.ACTION_BUTTON_RELEASE, 0)
    mouse.buttons(MotionEvent.ACTION_UP, 0)
    check(messages == listOf(Triple(3, 273, 1), Triple(3, 272, 1), Triple(3, 273, 0), Triple(3, 272, 0)))
    messages.clear()
    mouse.buttons(MotionEvent.ACTION_DOWN, 0)
    mouse.buttons(MotionEvent.ACTION_MOVE, 0)
    mouse.buttons(MotionEvent.ACTION_UP, 0)
    check(messages == listOf(Triple(3, 272, 1), Triple(3, 272, 0)))
    messages.clear()
    mouse.buttons(MotionEvent.ACTION_DOWN, MotionEvent.BUTTON_TERTIARY or MotionEvent.BUTTON_BACK or MotionEvent.BUTTON_FORWARD)
    mouse.buttons(MotionEvent.ACTION_CANCEL, 0)
    mouse.release()
    mouse.wheel(1f, -0.5f)
    check(messages == listOf(Triple(3, 274, 1), Triple(3, 275, 1), Triple(3, 276, 1),
        Triple(3, 274, 0), Triple(3, 275, 0), Triple(3, 276, 0), Triple(11, -120, -60)))
    // 两侧窗口的 MOVE 快照不能重复按下，另一侧的 UP 也必须送达。
    messages.clear()
    val buttons = FusionMouse.Buttons()
    val primary = FusionMouse(buttons) { t, a, b -> messages.add(Triple(t,a,b)) }
    val panel = FusionMouse(buttons) { t, a, b -> messages.add(Triple(t,a,b)) }
    primary.buttons(MotionEvent.ACTION_DOWN, left)
    panel.buttons(MotionEvent.ACTION_MOVE, left)
    panel.buttons(MotionEvent.ACTION_UP, 0)
    panel.buttons(MotionEvent.ACTION_DOWN, 0)
    primary.buttons(MotionEvent.ACTION_MOVE, 0)
    primary.buttons(MotionEvent.ACTION_UP, 0)
    check(messages == List(2) { listOf(Triple(3, 272, 1), Triple(3, 272, 0)) }.flatten())
    val seam = FusionMouse.Seam()
    check(seam.move(3407f, 5f, 3408, 1920, true) == 3407f)
    check(seam.move(3407f, 10f, 3408, 1920, true) == 3417f)
    check(seam.move(3407f, 0f, 3408, 1920, true) == 3417f)
    check(seam.move(4500f, 0f, 3408, 1920, true) == 4500f)
    check(seam.move(0f, -2f, 1920, 3408, false) == 0f)
    check(seam.move(0f, -5f, 1920, 3408, false) == -5f)
    check(seam.move(0f, -5f, 1920, 0, false) == 0f)
    println("FusionMouse PASS")
}
