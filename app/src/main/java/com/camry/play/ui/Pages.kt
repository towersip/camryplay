package com.camry.play.ui

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.camry.play.BuildConfig
import com.camry.play.Car
import com.camry.play.Cast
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

// ---------------------------------------------------------------- 首页（CarPlay 通透座舱风）

fun connectPage(a: MainActivity): Page {
    val c = Theme.c
    val body = a.col(14)

    // 1) 全宽 CarPlay Hero 横幅（纯 Canvas 凯美瑞车头 + 发光 LED 大灯）
    val heroWrap = FrameLayout(a)
    heroWrap.background = gradientBox(
        intArrayOf(c.heroStart, c.heroMid, c.heroEnd),
        a.dp(24).toFloat(),
        maxOf(1, a.dp(1)),
        c.heroBd,
        GradientDrawable.Orientation.LEFT_RIGHT,
    )
    val heroCar = HeroCarView(a)
    heroWrap.put(heroCar, MATCH, MATCH)

    val heroRow = a.row(22)
    heroRow.setPadding(a.dp(28), 0, a.dp(28), 0)
    val heroBadge = SquircleBadge(a, SquircleBadge.CARPLAY_IDLE)
    heroRow.add(heroBadge, 80, 80)

    val heroInfo = a.col(6)
    val titleRow = a.row(12)
    val heroTitle = titleRow.add(a.label("", 36, c.tx, 600))
    val heroCta = titleRow.add(a.label("", 16, c.selTx, 600).apply {
        background = box(c.card, a.dp(14).toFloat(), maxOf(1, a.dp(1)), c.cardBd)
        setPadding(a.dp(14), a.dp(5), a.dp(14), a.dp(5))
    })
    heroInfo.add(titleRow)
    val heroSub = heroInfo.add(a.label("", 18, c.mu, 500))
    heroRow.add(heroInfo, 0, WRAP, 1f)
    heroWrap.put(heroRow, MATCH, MATCH)
    body.add(heroWrap, MATCH, 140)

    // 2) 3×2 舒展功能磁贴网格
    val gridWrap = a.col(12)
    body.add(gridWrap, MATCH, WRAP)

    // 3) 底部全宽胶囊卡片（已连接：CarPlay 音乐控制 + 断开连接；未连接/连接中/失败：四段连接进度 + 主操作）
    val bottomCard = FrameLayout(a)
    bottomCard.background = box(c.card, a.dp(22).toFloat(), maxOf(1, a.dp(1)), c.cardBd)
    body.add(bottomCard, MATCH, 96)

    var armed = false
    val disarm = Runnable {
        armed = false
        if (body.isAttachedToWindow) a.show(a.page)
    }
    val tick = object : Runnable {
        override fun run() {
            if (Session.state != Session.CONNECTING) return
            val sec = seconds((SystemClock.uptimeMillis() - Session.startedAt).toInt())
            heroCta.text = "已用时 ${sec}s · 取消"
            body.postDelayed(this, 150)
        }
    }

    fun makeTile(badgeKind: Int, title: String, sub: String, highlight: Boolean = false, onClick: () -> Unit): View {
        val tile = a.row(14)
        tile.background = a.pressable(c.card, 22, 1, if (highlight) c.ok else c.cardBd)
        tile.setPadding(a.dp(18), 0, a.dp(16), 0)
        tile.add(SquircleBadge(a, badgeKind), 54, 54)
        val txt = a.col(3)
        txt.add(a.label(title, 21, c.tx, 600))
        txt.add(a.label(sub, 15, if (highlight) c.okTx else c.mu, if (highlight) 600 else 400))
        tile.add(txt, 0, WRAP, 1f)
        tile.add(a.icon(R.drawable.ic_cr, c.chev), 20, 20)
        tile.setOnClickListener { onClick() }
        return tile
    }

    fun buildTiles() {
        gridWrap.removeAllViews()
        val avail = Updater.available
        val updateReady = Updater.stage == UpdateStage.READY
        val updateSub = when {
            updateReady -> "安装包已就绪，点此安装"
            avail != null -> "发现新版 ${avail.version}"
            else -> "当前 v${BuildConfig.VERSION_NAME}"
        }
        val naviSub = if (Prefs.on(Prefs.HUD)) {
            if (Prefs.on(Prefs.HUD_ALWAYS)) "HUD 常驻 · 指南针" else "动态提前 · 指南针"
        } else "转向提示已关"
        val mediaSub = if (Prefs.on(Prefs.METER_NAME)) "仪表 CarPlay · 方控" else "仪表曲目 · 方控"
        val dispSub = "${arrayOf("小", "中", "大")[(Prefs[Prefs.UI_SIZE] - 1).coerceIn(0, 2)]}尺寸 · ${if (Prefs.on(Prefs.FPS)) "60" else "30"} fps"
        val sysSub = "${if (Prefs.on(Prefs.AUTO_START)) "开机自启" else "手动打开"} · ${if (Prefs.on(Prefs.WIRED)) "有线开" else "仅无线"}"
        val diagSub = if (Session.state == Session.CONNECTED) "本次 ${seconds(Session.total(Session.ms))}s · 正常"
        else if (Session.state == Session.FAILED) "查看失败日志"
        else "运行日志 · 扫码导出"

        val cells = listOf(
            makeTile(SquircleBadge.NAVI, "导航 HUD", naviSub) { a.show(3) },
            makeTile(SquircleBadge.MEDIA, "媒体与方控", mediaSub) { a.show(4) },
            makeTile(SquircleBadge.DISPLAY, "显示画面", dispSub) { a.show(2) },
            makeTile(SquircleBadge.SYSTEM, "系统设置", sysSub) { a.show(5) },
            makeTile(SquircleBadge.UPDATE, "软件更新", updateSub, avail != null || updateReady) { a.openOverlay(::updateSheet) },
            makeTile(SquircleBadge.DIAG, if (BuildConfig.DEBUG_PAGE) "诊断与日志" else "运行日志", diagSub) {
                a.show(if (BuildConfig.DEBUG_PAGE) MainActivity.DEBUG_PAGE else MainActivity.LOG_PAGE)
            },
        )
        gridWrap.add(a.grid(3, 12, 94, cells), MATCH, WRAP)
    }

    fun refresh() {
        val s = Session
        val mode = WifiMode.wrong
        body.removeCallbacks(tick)
        heroCar.connState = s.state
        heroBadge.kind = when (s.state) {
            Session.CONNECTED -> SquircleBadge.CARPLAY_OK
            Session.CONNECTING -> SquircleBadge.CARPLAY_RUN
            Session.FAILED -> SquircleBadge.CARPLAY_FAIL
            else -> SquircleBadge.CARPLAY_IDLE
        }
        heroBadge.invalidate()

        val linkKind = if (s.wired) "有线 USB" else if (Prefs[Prefs.BAND] == 0) "无线 5 GHz" else "无线 2.4 GHz"
        when (s.state) {
            Session.CONNECTED -> {
                heroTitle.text = "已连接"
                heroCta.text = "进入投屏 ›"
                heroCta.setTextColor(c.okTx)
                heroSub.text = "Apple CarPlay · ${s.phone} · $linkKind · ${seconds(Session.total(s.ms))} 秒"
                heroSub.setTextColor(c.mu)
                heroWrap.setOnClickListener { a.showProjection() }
            }
            Session.CONNECTING -> {
                heroTitle.text = "连接中"
                heroCta.setTextColor(c.selTx)
                heroSub.text = if (s.hint.isNotEmpty()) s.hint else "正在通过 $linkKind 连接 ${s.phone}..."
                heroSub.setTextColor(c.mu)
                heroWrap.setOnClickListener { Link.cancel() }
                tick.run()
            }
            Session.FAILED -> {
                heroTitle.text = "连接失败"
                heroCta.text = "重新连接 ›"
                heroCta.setTextColor(c.bad)
                heroSub.text = if (s.hint.isNotEmpty()) "${s.error} · ${s.hint}" else s.error
                heroSub.setTextColor(c.bad)
                heroWrap.setOnClickListener { Link.retry(a) }
            }
            else -> {
                heroTitle.text = "未连接"
                heroCta.text = "立即连接 ›"
                heroCta.setTextColor(c.selTx)
                heroSub.text = if (mode.isEmpty()) "插上 iPhone 或打开手机蓝牙靠近车机，会自动连接"
                else "车机的 Wi-Fi 设成了「$mode」，上电后热点会被关掉"
                heroSub.setTextColor(if (mode.isEmpty()) c.mu else c.warnTx)
                heroWrap.setOnClickListener { Link.retry(a) }
            }
        }

        buildTiles()
        bottomCard.removeAllViews()

        if (s.state == Session.CONNECTED) {
            val bar = a.row(14)
            bar.setPadding(a.dp(20), 0, a.dp(20), 0)
            bar.add(SquircleBadge(a, SquircleBadge.ALBUM), 58, 58)

            val trackBox = a.col(3)
            val song = Car.title.ifEmpty { "CarPlay 音频已就绪" }
            val subSong = if (Car.title.isNotEmpty()) {
                listOf(Car.artist, Car.album).filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { "Apple CarPlay 音频" }
            } else {
                "${s.phone} · $linkKind · ${seconds(Session.total(s.ms))} 秒"
            }
            trackBox.add(a.label(song, 20, c.tx, 600))
            trackBox.add(a.label(subSong, 15, c.mu))
            bar.add(trackBox, 0, WRAP, 1f)

            fun mediaBtn(iconRes: Int, bgColor: Int, keyCode: Int): View = FrameLayout(a).apply {
                background = a.pressable(bgColor, 26)
                put(a.icon(iconRes, c.tx), 24, 24, Gravity.CENTER)
                setOnClickListener { Cast.mediaKey(keyCode) }
            }
            bar.add(mediaBtn(R.drawable.ic_prev, Color.TRANSPARENT, 0), 48, 48)
            bar.add(mediaBtn(R.drawable.ic_play, c.ctl, 2), 52, 52)
            bar.add(mediaBtn(R.drawable.ic_next, Color.TRANSPARENT, 1), 48, 48)

            bar.add(View(a).apply { setBackgroundColor(c.cardBd) }, 1, 40, ml = 6, mr = 6)

            if (armed) bar.add(a.label("3 秒后取消", 16, c.mu))
            val offBtn = a.btn(if (armed) "确认断开" else "断开连接", R.drawable.ic_power, if (armed) Btn.DANGER_ON else Btn.DANGER) {
                body.removeCallbacks(disarm)
                if (armed) {
                    armed = false
                    Link.disconnect()
                } else {
                    armed = true
                    refresh()
                    body.postDelayed(disarm, 3000)
                }
            }
            bar.add(offBtn, WRAP, 54)
            bottomCard.put(bar, MATCH, MATCH)
        } else {
            val bar = a.row(12)
            bar.setPadding(a.dp(20), 0, a.dp(20), 0)
            val stages = if (s.wired) arrayOf("USB", "鉴权", "网络", "画面") else arrayOf("蓝牙", "鉴权", "5G 热点", "画面")
            val known = Session.total(s.prev) > 0
            for (idx in 0 until Session.STAGES) {
                val past = s.state != Session.IDLE && idx < s.stage
                val active = s.state == Session.CONNECTING && idx == s.stage
                val broken = s.state == Session.FAILED && idx == s.broken
                val chipBg = when {
                    broken -> c.badBg
                    active -> c.sel
                    past -> c.okBg
                    else -> c.cardSub
                }
                val chipFg = when {
                    broken -> c.bad
                    active -> c.selTx
                    past -> c.okTx
                    else -> c.mu
                }
                val valTxt = when {
                    broken -> "超时失败"
                    active -> "进行中..."
                    past -> "${seconds(s.ms[idx])}s"
                    known -> "上次 ${seconds(s.prev[idx])}s"
                    else -> "等待"
                }
                val chip = a.col(2, Gravity.CENTER_VERTICAL)
                chip.background = box(chipBg, a.dp(13).toFloat())
                chip.setPadding(a.dp(12), 0, a.dp(12), 0)
                chip.add(a.label(stages[idx], 14, chipFg, 500))
                chip.add(a.label(valTxt, 17, chipFg, 600))
                bar.add(chip, 0, 62, 1f)
            }
            if (mode.isNotEmpty() && s.state != Session.CONNECTING) {
                bar.add(a.btn("改成 Wi-Fi") { WifiMode.fix() }, WRAP, 54)
            }
            when (s.state) {
                Session.CONNECTING -> {
                    bar.add(a.btn("取消") { Link.cancel() }, WRAP, 54)
                }
                Session.FAILED -> {
                    bar.add(a.btn("查看日志", R.drawable.ic_log) { a.show(MainActivity.LOG_PAGE) }, WRAP, 54)
                    bar.add(a.btn("重试", 0, Btn.PRI) { Link.retry(a) }, WRAP, 54)
                }
                else -> {
                    bar.add(a.btn("连接", 0, Btn.PRI) { Link.retry(a) }, WRAP, 54)
                }
            }
            bottomCard.put(bar, MATCH, MATCH)
        }
    }

    val onSession = Runnable { refresh() }
    body.whileAttached(
        { Session.listen(onSession); Updater.listen(onSession); WifiMode.onChange = onSession; refresh() },
        { Session.unlisten(onSession); Updater.unlisten(onSession); WifiMode.onChange = null; body.removeCallbacks(tick); body.removeCallbacks(disarm) },
    )

    // 右上角：昼夜快速切换按钮 + 参考图同款合并胶囊「切换手机 | + 配对新手机」
    val rightActions = a.row(10)
    val lookToggle = a.btn(if (c.isNight) "白天" else "黑夜", 0, Btn.CTL) {
        Prefs[Prefs.APPEARANCE] = if (c.isNight) 1 else 2
    }
    rightActions.add(lookToggle, WRAP, 52)

    val pill = a.row(0)
    pill.background = box(c.card, a.dp(26).toFloat(), maxOf(1, a.dp(1)), c.cardBd)
    val switchPhone = a.row(8, Gravity.CENTER)
    switchPhone.background = a.pressable(Color.TRANSPARENT, 26)
    switchPhone.setPadding(a.dp(18), 0, a.dp(18), 0)
    switchPhone.add(a.icon(R.drawable.ic_phone, c.tx), 20, 20)
    switchPhone.add(a.label("切换手机", 18, c.tx, 500))
    switchPhone.setOnClickListener { a.openOverlay(::phonesSheet) }

    val pairPhone = a.row(6, Gravity.CENTER)
    pairPhone.background = a.pressable(Color.TRANSPARENT, 26)
    pairPhone.setPadding(a.dp(18), 0, a.dp(18), 0)
    pairPhone.add(a.icon(R.drawable.ic_plus, c.tx), 18, 18)
    pairPhone.add(a.label("配对新手机", 18, c.tx, 500))
    pairPhone.setOnClickListener { FlowPage.bluetooth() }

    pill.add(switchPhone, WRAP, 52)
    pill.add(View(a).apply { setBackgroundColor(c.cardBd) }, 1, 24)
    pill.add(pairPhone, WRAP, 52)
    rightActions.add(pill, WRAP, 52)

    val sub = when (Session.state) {
        Session.CONNECTED -> "连接成功 · 享受智能驾驶体验"
        Session.CONNECTING -> "正在建立 CarPlay 连接"
        Session.FAILED -> "连接遇到问题 · 请查看下方提示"
        else -> "等待 iPhone 接入 · 支持有线与无线"
    }
    return Page(body, rightActions, sub)
}

