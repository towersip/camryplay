package com.camry.play.ui

import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.camry.play.BuildConfig
import com.camry.play.Car
import com.camry.play.FlowPage
import com.camry.play.Link
import com.camry.play.MainActivity
import com.camry.play.Meter
import com.camry.play.Prefs
import com.camry.play.R
import com.camry.play.Session
import com.camry.play.WifiMode
import com.camry.play.update.UpdateStage
import com.camry.play.update.Updater

// ---------------------------------------------------------------- 连接

fun connectPage(a: MainActivity): Page {
    val c = Theme.c
    val body = a.col()
    val sub = body.add(a.label("", 22, c.mu))
    val hero = a.row(gravity = Gravity.BOTTOM)
    val title = hero.add(a.label("", 104, weight = 500), 0, WRAP, 1f)
    title.letterSpacing = -0.02f
    val right = a.col(6, Gravity.END)
    val rLabel = right.add(a.label("", 20, c.mu))
    val rv = a.row(8, Gravity.BOTTOM)
    val rValue = rv.add(a.label("", 64, weight = 500))
    rv.add(a.label("秒", 26, c.mu), mb = 6)
    right.add(rv)
    val rNote = right.add(a.label("", 20, c.ok))
    hero.add(right, mb = 8)
    body.add(hero, MATCH, WRAP, mt = 10)
    body.add(Timeline(a), MATCH, WRAP, mt = 44)
    val extra = body.add(FrameLayout(a), MATCH, WRAP)
    body.space()
    // 底部这一排按钮只用右端：屏幕底部中间是车机底栏的拉手，下面不放按钮。左端是版本号。
    // 不能设成靠右对齐：中间有撑开的空白时，Android 7 会少算间隔，整排往右偏，按钮被切掉一截。
    val bottom = body.add(a.row(12), MATCH, 68)

    var armed = false
    val disarm = Runnable {
        armed = false
        if (body.isAttachedToWindow) a.show(a.page)
    }
    val tick = object : Runnable {
        override fun run() {
            if (Session.state != Session.CONNECTING) return
            rValue.text = seconds((SystemClock.uptimeMillis() - Session.startedAt).toInt())
            body.postDelayed(this, 100)
        }
    }

    fun refresh() {
        val s = Session
        val known = Session.total(s.prev) > 0
        // 手机名放后面：连接中途才知道真名，放前面换名字时整行会跳
        sub.text = if (s.state == Session.IDLE) "CarPlay" else (if (s.wired) "有线 CarPlay · " else "无线 CarPlay · ") + s.phone
        title.text = TITLES[s.state]
        extra.removeAllViews()
        bottom.removeAllViews()
        val avail = Updater.available
        val verText = when {
            Updater.stage == UpdateStage.READY -> "CamryPlay ${BuildConfig.VERSION_NAME} · 更新已就绪"
            avail != null -> "CamryPlay ${BuildConfig.VERSION_NAME} · 有新版 ${avail.version}"
            else -> "CamryPlay ${BuildConfig.VERSION_NAME}"
        }
        val verColor = if (avail != null || Updater.stage == UpdateStage.READY) c.ok else c.mu
        val verLabel = a.label(verText, 20, verColor, if (avail != null || Updater.stage == UpdateStage.READY) 600 else 400)
        verLabel.setOnClickListener { a.openOverlay(::updateSheet) }
        bottom.add(verLabel)
        bottom.space()
        rNote.visibility = View.GONE
        right.visibility = View.VISIBLE
        body.removeCallbacks(tick)
        // 车机记着的联网方式不对（见 WifiMode）：没连上的时候给一个改的按钮
        val mode = WifiMode.wrong
        fun fix() {
            if (mode.isNotEmpty()) bottom.add(a.btn("改成 Wi-Fi") { WifiMode.fix() }, WRAP, 64)
        }
        when (s.state) {
            Session.IDLE -> {
                rLabel.text = if (s.wired) "上次有线用时" else "上次无线用时"
                rValue.text = seconds(Session.total(s.prev))
                if (!known) right.visibility = View.GONE
                extra.put(a.label(if (mode.isEmpty()) "插上 iPhone 或打开手机蓝牙靠近车机，会自动连接" else "车机的 Wi-Fi 设成了「$mode」，上电后热点会被关掉", 22, c.mu), WRAP, WRAP, mt = 28)
                fix()
                bottom.add(a.btn("连接", 0, Btn.PRI) { Link.retry(a) }, WRAP, 64).setPadding(a.dp(44), 0, a.dp(44), 0)
            }
            Session.CONNECTING -> {
                rLabel.text = "已用时"
                tick.run()
                if (s.hint.isNotEmpty()) extra.put(a.label(s.hint, 24, c.tx, 500), WRAP, WRAP, mt = 28)
                bottom.add(a.btn("取消") { Link.cancel() }, WRAP, 64).setPadding(a.dp(36), 0, a.dp(36), 0)
            }
            Session.FAILED -> {
                right.visibility = View.GONE
                val e = a.col(4)
                val r = a.row(10)
                r.add(a.icon(R.drawable.ic_warn, c.bad), 24, 24)
                r.add(a.label(s.error, 24, c.bad, 500))
                e.add(r)
                e.add(a.label(s.hint, 20, c.mu), ml = 34)
                extra.put(e, WRAP, WRAP, mt = 24)
                bottom.add(a.btn("查看日志", R.drawable.ic_log) { a.show(MainActivity.LOG_PAGE) }, WRAP, 64)
                fix()
                bottom.add(a.btn("重试", 0, Btn.PRI) { Link.retry(a) }, WRAP, 64).setPadding(a.dp(44), 0, a.dp(44), 0)
            }
            else -> {
                rLabel.text = "连接用时"
                rValue.text = seconds(Session.total(s.ms))
                val by = Session.total(s.ms) - Session.total(s.prev)
                if (known && (by >= 5 || by <= -5)) {
                    rNote.visibility = View.VISIBLE
                    rNote.text = (if (by < 0) "比上次快 " else "比上次慢 ") + seconds(if (by < 0) -by else by) + " 秒"
                    rNote.setTextColor(if (by < 0) c.ok else c.warn)
                }
                // 断开是唯一的危险操作：点第一次变成确认，3 秒不点复原。
                if (armed) bottom.add(a.label("3 秒后自动取消", 20, c.mu), mr = 4)
                bottom.add(a.btn(if (armed) "确认断开" else "断开连接", R.drawable.ic_power, if (armed) Btn.DANGER_ON else Btn.DANGER) {
                    body.removeCallbacks(disarm)
                    if (armed) {
                        armed = false
                        Link.disconnect()
                    } else {
                        armed = true
                        refresh()
                        body.postDelayed(disarm, 3000)
                    }
                }, WRAP, 64)
            }
        }
    }

    val onSession = Runnable { refresh() }
    body.whileAttached({ Session.listen(onSession); Updater.listen(onSession); WifiMode.onChange = onSession; refresh() },
        { Session.unlisten(onSession); Updater.unlisten(onSession); WifiMode.onChange = null; body.removeCallbacks(tick); body.removeCallbacks(disarm) })

    val two = a.row(10)
    two.add(a.btn("切换手机", R.drawable.ic_phone) { a.openOverlay(::phonesSheet) }, WRAP, 56)
    two.add(a.btn("配对新手机", R.drawable.ic_plus) { FlowPage.bluetooth() }, WRAP, 56)
    return Page(body, two)
}

