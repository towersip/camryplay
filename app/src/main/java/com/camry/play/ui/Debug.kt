package com.camry.play.ui

import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.camry.play.Car
import com.camry.play.Cast
import com.camry.play.MainActivity
import com.camry.play.Meter
import com.camry.play.Prefs
import com.camry.play.Probes
import com.camry.play.R

private val TABS = arrayOf("车机状态", "导航 → HUD", "音乐 → 仪表")

/** 调试：三个标签页，不连手机也能各自验证。 */
fun debugPage(a: MainActivity): Page {
    val tabs = Segmented(a, TABS, a.debugTab) {
        a.debugTab = it
        a.show(a.page)
    }
    val rightBar = a.row(10)
    rightBar.add(tabs)
    rightBar.addZ(a.btn("日志", R.drawable.ic_log) { a.show(MainActivity.LOG_PAGE) }, WRAP, 52)
    val body = when (a.debugTab) {
        1 -> hudTab(a)
        2 -> musicTab(a)
        else -> statusTab(a)
    }
    return Page(body, rightBar)
}

private fun clockNow(): String = StringBuilder(12).also { com.camry.play.Logs.clock(it, System.currentTimeMillis()) }.substring(0, 8)

// ---------------------------------------------------------------- 车机状态

private fun statusTab(a: MainActivity): View {
    val c = Theme.c
    val sw = maxOf(1, a.dp(1))
    val body = a.col()
    val dots = arrayOfNulls<View>(Probes.all.size)
    val values = arrayOfNulls<TextView>(Probes.all.size)
    val cols = a.row(48, Gravity.TOP).apply {
        background = box(c.card, a.dp(20).toFloat(), sw, c.cardBd)
        setPadding(a.dp(24), a.dp(6), a.dp(24), a.dp(6))
        elevateCard(1.5f)
    }
    val half = (Probes.all.size + 1) / 2
    for (k in 0..1) {
        val col = a.col()
        val from = k * half
        for (i in from until minOf(from + half, Probes.all.size)) {
            if (i > from) col.line()
            val r = a.row(12)
            dots[i] = r.add(View(a), 11, 11)
            r.add(a.label(Probes.all[i].name, 22, c.tx, 500))
            values[i] = r.add(a.label("", 20, c.mu), 0, WRAP, 1f)
            values[i]!!.gravity = Gravity.END
            col.add(r, MATCH, 56)
        }
        cols.add(col, 0, WRAP, 1f)
    }
    body.add(cols, MATCH, WRAP)
    // 紧挨在「打开 adb」按钮上面：一个是现在开，一个是每次上电开
    val adbCard = a.col().cardSurface()
    adbCard.setting("开机 adb", "上电 15 秒后 USB 口连电脑，不能接 U 盘；需开机自启", a.toggle(Prefs.BOOT_ADB), true, h = 72)
    body.add(adbCard, MATCH, WRAP, mt = 12)
    body.space()
    val foot = a.row()
    val summary = foot.add(a.label("", 20, c.mu, 500), 0, WRAP, 1f)

    fun show(time: String?) {
        var ok = 0
        var bad = 0
        for (i in Probes.all.indices) {
            val r = Probes.all[i].result
            val k = r[0]
            if (k == '+') ok++ else if (k == '-') bad++
            dots[i]!!.background = box(if (k == '+') c.ok else if (k == '-') c.bad else c.off, a.dp(6).toFloat())
            values[i]!!.text = r.substring(1)
        }
        val later = Probes.all.size - ok - bad
        summary.text = if (time == null) "检测中" else
            "$ok 正常" + (if (bad > 0) " · $bad 异常" else "") + (if (later > 0) " · $later 未接入" else "") + " · $time"
        summary.setTextColor(if (time == null) c.mu else if (bad > 0) c.bad else c.ok)
    }

    fun test() {
        show(null)
        Thread({
            Probes.run()
            body.post { if (body.isAttachedToWindow) show(clockNow()) }
        }, "probe").start()
    }
    // 等确认时顶替左边那行字：三个按钮以外放不下两样
    val hint = foot.add(a.label("3 秒后自动取消", 20, c.mu), 0, WRAP, 1f)
    hint.gravity = Gravity.END
    hint.setPadding(0, 0, a.dp(16), 0)
    hint.visibility = View.GONE
    foot.add(a.btn("打开 adb", R.drawable.ic_usb) {
        summary.text = "正在打开 adb"
        summary.setTextColor(c.mu)
        Thread({
            val problem = com.camry.play.Wired.adb()
            if (problem == null) com.camry.play.Logs.core("已把 USB 口切到 adb") else com.camry.play.Logs.warn("adb 没打开：$problem")
            body.post {
                if (!body.isAttachedToWindow) return@post
                summary.text = if (problem == null) "adb 已打开" else "adb 没打开：$problem"
                summary.setTextColor(if (problem == null) c.ok else c.bad)
            }
        }, "adb").start()
    }, WRAP, 64)
    foot.add(View(a), 12, 1)
    foot.add(a.btn("重新检测", R.drawable.ic_pulse) {
        Car.retry(a)
        test()
    }, WRAP, 64)
    foot.add(View(a), 12, 1)
    // 和「断开连接」一样：点第一次变成确认，3 秒不点复原
    var armed = false
    val restart = a.btn("重启车机", R.drawable.ic_power, Btn.DANGER)
    val disarm = Runnable {
        armed = false
        hint.visibility = View.GONE
        summary.visibility = View.VISIBLE
        restart.set("重启车机", R.drawable.ic_power, Btn.DANGER)
    }
    restart.setOnClickListener {
        restart.removeCallbacks(disarm)
        if (!armed) {
            armed = true
            hint.visibility = View.VISIBLE
            summary.visibility = View.GONE
            restart.set("确认重启", R.drawable.ic_power, Btn.DANGER_ON)
            restart.postDelayed(disarm, 3000)
            return@setOnClickListener
        }
        disarm.run()
        summary.text = "正在重启车机"
        summary.setTextColor(c.mu)
        com.camry.play.Logs.core("手动重启车机")
        Thread({
            val problem = com.camry.play.Root.reboot() ?: return@Thread
            com.camry.play.Logs.warn("车机没重启：$problem")
            body.post {
                if (!body.isAttachedToWindow) return@post
                summary.text = "车机没重启：$problem"
                summary.setTextColor(c.bad)
            }
        }, "reboot").start()
    }
    foot.add(restart, WRAP, 64)
    body.add(foot, MATCH, 68)
    body.whileAttached({ test() }, { restart.removeCallbacks(disarm) })
    return body
}