// ---------------------------------------------------------------- 设置

private val LOOKS = arrayOf("自动", "白天", "黑夜")

/** 界面大小的三个按钮，存的数字见 [Prefs.UI_SIZE]。 */
internal fun MainActivity.sizeChoice(itemW: Int = 0) =
    Segmented(this, arrayOf("小", "中", "大"), (Prefs[Prefs.UI_SIZE] - 1).coerceIn(0, 2), itemW) { Prefs[Prefs.UI_SIZE] = it + 1 }

fun commonPage(a: MainActivity): Page = Page(a.col().cardSurface().apply {
    setting("外观", "本应用界面，自动时跟随车灯", a.choice(Prefs.APPEARANCE, LOOKS), true)
    setting("投屏外观", "自动时跟随车灯", a.choice(Prefs.CAR_LOOK, LOOKS))
    setting("界面大小", "重连生效", a.sizeChoice())
    setting("转向提示", "显示到仪表和 HUD", a.toggle(Prefs.HUD))
    setting("方向盘切歌", "左右键切换上一首、下一首", a.toggle(Prefs.WHEEL))
    setting("自动连接", "发现上次的手机时自动连接", a.toggle(Prefs.AUTO_CONNECT))
})

fun displayPage(a: MainActivity): Page = Page(a.col().cardSurface().apply {
    val h = 72
    setting("外观", "本应用界面，自动时跟随车灯", a.choice(Prefs.APPEARANCE, LOOKS), true, h)
    setting("投屏外观", "自动时跟随车灯", a.choice(Prefs.CAR_LOOK, LOOKS), h = h)
    setting("界面大小", "重连生效", a.sizeChoice(), h = h)
    setting("帧率", "60 更流畅，重连生效", a.choice(Prefs.FPS, arrayOf("30", "60")), h = h)
    setting("程序坞", "CarPlay 的图标栏位置，重连生效", a.choice(Prefs.DOCK, arrayOf("左侧", "底部")), h = h)
    setting("车机顶栏", "显示车机的状态栏", a.toggle(Prefs.TOP_BAR), h = h)
    setting("车机底栏", "显示车机的快捷条", a.toggle(Prefs.BOTTOM_BAR), h = h)
})

fun naviPage(a: MainActivity): Page = Page(a.col().cardSurface().apply {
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
        r.add(a.label(BANDS[i], 22), 124, WRAP)
        if (i == now) r.add(a.label("当前 ${Car.speed} km/h", 18, c.selTx, 600))
        r.space()
        val p = Prefs.LEAD[i]
        r.add(Stepper(a, Prefs[p], "米", 50, 2000, 50) { Prefs[p] = it })
        add(r, MATCH, 64)
    }
    setting("默认车速", "取不到车速时用", a.choice(Prefs.SPEED, arrayOf("慢 30", "中 60", "快 100")), h = h)
})

private val BANDS = arrayOf("40 以下", "40 – 80", "80 – 120", "120 以上")

fun mediaPage(a: MainActivity): Page = Page(a.col().cardSurface().apply {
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

// 顺序：开机自启、自动连接在最前（用户 2026-12-28），再是怎么连，停用车机自带的应用；屏蔽激活页与在线更新放最底下
fun basePage(a: MainActivity): Page = Page(a.col().cardSurface().apply {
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
    }.apply { minimumHeight = a.dp(54) }, h = h)
})

/** 多列等宽的格子，每格一个 View。 */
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