private val TITLES = arrayOf("未连接", "连接中", "已连接", "连接失败")

// ---------------------------------------------------------------- 设置

private val LOOKS = arrayOf("自动", "白天", "黑夜")

/** 界面大小的三个按钮，存的数字见 [Prefs.UI_SIZE]。 */
internal fun MainActivity.sizeChoice(itemW: Int = 0) =
    Segmented(this, arrayOf("小", "中", "大"), (Prefs[Prefs.UI_SIZE] - 1).coerceIn(0, 2), itemW) { Prefs[Prefs.UI_SIZE] = it + 1 }

fun commonPage(a: MainActivity): Page = Page(a.col().apply {
    setting("外观", "本应用界面，自动时跟随车灯", a.choice(Prefs.APPEARANCE, LOOKS), true)
    setting("投屏外观", "自动时跟随车灯", a.choice(Prefs.CAR_LOOK, LOOKS))
    setting("界面大小", "重连生效", a.sizeChoice())
    setting("转向提示", "显示到仪表和 HUD", a.toggle(Prefs.HUD))
    setting("方向盘切歌", "左右键切换上一首、下一首", a.toggle(Prefs.WHEEL))
    setting("自动连接", "发现上次的手机时自动连接", a.toggle(Prefs.AUTO_CONNECT))
})