// ---------------------------------------------------------------- 导航 → HUD

private val TURN_ICONS = intArrayOf(
    R.drawable.ic_tleft, R.drawable.ic_tright, R.drawable.ic_tstraight, R.drawable.ic_tuturn, R.drawable.ic_tround, R.drawable.ic_tflag,
)
private val ROADS = arrayOf("中山北路", "延安高架路", "内环高架", "人民大道")

private fun hudTab(a: MainActivity): View {
    val c = Theme.c
    var turn = 0
    var distance = 350
    var road = 0

    // 右边：最近一次发出去的内容和结果。
    val right = a.col()
    right.add(a.label("最近发送", 20, c.mu))
    val pv = a.row(20)
    val pIcon = pv.add(a.icon(TURN_ICONS[0]), 72, 72)
    val pt = a.col(2)
    val pd = a.row(6, Gravity.BOTTOM)
    val pDist = pd.add(a.label("", 56, weight = 500))
    pd.add(a.label("米", 22, c.mu), mb = 6)
    pt.add(pd)
    val pText = pt.add(a.label("", 24, weight = 500))
    pv.add(pt)
    right.add(pv, MATCH, WRAP, mt = 18)
    pv.visibility = View.INVISIBLE
    val result = right.add(a.label("还没有发送过", 22, c.mu, 500), MATCH, WRAP, mt = 22)
    right.space()
    right.line()
    val fields = right.add(a.label("", 18, c.mu), MATCH, WRAP, mt = 18)
    fields.typeface = android.graphics.Typeface.MONOSPACE
    fields.maxLines = 3
    fields.setLineSpacing(a.dp(8).toFloat(), 1f)

    fun sent(error: String?, cleared: Boolean) {
        if (!cleared) {
            pv.visibility = View.VISIBLE
            pIcon.setImageResource(TURN_ICONS[turn])
            pDist.text = distance.toString()
            pText.text = Car.TURNS[turn] + " · " + ROADS[road]
            fields.text = "转向      ${Car.TURNS[turn]}\n距离      $distance\n路名      ${ROADS[road]}"
        }
        val what = if (cleared) "清除" else "发送"
        result.text = if (error == null) "${what}成功 · ${clockNow()}" else "${what}失败：$error"
        result.setTextColor(if (error == null) c.ok else c.bad)
    }

    // 左边：选转向、距离、路名，然后发送。
    val left = a.col()
    val cells = ArrayList<View>()
    fun paint() {
        for (i in cells.indices) {
            val cell = cells[i] as LinearLayout
            val on = i == turn
            cell.background = if (on) a.pressable(c.sel, 14) else a.pressable(c.card, 14, 1, c.cardBd)
            (cell.getChildAt(0) as ImageView).setColorFilter(if (on) c.selTx else c.tx)
            val t = cell.getChildAt(1) as TextView
            t.setTextColor(if (on) c.selTx else c.tx)
            t.typeface = weight(if (on) 600 else 400)
        }
    }
    for (i in Car.TURNS.indices) {
        val cell = a.row(10, Gravity.CENTER)
        cell.add(a.icon(TURN_ICONS[i]), 28, 28)
        cell.add(a.label(Car.TURNS[i], 22))
        cell.setOnClickListener {
            turn = i
            paint()
        }
        cells.add(cell)
    }
    paint()
    left.add(a.grid(3, 8, 76, cells), MATCH, WRAP)
    val dRow = a.row()
    dRow.add(a.label("距离", 24), 0, WRAP, 1f)
    dRow.add(Stepper(a, distance, "米", 50, 2000, 50) { distance = it })
    left.add(View(a), MATCH, 20)
    left.line()
    left.add(dRow, MATCH, 80)
    left.line()
    val nRow = a.row(8)
    nRow.add(a.label("路名", 24), 0, WRAP, 1f)
    val name = nRow.add(a.label(ROADS[0], 24, weight = 500))
    nRow.add(a.icon(R.drawable.ic_cr, c.mu), 22, 22)
    nRow.setOnClickListener {
        road = (road + 1) % ROADS.size
        name.text = ROADS[road]
    }
    left.add(nRow, MATCH, 80)
    // 发送按钮跟在输入项下面，不放到屏幕底部中间。
    val acts = a.row(10)
    acts.add(a.btn("发送到 HUD", 0, Btn.PRI) {
        // 结果过一会儿才回来（发送在车辆侧自己的线程上做），回来时页面可能已经换走了
        Car.sendTurn(Car.MANEUVERS[turn], distance, ROADS[road]) { if (right.isAttachedToWindow) sent(it, false) }
    }, 0, 68, 1f)
    acts.add(a.btn("清除") { Car.clearTurn { if (right.isAttachedToWindow) sent(it, true) } }, WRAP, 68).setPadding(a.dp(32), 0, a.dp(32), 0)
    left.add(acts, MATCH, WRAP, mt = 24)

    val body = a.row(48, Gravity.FILL_VERTICAL)
    body.add(left, 500, MATCH)
    body.add(right, 0, MATCH, 1f)
    return body
}

