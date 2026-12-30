package dev.asl.ng

import kotlin.math.abs

// 仅需 X11Pane.kt 和本文件。窗口尺寸均为 Android 视图像素。
private fun X11Pane.Bounds.checkRect(x: Int, y: Int, w: Int, h: Int) {
    check(left == x && top == y && width == w && height == h) {
        "期望 ($x, $y) $w × $h，实际 $this"
    }
}

private fun X11Pane.Bounds.checkCentered(w: Int, h: Int) {
    check(width in 1..w && height in 1..h) { this }
    // 奇数像素无法均分时允许两侧相差一个像素。
    check(abs(2 * left + width - w) <= 1 && abs(2 * top + height - h) <= 1) { this }
}

fun main() {
    val first = X11Pane.Window(11L, 800, 600, 0)
    val second = X11Pane.Window(22L, 900, 500, 1)
    val open = X11Pane.Window(33L, 1200, 800, 2)
    val confirm = X11Pane.Window(44L, 420, 240, 3)
    check(!first.dialog && !first.serverFrame && !second.dialog && second.serverFrame)
    check(open.dialog && !open.serverFrame && confirm.dialog && confirm.serverFrame)
    val pane = X11Pane()

    // 一个全屏主窗打开文件时保持原尺寸，对话框不占第二列。
    pane.sync(listOf(first))
    check(pane.active == first.id)
    pane.layout(1701, 1001, true).getValue(first.id).checkRect(0, 0, 1701, 1001)
    pane.sync(listOf(first, open))
    val single = pane.layout(1701, 1001, true)
    check(single.keys == setOf(first.id, open.id))
    single.getValue(first.id).checkRect(0, 0, 1701, 1001)
    single.getValue(open.id).checkRect(250, 100, 1200, 800)
    check(pane.active == open.id && !pane.select(first.id))
    pane.sync(listOf(first))
    check(pane.active == first.id)

    // 两个编辑器独立平铺。打开、关闭嵌套对话框后，焦点回到原先点选的第一个编辑器。
    pane.sync(listOf(first, second))
    val pair = pane.layout(1600, 1000, true)
    pair.getValue(first.id).checkRect(0, 0, 800, 1000)
    pair.getValue(second.id).checkRect(800, 0, 800, 1000)
    val odd = pane.layout(1601, 1001, true)
    odd.getValue(first.id).checkRect(0, 0, 800, 1001)
    odd.getValue(second.id).checkRect(800, 0, 801, 1001)
    check(pane.select(first.id))
    pane.sync(listOf(first, second))
    check(pane.active == first.id)
    pane.sync(listOf(first, second, open))
    check(pane.active == open.id)
    pane.sync(listOf(first, second, open, confirm))
    check(!pane.select(first.id) && !pane.select(second.id) && !pane.select(open.id))
    check(pane.active == confirm.id && pane.select(confirm.id))
    val nested = pane.layout(1600, 1000, true)
    check(nested.size == 4)
    for (id in pair.keys) check(nested.getValue(id) == pair.getValue(id))
    nested.getValue(open.id).checkRect(200, 100, 1200, 800)
    nested.getValue(confirm.id).checkRect(590, 380, 420, 240)
    pane.sync(listOf(first, second, open))
    check(pane.active == open.id && !pane.select(second.id))
    pane.sync(listOf(first, second))
    check(pane.active == first.id)
    check(pane.select(second.id))
    pane.sync(listOf(first, second, open))
    pane.sync(listOf(first, open))
    pane.sync(listOf(first))
    check(pane.active == first.id)

    // 分屏里只按本侧可用区域缩放，来回变化时不得累积缩放或裁掉底部操作。
    pane.sync(listOf(first, open))
    val narrow = pane.layout(501, 901, false)
    narrow.getValue(first.id).checkRect(0, 0, 501, 901)
    narrow.getValue(open.id).apply {
        checkCentered(501, 901)
        check(width == 501 && height == 334) { this }
    }
    pane.layout(1101, 401, true).getValue(open.id).apply {
        checkCentered(1101, 401)
        check(height == 401 && width in 601..602) { this }
    }
    check(pane.layout(1701, 1001, true) == single)
    val other = X11Pane()
    other.sync(listOf(first, second))
    check(other.select(first.id) && other.active == first.id && pane.active == open.id)
    val stacked = other.layout(500, 900, false)
    stacked.getValue(first.id).checkRect(0, 0, 500, 450)
    stacked.getValue(second.id).checkRect(0, 450, 500, 450)

    // 启动时可能只映射对话框，没有可以参与平铺的主窗口。
    val startup = X11Pane()
    startup.sync(listOf(confirm))
    check(startup.active == confirm.id)
    check(startup.layout(0, 601, true).isEmpty())
    startup.layout(801, 601, true).getValue(confirm.id).checkRect(190, 180, 420, 240)
    val transparent = confirm.copy(flags = 10)
    check(transparent.dialog && !transparent.serverFrame && transparent.margin == 48)
    check(transparent.needsNewOutput(2) && !transparent.needsNewOutput(11))
    check((15 and X11Pane.LAYOUT_FLAGS) == 11)
    startup.sync(listOf(transparent))
    val content = startup.layout(801, 601, true).getValue(transparent.id)
    content.output(transparent.margin).checkRect(142, 132, 516, 336)
    content.checkRect(190, 180, 420, 240)
    startup.layout(420, 240, false).getValue(transparent.id).output(48).checkRect(-48, -48, 516, 336)
    startup.sync(emptyList())
    check(startup.active == 0L && !startup.select(confirm.id) && startup.layout(801, 601, true).isEmpty())
    println("PASS X11 主窗平铺、对话框覆盖、焦点恢复、分屏和等比缩放")
}