fun displayPage(a: MainActivity): Page = Page(a.col().apply {
    val h = 72
    setting("外观", "本应用界面，自动时跟随车灯", a.choice(Prefs.APPEARANCE, LOOKS), true, h)
    setting("投屏外观", "自动时跟随车灯", a.choice(Prefs.CAR_LOOK, LOOKS), h = h)
    setting("界面大小", "重连生效", a.sizeChoice(), h = h)
    setting("帧率", "60 更流畅，重连生效", a.choice(Prefs.FPS, arrayOf("30", "60")), h = h)
    setting("程序坞", "CarPlay 的图标栏位置，重连生效", a.choice(Prefs.DOCK, arrayOf("左侧", "底部")), h = h)
    setting("车机顶栏", "显示车机的状态栏", a.toggle(Prefs.TOP_BAR), h = h)
    setting("车机底栏", "显示车机的快捷条", a.toggle(Prefs.BOTTOM_BAR), h = h)
})

fun naviPage(a: MainActivity): Page = Page(a.col().apply {
    val c = Theme.c
    val h = 72
    setting("转向提示", "显示到仪表和 HUD", a.toggle(Prefs.HUD), true, h)
    setting("一直显示", "不按提前距离，全程显示下一个转向", a.toggle(Prefs.HUD_ALWAYS), h = h)
    setting("屏蔽车机导航", "投屏时仪表和 HUD 不显示高德、腾讯的导航", a.toggle(Prefs.PHONE_NAVI), h = h)
    setting("仪表指南针", "手机导航时跟着车头方向转", a.toggle(Prefs.COMPASS), h = h)
    line()
    add(a.row().apply { add(a.caption("提前距离", "按车速（km/h）分四档，越快越早提示")) }, MATCH, h)
    val now = if (Car.speed < 0) -1 else if (Car.speed < 40) 0 else if (Car.speed < 80) 1 else if (Car.speed < 120) 2 else 3
    for (i in BANDS.indices) {
        line()
        val r = a.row(20)
        r.add(a.label(BANDS[i], 24), 124, WRAP)
        if (i == now) r.add(a.label("当前 ${Car.speed} km/h", 20, c.selTx, 600))
        r.space()
        val p = Prefs.LEAD[i]
        r.add(Stepper(a, Prefs[p], "米", 50, 2000, 50) { Prefs[p] = it })
        add(r, MATCH, 64)
    }
    setting("默认车速", "取不到车速时用", a.choice(Prefs.SPEED, arrayOf("慢 30", "中 60", "快 100")), h = h)
})

private val BANDS = arrayOf("40 以下", "40 – 80", "80 – 120", "120 以上")