// ---------------------------------------------------------------- 音乐 → 仪表

private val KEYS = arrayOf("上一首", "下一首", "播放暂停")
private val KEY_ICONS = intArrayOf(R.drawable.ic_prev, R.drawable.ic_next, R.drawable.ic_play)
private val SAMPLE = arrayOf("海边的周末", "木吉他合集", "夏日公路")

private fun musicTab(a: MainActivity): View {
    val c = Theme.c
    val left = a.col()
    left.add(a.label("测试曲目", 20, c.mu), MATCH, 36)
    val names = arrayOf("歌名", "歌手", "专辑")
    for (i in names.indices) {
        if (i > 0) left.line()
        val r = a.row()
        r.add(a.label(names[i], 22, c.mu), 0, WRAP, 1f)
        r.add(a.label(SAMPLE[i], 24, weight = 500))
        left.add(r, MATCH, 76)
    }
    val result = a.label("", 20, c.mu, 500)
    var sent = false
    var tour: Runnable? = null
    fun stopTour() {
        left.removeCallbacks(tour)
        tour = null
        Meter.trial = -1
    }
    // 名字和图标改好了再发曲目，仪表才会重画
    fun send() {
        stopTour()
        sent = true
        Meter.test(true) { why ->
            if (left.isAttachedToWindow) Car.sendTrack(SAMPLE[0], SAMPLE[1], SAMPLE[2]) { e ->
                result.text = if (e != null) "发送失败：$e" else if (why != null) "曲目发了，名字和图标没改成：$why" else "发送成功 · ${clockNow()}"
                result.setTextColor(if (e == null && why == null) c.ok else c.bad)
            }
        }
    }
    // 把图标挨个换一遍，编号写在歌名那行：对着仪表录一段就能挑。完了换回选中的
    fun startTour() {
        sent = true
        tour = object : Runnable {
            var n = 0
            override fun run() {
                if (n > Meter.ICONS) return send()
                Meter.trial = n
                Meter.test(true) { why ->
                    if (tour !== this || !left.isAttachedToWindow) return@test
                    if (why != null) {
                        stopTour()
                        result.text = "图标没改成：$why"
                        result.setTextColor(c.bad)
                        return@test
                    }
                    Car.sendTrack("图标 $n", "", "", null)
                    result.text = "图标 $n，一共到 ${Meter.ICONS}；再点一下停"
                    result.setTextColor(c.mu)
                    n++
                    left.postDelayed(this, 2000)
                }
            }
        }.also { it.run() }
    }
    val acts = a.row(10)
    acts.add(a.btn("发送到仪表", 0, Btn.PRI) { send() }, 0, 68, 1f)
    acts.add(a.btn("轮播图标") {
        if (tour != null) send() else if (Prefs.on(Prefs.METER_NAME)) startTour() else {
            result.text = "先在媒体页打开「仪表音源名」"
            result.setTextColor(c.mu)
        }
    }, 0, 68, 1f)
    left.add(acts, MATCH, WRAP, mt = 24)
    left.add(result, MATCH, WRAP, mt = 14)

    val right = a.col()
    right.add(a.label("方向盘按键", 20, c.mu), MATCH, 36)
    val cells = ArrayList<View>()
    for (i in KEYS.indices) {
        val cell = a.col(4, Gravity.CENTER)
        cell.add(a.icon(KEY_ICONS[i], c.mu), 28, 28)
        cell.add(a.label(KEYS[i], 19, c.mu))
        cells.add(cell)
    }
    right.add(a.grid(3, 8, 88, cells), MATCH, WRAP)
    val last = right.add(a.label("", 20, c.mu, 500), MATCH, WRAP, mt = 14)
    right.add(View(a), MATCH, 28)
    right.line()
    right.add(a.label("正在播放", 20, c.mu), MATCH, WRAP, mt = 22)
    val playing = right.add(a.label("", 26, weight = 500), MATCH, WRAP, mt = 8)
    val by = right.add(a.label("", 20, c.mu), MATCH, WRAP)
    right.space()
    right.add(a.label("仪表仅显示文字", 20, c.mu))

    fun show() {
        for (i in cells.indices) {
            val cell = cells[i] as LinearLayout
            val on = i == Car.key
            cell.background = if (on) box(c.sel, a.dp(12).toFloat()) else box(c.card, a.dp(12).toFloat(), maxOf(1, a.dp(1)), c.cardBd)
            (cell.getChildAt(0) as ImageView).setColorFilter(if (on) c.selTx else c.mu)
            val t = cell.getChildAt(1) as TextView
            t.setTextColor(if (on) c.selTx else c.mu)
            t.typeface = weight(if (on) 600 else 400)
        }
        if (Car.key < 0) {
            last.text = "还没有收到按键"
            last.setTextColor(c.mu)
        } else {
            last.text = "最近：" + KEYS[Car.key] + " · " + StringBuilder(12).also { com.camry.play.Logs.clock(it, Car.keyAt) }.substring(0, 8)
            last.setTextColor(c.ok)
        }
        playing.text = if (Car.title.isEmpty()) "没有在播放" else Car.title
        by.text = if (Car.title.isEmpty()) "" else Car.artist + " · " + Car.album
    }

    val onKey = Runnable { show() }
    val body = a.row(48, Gravity.FILL_VERTICAL)
    body.add(left, 500, MATCH)
    body.add(right, 0, MATCH, 1f)
    body.whileAttached({ Car.onKey = onKey; show() }, {
        Car.onKey = null
        stopTour()
        // 离开这一页就改回去。正在投屏的话 [Meter] 会留着，曲目换回正在放的
        if (sent) Meter.test(false) { Cast.trackAgain() }
    })
    return body
}
