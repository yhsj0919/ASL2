package dev.asl.ng

import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import dev.asl.ng.runtime.GuestPerformance.ProcessRow
import java.util.Locale
import kotlin.math.roundToInt

/** 只负责展示 NG 同一轮采到的进程树。复用可见行，避免每秒重建所有进程的控件。 */
internal class PerformanceProcesses(context: Context) : LinearLayout(context) {
    private fun dp(n: Int) = (n * resources.displayMetrics.density).roundToInt()
    private val accent = 0xff90ccff.toInt()
    private val muted = 0xffbdcce0.toInt()
    private val summary = TextView(context).apply {
        setTextColor(muted)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        maxLines = 2
        text = "仅当前宿主进程树 · 正在采样…"
    }
    private val header = Line(true)
    private var byMemory = false
    private var pending: List<ProcessRow>? = null
    private var scrolling = false
    private var showParent = false
    private var rows = emptyList<ProcessRow>()
    private val adapter = object : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun isEnabled(position: Int) = false
        override fun areAllItemsEnabled() = false
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
            ((convertView as? Line) ?: Line(false)).apply { bind(rows[position]) }
    }
    private val list = ListView(context).apply {
        isFocusable = false
        divider = null
        setPadding(0, 0, 0, dp(4))
        adapter = this@PerformanceProcesses.adapter
        setOnScrollListener(object : AbsListView.OnScrollListener {
            override fun onScroll(view: AbsListView, first: Int, visible: Int, total: Int) = Unit
            override fun onScrollStateChanged(view: AbsListView, state: Int) {
                scrolling = state != AbsListView.OnScrollListener.SCROLL_STATE_IDLE
                if (!scrolling) pending?.let { submit(it) }
            }
        })
    }

    init {
        orientation = VERTICAL
        header.updateColumns()
        setPadding(dp(10), 0, dp(10), dp(4))
        addView(summary, LayoutParams(-1, -2))
        addView(header, LayoutParams(-1, -2))
        addView(list, LayoutParams(-1, 0, 1f))
        header.cpu.setOnClickListener { sort(false) }
        header.memory.setOnClickListener { sort(true) }
        sort(false)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // 同时运行多棵应用子树时，通过父 PID 区分各自的监督器。窄窗口优先留出名称和数值。
        // 首次布局前决定列数，否则表头会沿用旧列宽，和首批进程行错位。
        val visible = MeasureSpec.getSize(widthMeasureSpec) >= dp(432)
        if (visible != showParent) {
            showParent = visible
            header.updateColumns()
            for (i in 0 until list.childCount) (list.getChildAt(i) as? Line)?.updateColumns()
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    fun submit(latest: List<ProcessRow>) {
        // 手指滚动和惯性滑动期间不重排列，只保留最后一份快照。
        if (scrolling) {
            pending = latest
            return
        }
        pending = null
        val caption = "仅当前宿主进程树 · ${latest.size} 个进程   CPU 单核 100% · PSS 单位 MiB"
        if (summary.text != caption) summary.text = caption
        updateRows(latest, false)
    }

    private fun sort(memory: Boolean) {
        byMemory = memory
        header.cpu.text = if (memory) "CPU" else "CPU ↓"
        header.memory.text = if (memory) "PSS ↓" else "PSS"
        header.cpu.setTextColor(if (memory) muted else accent)
        header.memory.setTextColor(if (memory) accent else muted)
        header.cpu.contentDescription = if (memory) "按 CPU 降序排列" else "CPU 降序"
        header.memory.contentDescription = if (memory) "PSS 降序" else "按 PSS 降序排列"
        updateRows(rows, true)
    }

    private fun updateRows(newRows: List<ProcessRow>, reset: Boolean) {
        val first = list.firstVisiblePosition
        val top = list.getChildAt(0)?.top ?: 0
        val order = if (byMemory) compareByDescending<ProcessRow> { it.pssBytes() }
        else compareByDescending<ProcessRow> { it.cpuPercent().takeIf(Double::isFinite) ?: -1.0 }
        rows = newRows.sortedWith(order.thenBy { it.pid() })
        adapter.notifyDataSetChanged()
        if (reset) list.setSelection(0)
        else if (rows.isNotEmpty() && (first > 0 || top != 0)) {
            list.setSelectionFromTop(first.coerceIn(rows.indices), top)
        }
    }

    private inner class Line(private val heading: Boolean) : LinearLayout(this@PerformanceProcesses.context) {
        init {
            setPadding(0, 0, dp(6), 0) // 表头和数据行统一留出右侧滚动条的宽度。
        }

        private fun cell(weight: Float, label: String, left: Boolean = false) = TextView(context).apply {
            gravity = Gravity.CENTER_VERTICAL or if (left) Gravity.START else Gravity.END
            setTextColor(if (heading) muted else 0xffeff6ff.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            if (!left && !heading) typeface = Typeface.MONOSPACE
            if (heading) text = label
            minHeight = dp(if (heading) 38 else 28)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            isFocusable = false
            this@Line.addView(this, LayoutParams(0, -2, weight))
        }
        private val name = cell(32f, "进程名", true)
        private val pid = cell(17f, "PID")
        private val parentPid = cell(15f, "父 PID")
        val cpu = cell(18f, "CPU")
        val memory = cell(20f, "PSS")
        private val threads = cell(13f, "线程")

        fun updateColumns() {
            parentPid.visibility = if (showParent) View.VISIBLE else View.GONE
        }

        fun bind(row: ProcessRow) {
            updateColumns()
            name.text = row.name()?.takeIf { it.isNotBlank() } ?: "—"
            pid.text = row.pid().takeIf { it > 0 }?.toString() ?: "—"
            parentPid.text = row.parentPid().takeIf { it > 0 }?.toString() ?: "—"
            cpu.text = row.cpuPercent().takeIf { it.isFinite() && it >= 0 }
                ?.let { number(it) + "%" } ?: "—"
            memory.text = row.pssBytes().takeIf { it >= 0 }
                ?.let { number(it / 1048576.0) } ?: "—"
            threads.text = row.threads().takeIf { it > 0 }?.toString() ?: "—"
        }
    }

    private fun number(value: Double) = if (value >= 100) value.roundToInt().toString()
        else String.format(Locale.ROOT, "%.1f", value)
}
