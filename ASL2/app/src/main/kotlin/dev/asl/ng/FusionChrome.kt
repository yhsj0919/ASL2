package dev.asl.ng

import android.app.Activity
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.math.roundToInt

internal object FusionChrome {
    private const val DISABLED = "automatic-close-button-disabled"

    @JvmStatic fun closeEnabled(activity: Activity) = !File(activity.filesDir, DISABLED).isFile

    @JvmStatic
    @Throws(IOException::class)
    fun setCloseEnabled(activity: Activity, enabled: Boolean) {
        val path = File(activity.filesDir, DISABLED).toPath()
        if (enabled) Files.deleteIfExists(path) else if (!Files.exists(path)) Files.createFile(path)
    }

    @JvmStatic
    fun controls(activity: Activity) = LinearLayout(activity).apply {
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
        visibility = View.GONE
    }

    @JvmStatic
    fun update(activity: Activity, controls: LinearLayout, visible: Boolean, dialog: Boolean,
               minimize: Runnable?, maximize: Runnable?, close: Runnable) {
        controls.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) return
        controls.removeAllViews()
        controls.setBackgroundColor(FusionAppearance.chromeColor(FusionAppearance.isDark(activity)))
        fun add(label: String, glyph: Int, action: Runnable) {
            controls.addView(button(activity, label, glyph, action),
                LinearLayout.LayoutParams(dp(activity, if (dialog) 40 else 48), dp(activity, if (dialog) 28 else 40)))
        }
        if (dialog && maximize != null) add("最大化/还原", 2, maximize)
        if (!dialog && minimize != null) add("最小化", 0, minimize)
        if (dialog || closeEnabled(activity)) add("关闭", 1, close)
    }

    @JvmStatic
    fun button(activity: Activity, label: String, glyph: Int, action: Runnable) = ImageButton(activity).apply {
        contentDescription = label
        val background = TypedValue()
        activity.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, background, true)
        if (background.resourceId != 0) setBackgroundResource(background.resourceId)
        setImageDrawable(icon(activity, glyph))
        setOnClickListener { action.run() }
    }

    @JvmStatic
    fun icon(activity: Activity, glyph: Int): Drawable = ControlIcon(glyph,
        if (FusionAppearance.isDark(activity)) 0xfff5f5f5.toInt() else 0xff1a1a1a.toInt(), dp(activity, 18))

    @JvmStatic
    fun refresh(activity: Activity, controls: LinearLayout) {
        controls.setBackgroundColor(FusionAppearance.chromeColor(FusionAppearance.isDark(activity)))
        for (index in 0 until controls.childCount) {
            val button = controls.getChildAt(index) as? ImageButton ?: continue
            val current = button.drawable as? ControlIcon ?: continue
            button.setImageDrawable(icon(activity, current.glyph))
        }
    }

    @JvmStatic
    fun confirmClose(activity: Activity, title: CharSequence, minimize: Runnable, close: Runnable) {
        WindowMenu.show(activity, SpaceDialog("关闭 $title？", "回到后台会保留当前窗口和应用状态。",
            listOf(HomeAction("回到后台", minimize), HomeAction("关闭应用", close))))
    }

    @JvmStatic fun dp(activity: Activity, value: Int) = (value * activity.resources.displayMetrics.density).roundToInt()

    private class ControlIcon(val glyph: Int, color: Int, private val size: Int) : Drawable() {
        private val brush = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            strokeWidth = 1.7f
            strokeCap = Paint.Cap.ROUND
        }

        override fun draw(canvas: Canvas) {
            canvas.save()
            canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
            canvas.scale(bounds.width() / 24f, bounds.height() / 24f)
            when (glyph) {
                0 -> canvas.drawLine(5f, 12f, 19f, 12f, brush)
                1 -> {
                    canvas.drawLine(6f, 6f, 18f, 18f, brush)
                    canvas.drawLine(18f, 6f, 6f, 18f, brush)
                }
                2 -> {
                    canvas.drawLine(6f, 6f, 18f, 6f, brush)
                    canvas.drawLine(18f, 6f, 18f, 18f, brush)
                    canvas.drawLine(18f, 18f, 6f, 18f, brush)
                    canvas.drawLine(6f, 18f, 6f, 6f, brush)
                }
                else -> for (x in listOf(5f, 12f, 19f)) canvas.drawCircle(x, 12f, 1.5f, brush)
            }
            canvas.restore()
        }

        override fun getIntrinsicWidth() = size
        override fun getIntrinsicHeight() = size
        override fun setAlpha(alpha: Int) { brush.alpha = alpha }
        override fun setColorFilter(colorFilter: ColorFilter?) { brush.colorFilter = colorFilter }
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
