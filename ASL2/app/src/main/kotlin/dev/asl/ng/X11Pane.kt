package dev.asl.ng

import kotlin.math.roundToInt

/** 一个融合应用区域内的 X11 顶层。左右两侧各自维护布局和输入焦点。 */
internal class X11Pane {
    companion object {
        // nativeHostFlags 位 4 是瞬时呈现状态，不参与布局。
        const val LAYOUT_FLAGS = 1 or 2 or 8
        const val MARGIN_PX = 48 // 与合成器 ng_dialog_margin 的输出像素一致。
    }
    data class Window(val id: Long, val width: Int, val height: Int, var flags: Int) {
        val dialog get() = flags and 2 != 0
        // 对话框决定布局和焦点。是否自绘标题栏由另一位独立表达。
        val serverFrame get() = flags and 1 != 0
        val margin get() = if (flags and 8 != 0) MARGIN_PX else 0
        fun needsNewOutput(nextFlags: Int) = (flags xor nextFlags) and 8 != 0
    }
    data class Bounds(val left: Int, val top: Int, val width: Int, val height: Int) {
        // 只扩展透明输出。标题栏、触控焦点和应用保存的尺寸都沿用内容区域。
        fun output(margin: Int) = if (margin == 0) this else
            Bounds(left - margin, top - margin, width + 2 * margin, height + 2 * margin)
    }

    private var roots = emptyList<Long>()
    private var dialogs = emptyList<Window>()
    private var selected = 0L
    val active get() = dialogs.lastOrNull()?.id ?: selected

    // 合成器快照顺序会随焦点变化。调用方按 Android 窗口的创建顺序传入。
    // 弹窗暂时接管输入，不改写主窗口选择，关闭后自然回到原文稿。
    fun sync(windows: Collection<Window>) {
        val current = windows.filterNot { it.dialog }.map { it.id }
        dialogs = windows.filter { it.dialog }
        selected = current.lastOrNull { it !in roots } ?: selected.takeIf { it in current }
            ?: current.lastOrNull() ?: 0L
        roots = current
    }

    fun acceptsInput(id: Long) = if (dialogs.isEmpty()) id in roots else id == active

    fun select(id: Long): Boolean {
        if (!acceptsInput(id)) return false
        if (dialogs.isEmpty()) selected = id
        return true
    }

    fun layout(width: Int, height: Int, twoColumns: Boolean): Map<Long, Bounds> = buildMap {
        if (width <= 0 || height <= 0) return@buildMap
        val columns = if (twoColumns && roots.size > 1) 2 else 1
        val rows = (roots.size + columns - 1) / columns
        roots.forEachIndexed { index, id ->
            val col = index % columns
            val row = index / columns
            val left = col * width / columns
            val top = row * height / rows
            put(id, Bounds(left, top, (col + 1) * width / columns - left, (row + 1) * height / rows - top))
        }
        // Qt 的文件对话框也可能是独立 Surface。按初次映射尺寸等比缩小，
        // 不参与平铺，避免把主窗口也配置成半屏、再由应用记住错误尺寸。
        for (dialog in dialogs) {
            val scale = minOf(1f, width.toFloat() / dialog.width, height.toFloat() / dialog.height)
            val w = (dialog.width * scale).roundToInt().coerceIn(1, width)
            val h = (dialog.height * scale).roundToInt().coerceIn(1, height)
            put(dialog.id, Bounds((width - w) / 2, (height - h) / 2, w, h))
        }
    }
}
