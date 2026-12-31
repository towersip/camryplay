package com.camry.play.ui

import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import com.camry.play.BuildConfig
import com.camry.play.LogRing
import com.camry.play.Logs
import com.camry.play.MainActivity
import com.camry.play.Prefs
import com.camry.play.R

private const val SHOWN = 400

/** 一行在屏幕上最多排这么多字，够占满一行了。有的日志几千字，每次重画都整行排一遍太慢。 */
private const val WIDE = 160

/** 日志：一条按时间排的流。核心 / 全部的切换只在调试模式开着时有。 */
fun logPage(a: MainActivity): Page {
    val c = Theme.c
    val debug = Prefs.on(Prefs.DEBUG)
    var coreOnly = true
    var paused = false
    val cur = LogRing.Cursor(SHOWN)
    val sb = StringBuilder(16)

    val adapter = object : BaseAdapter() {
        override fun getCount() = cur.count
        override fun getItem(i: Int) = null
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, old: View?, parent: ViewGroup): View {
            val r = old as LinearLayout? ?: a.row().apply {
                add(a.label("", 19, c.mu).apply { typeface = Typeface.MONOSPACE }, 160, WRAP)
                add(a.icon(R.drawable.ic_warn, c.warn), 20, 20, mr = 8)
                add(a.label("", 22), 0, WRAP, 1f)
                layoutParams = AbsListView.LayoutParams(MATCH, a.dp(47))
            }
            sb.setLength(0)
            Logs.clock(sb, cur.time[i])
            (r.getChildAt(0) as TextView).text = sb
            val tone = cur.tone[i].toInt()
            r.getChildAt(1).visibility = if (tone == Logs.WARN) View.VISIBLE else View.GONE
            val t = r.getChildAt(2) as TextView
            val s = cur.text[i]!!
            t.text = if (s.length > WIDE) s.substring(0, WIDE) else s
            t.setTextColor(if (tone == Logs.WARN) c.warn else if (tone == Logs.OK) c.ok else c.tx)
            return r
        }
    }
    val list = ListView(a)
    list.setPadding(0, a.dp(4), 0, 0)
    list.clipToPadding = true
    list.divider = ColorDrawable(c.ln)
    list.dividerHeight = maxOf(1, a.dp(1))
    list.selector = ColorDrawable(0)
    list.isVerticalScrollBarEnabled = false
    list.transcriptMode = AbsListView.TRANSCRIPT_MODE_NORMAL
    list.adapter = adapter

    val counts = a.label("", 20, c.mu)
    var ring: LogRing? = null
    var seq = 0
    fun load() {
        val now = if (coreOnly) Logs.core else Logs.all
        // 看着「核心」时，来的多半是只进「全部」的：列表没变就不重画
        if (now !== ring || now.seq != seq) {
            ring = now
            seq = now.seq
            cur.from = seq - SHOWN
            now.read(cur)
            adapter.notifyDataSetChanged()
        }
        counts.text = if (debug) "核心 ${Logs.core.seq} 行 · 全部 ${Logs.all.seq} 行" else "开启后记录全部日志，可导出"
    }
    val onLog = Runnable { if (!paused) load() }

    val body = a.col(12)
    val sw = maxOf(1, (a.dpf(1.5f) + 0.5f).toInt())
    val listCard = android.widget.FrameLayout(a).apply {
        background = box(c.card, a.dp(22).toFloat(), sw, c.cardBd)
        elevateCard(2.5f)
        setPadding(a.dp(22), a.dp(6), a.dp(22), a.dp(6))
        put(list, MATCH, MATCH)
    }
    body.add(listCard, MATCH, 0, 1f)
    val foot = a.row()
    foot.add(a.label("调试模式", 21, c.mu))
    foot.add(a.toggle(Prefs.DEBUG), ml = 14)
    foot.add(counts, 0, WRAP, 1f, ml = 20)
    val pause = a.btn("暂停", R.drawable.ic_pause)
    pause.setOnClickListener {
        paused = !paused
        pause.set(if (paused) "继续" else "暂停", if (paused) R.drawable.ic_play else R.drawable.ic_pause)
        if (!paused) load()
    }
    foot.add(pause, WRAP, 56)
    if (debug) foot.add(a.btn("导出", R.drawable.ic_export) { a.openOverlay(::exportSheet) }, WRAP, 56, ml = 8)
    foot.add(a.btn("清空", R.drawable.ic_trash) { Logs.clear() }, WRAP, 56, ml = 8)
    body.add(foot, MATCH, 62)

    body.whileAttached({
        Logs.onChange = onLog
        load()
        list.setSelection(adapter.count - 1)
    }, { Logs.onChange = null })

    val rightBar = a.row(10)
    if (debug) {
        rightBar.add(Segmented(a, arrayOf("核心", "全部"), 0) {
            coreOnly = it == 0
            load()
            list.setSelection(adapter.count - 1)
        })
    }
    if (BuildConfig.DEBUG_PAGE) {
        rightBar.add(a.btn("硬件自检", R.drawable.ic_pulse) { a.show(MainActivity.DEBUG_PAGE) }, WRAP, 48)
    }
    return Page(body, if (rightBar.childCount > 0) rightBar else null)
}