fun mediaPage(a: MainActivity): Page = Page(a.col().apply {
    val h = 72
    setting("仪表曲目", "歌名和歌手显示到仪表", a.toggle(Prefs.METER_TRACK), true, h)
    // 图标要先有音源名才用得上：音源名关着时不显示那一行
    var icon = emptyList<View>()
    setting("仪表音源名", "投屏时显示 CarPlay 和专辑；切到爱趣听就打开本应用", Toggle(a, Prefs.on(Prefs.METER_NAME)) { on ->
        Prefs[Prefs.METER_NAME] = if (on) 1 else 0
        for (v in icon) v.visibility = if (on) View.VISIBLE else View.GONE
    }, h = h)
    setting("仪表图标", "仪表自带的 0 到 ${Meter.ICONS} 号",
        Stepper(a, Prefs[Prefs.METER_ICON], "", 0, Meter.ICONS, 1) { Prefs[Prefs.METER_ICON] = it }, h = h)
    icon = listOf(getChildAt(childCount - 2), getChildAt(childCount - 1))
    if (!Prefs.on(Prefs.METER_NAME)) for (v in icon) v.visibility = View.GONE
    setting("仪表歌词", "有车载歌词时显示歌词，否则显示歌名", a.toggle(Prefs.METER_LYRICS), h = h)
    setting("播报降音", "播报时压低音乐", a.toggle(Prefs.DUCK), h = h)
    setting("方向盘切歌", "左右键切换上一首、下一首", a.toggle(Prefs.WHEEL), h = h)
    setting("双击暂停", "连按两下上一首暂停；上一首会慢 0.4 秒", a.toggle(Prefs.DOUBLE_PAUSE), h = h)
    setting("语音键", "方向盘语音键叫 Siri 还是车机", a.choice(Prefs.VOICE_KEY, arrayOf("Siri", "车机语音")), h = h)
})

// 顺序：开机自启、自动连接在最前（用户 2026-12-28），再是怎么连，停用车机自带的应用；屏蔽激活页放最底下（用户 2026-12-27）
fun basePage(a: MainActivity): Page = Page(a.col().apply {
    val h = 72
    setting("开机自启", "车机上电后自动打开", a.toggle(Prefs.AUTO_START), true, h)
    setting("自动连接", "发现上次的手机时自动连接", a.toggle(Prefs.AUTO_CONNECT), h = h)
    setting("断开蓝牙", "投屏时手机蓝牙连回来就再断开", a.toggle(Prefs.STAY_CUT), h = h)
    setting("热点频段", "5 GHz 更快，重连生效", a.choice(Prefs.BAND, arrayOf("5 GHz", "2.4 GHz")), h = h)
    setting("有线连接", "插上 iPhone 时走有线；无线投屏时只充电", a.toggle(Prefs.WIRED), h = h)
    setting("拦截 MODE", "投屏时 MODE 键不切音源", a.toggle(Prefs.BLOCK_MODE), h = h)
    setting("停用车机语音", "省处理器；卸载前先关", a.toggle(Prefs.NO_SPEECH), h = h)
    setting("停用爱趣听", "省处理器；卸载前先关", a.toggle(Prefs.NO_FLOW), h = h)
    setting("停用车机微信", "省处理器；卸载前先关", a.toggle(Prefs.NO_WECHAT), h = h)
    setting("屏蔽激活页", "上电不弹 4G 激活和实名页；需开机自启，卸载前先关", a.toggle(Prefs.NO_SIM_PAGE), h = h)
    setting("自动检查更新", "有网时每 24 小时静默检查新版本，不自动下载", a.toggle(Prefs.AUTO_UPDATE), h = h)
    val avail = Updater.available
    val updateSub = when {
        Updater.stage == UpdateStage.READY -> "已下载新版本，点击立即安装"
        avail != null -> "发现新版本 ${avail.version}（当前 ${BuildConfig.VERSION_NAME}）"
        else -> "当前版本 ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）"
    }
    setting("软件更新", updateSub, a.btn(if (avail != null || Updater.stage == UpdateStage.READY) "查看更新" else "检查更新", R.drawable.ic_update, if (avail != null || Updater.stage == UpdateStage.READY) Btn.PRI else Btn.CTL) {
        a.openOverlay(::updateSheet)
    }.apply { minimumHeight = a.dp(56) }, h = h)
})

/** 两列等宽的格子，每格一个 View。 */
fun MainActivity.grid(columns: Int, gap: Int, cellH: Int, cells: List<View>): LinearLayout {
    val g = col(gap)
    var i = 0
    while (i < cells.size) {
        val r = row(gap)
        for (k in 0 until columns) {
            if (i + k < cells.size) r.add(cells[i + k], 0, MATCH, 1f) else r.add(View(this), 0, 0, 1f)
        }
        g.add(r, MATCH, cellH)
        i += columns
    }
    return g
}
