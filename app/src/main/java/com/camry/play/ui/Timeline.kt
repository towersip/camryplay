package com.camry.play.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.view.View
import com.camry.play.Session

/** 毫秒写成秒，两位小数：612 → "0.61"。 */
fun seconds(ms: Int): String {
    val cs = (ms + 5) / 10
    val f = cs % 100
    return (cs / 100).toString() + (if (f < 10) ".0" else ".") + f
}

/**
 * 连接用时的时间轴：一条横条按耗时比例分成四段，哪一段再长也不超过一半。
 * 已连接时标出最慢的一段，每段下面写与上次的差；连接中没走到的段沿用上次的用时，当前段逐步填充；失败的那段变红。
 * 文字在状态变化时算好，绘制时不分配对象。
 */
class Timeline(ctx: Context) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 20 * d }
    private val tag = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 18 * d; typeface = weight(600); textAlign = Paint.Align.RIGHT }
    private val big = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 30 * d; typeface = weight(500) }

    private val kind = IntArray(N)
    private val value = arrayOfNulls<String>(N)
    private val note = arrayOfNulls<String>(N)
    private val noteColor = IntArray(N)
    private val share = FloatArray(N)
    private val segW = FloatArray(N)
    private var expected = 0

    private val onSession = Runnable { update() }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        Session.listen(onSession)
        update()
    }

    override fun onDetachedFromWindow() {
        Session.unlisten(onSession)
        super.onDetachedFromWindow()
    }

    override fun onMeasure(w: Int, h: Int) =
        setMeasuredDimension(MeasureSpec.getSize(w), ((BOX + 10 + 26) * d).toInt())

    private fun update() {
        val c = Theme.c
        val s = Session
        val known = Session.total(s.prev) > 0
        val done = s.state == Session.CONNECTED
        // 分段比例：走完的段按这一次，没走到的按上一次；还没有过记录，连上之前就四等分。
        for (i in 0 until N) {
            val past = done || (s.state != Session.IDLE && i < s.stage)
            share[i] = if (done || known) maxOf(if (past) s.ms[i] else s.prev[i], 1).toFloat() else 1f
        }
        // 超过一半的（最多只会有一段）按一半排，不然别的段没地方了。段上写的秒数还是真的
        val sum = share.sum()
        for (i in 0 until N) share[i] = minOf(share[i], sum - share[i])
        var slow = 0
        for (i in 1 until N) if (s.ms[i] > s.ms[slow]) slow = i
        for (i in 0 until N) {
            val finished = done || (s.state != Session.IDLE && i < s.stage)
            if (finished) {
                kind[i] = if (done && i == slow) HOT else DONE
                value[i] = seconds(s.ms[i])
                if (known) delta(i, s.ms[i] - s.prev[i]) else note[i] = null
            } else {
                kind[i] = if (s.state == Session.CONNECTING && i == s.stage) RUN
                else if (s.state == Session.FAILED && i == s.broken) BAD else WAIT
                value[i] = when (kind[i]) {
                    RUN -> if (s.wired) WIRED_DOING[i] else DOING[i]
                    BAD -> "失败"
                    else -> "—"
                }
                if (kind[i] == BAD) {
                    note[i] = if (s.waited < 1000) null else "等了 " + (s.waited + 500) / 1000 + " 秒"
                    noteColor[i] = c.bad
                } else {
                    note[i] = if (known) "上次 " + seconds(s.prev[i]) else null
                    noteColor[i] = c.mu
                }
            }
        }
        val idx = s.stage.coerceIn(0, N - 1)
        expected = (if (known) s.prev[idx] else 1500).coerceAtLeast(1)
        invalidate()
    }

    private fun delta(i: Int, by: Int) {
        val c = Theme.c
        val cs = (if (by < 0) -by else by) + 5
        if (cs < 10) {
            note[i] = "持平"
            noteColor[i] = c.mu
        } else {
            note[i] = (if (by < 0) "快 " else "慢 ") + seconds(cs - 5)
            noteColor[i] = if (by < 0) c.ok else c.warn
        }
    }

    /** 按比例分宽度，每段不窄于 120：「连接中」三个字 90，加上两边各 14 的留白。 */
    private fun layoutWidths() {
        val gap = 4 * d
        val min = 120 * d
        var room = width - gap * (N - 1)
        var sum = 0f
        for (i in 0 until N) {
            segW[i] = 0f
            sum += share[i]
        }
        // 先把按比例不够宽的段定成最小宽度，剩下的再按比例分。最多三轮就稳定。
        for (pass in 0 until N - 1) {
            var changed = false
            for (i in 0 until N) {
                if (segW[i] == 0f && (sum <= 0f || room * share[i] / sum < min)) {
                    segW[i] = min
                    room -= min
                    sum -= share[i]
                    changed = true
                }
            }
            if (!changed) break
        }
        for (i in 0 until N) if (segW[i] == 0f) segW[i] = room * share[i] / sum
    }

    override fun onDraw(cv: Canvas) {
        val c = Theme.c
        layoutWidths()
        val r = 14 * d
        val h = BOX * d
        val pad = 14 * d
        var x = 0f
        for (i in 0 until N) {
            val w = segW[i]
            val k = kind[i]
            var fg = c.tx
            var nameColor = c.mu
            when (k) {
                DONE -> {
                    fill.color = c.card
                    cv.drawRoundRect(x, 0f, x + w, h, r, r, fill)
                    edge(cv, x, w, h, r, d, c.cardBd)
                }
                HOT -> {
                    fill.color = c.sel
                    cv.drawRoundRect(x, 0f, x + w, h, r, r, fill)
                    edge(cv, x, w, h, r, 1.5f * d, c.ac)
                    fg = c.selTx
                    nameColor = c.selTx
                    tag.color = c.selTx
                    cv.drawText("最慢", x + w - pad, 33 * d, tag)
                }
                RUN -> {
                    val part = ((SystemClock.uptimeMillis() - Session.stageStartedAt).toFloat() / expected).coerceIn(0.04f, 0.95f)
                    fill.color = c.sel
                    cv.save()
                    cv.clipRect(x, 0f, x + w * part, h)
                    cv.drawRoundRect(x, 0f, x + w, h, r, r, fill)
                    cv.restore()
                    edge(cv, x, w, h, r, 2 * d, c.ac)
                    fg = c.selTx
                    nameColor = c.selTx
                    postInvalidateDelayed(100)
                }
                BAD -> {
                    fill.color = c.badBg
                    cv.drawRoundRect(x, 0f, x + w, h, r, r, fill)
                    edge(cv, x, w, h, r, 2 * d, c.bad)
                    fg = c.bad
                    nameColor = c.bad
                }
                else -> {
                    fill.color = c.cardSub
                    cv.drawRoundRect(x, 0f, x + w, h, r, r, fill)
                    edge(cv, x, w, h, r, d, c.cardBd)
                    fg = c.mu
                }
            }
            small.color = nameColor
            cv.drawText((if (Session.wired) WIRED_NAMES else NAMES)[i], x + pad, 33 * d, small)
            big.color = fg
            cv.drawText(value[i]!!, x + pad, h - 14 * d, big)
            val n = note[i]
            if (n != null) {
                small.color = noteColor[i]
                cv.drawText(n, x + 2 * d, h + 31 * d, small)
            }
            x += w + 4 * d
        }
    }

    private fun edge(cv: Canvas, x: Float, w: Float, h: Float, r: Float, sw: Float, color: Int) {
        stroke.strokeWidth = sw
        stroke.color = color
        val i = sw / 2
        cv.drawRoundRect(x + i, i, x + w - i, h - i, r, r, stroke)
    }

    private companion object {
        const val N = Session.STAGES
        const val BOX = 84
        const val DONE = 0
        const val HOT = 1
        const val RUN = 2
        const val BAD = 3
        const val WAIT = 4
        val NAMES = arrayOf("蓝牙", "鉴权", "Wi-Fi", "画面")
        val DOING = arrayOf("连接中", "验证中", "入网中", "启动中")
        val WIRED_NAMES = arrayOf("USB", "鉴权", "网络", "画面")
        val WIRED_DOING = arrayOf("切换中", "验证中", "连接中", "启动中")
    }
}
