package com.camry.play.ui

import android.graphics.Color
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.camry.play.BuildConfig
import com.camry.play.Car
import com.camry.play.Cast
import com.camry.play.FlowPage
import com.camry.play.Link
import com.camry.play.MainActivity
import com.camry.play.Meter
import com.camry.play.Pref
import com.camry.play.Prefs
import com.camry.play.R
import com.camry.play.Session
import com.camry.play.WifiMode
import com.camry.play.update.UpdateStage
import com.camry.play.update.Updater

// ---------------------------------------------------------------- 首页：真实 iOS CarPlay 分屏仪表盘（左主地图/车况大卡 + 右上快捷控制 + 右下 Now Playing）

fun connectPage(a: MainActivity): Page {
    val c = Theme.c
    val sw = maxOf(1, a.dp(1))
    var trackDirty = false
    var paintTrackFn: (() -> Unit)? = null
    val root = object : LinearLayout(a) {
        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (visibility == View.VISIBLE && isAttachedToWindow && isShown && trackDirty) {
                trackDirty = false
                paintTrackFn?.invoke()
            }
        }
    }.apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.FILL_VERTICAL
        dividerDrawable = android.graphics.drawable.GradientDrawable().apply { setSize(a.dp(18), a.dp(18)) }
        showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
    }

    // ==================== 左侧 55%：CarPlay 标志性主视图大卡片 ====================
    val leftCard = FrameLayout(a)
    leftCard.background = box(c.heroStart, a.dp(26).toFloat(), sw, c.heroBd)
    leftCard.elevateCard(2f)

    val cockpitBg = HeroCarView(a)
    leftCard.put(cockpitBg, MATCH, MATCH)

    val leftOverlay = a.col(0)
    leftOverlay.setPadding(a.dp(26), a.dp(22), a.dp(26), a.dp(24))

    // 左卡顶栏：连接态状态胶囊 + 昼夜切换圆钮
    val topBar = a.row(10)
    val statePill = a.row(8, Gravity.CENTER)
    statePill.setPadding(a.dp(14), a.dp(7), a.dp(16), a.dp(7))
    val stateDot = statePill.add(View(a), 9, 9)
    val stateText = statePill.add(a.label("", 15, c.tx, 600))
    topBar.add(statePill, WRAP, WRAP)
    topBar.space()

    val lookBtn = FrameLayout(a)
    lookBtn.background = a.pressable(c.card, 23, 1, c.cardBd)
    lookBtn.put(LookModeIcon(a), 22, 22, Gravity.CENTER)
    lookBtn.setOnClickListener { Prefs[Prefs.APPEARANCE] = if (c.isNight) 1 else 2 }
    topBar.add(lookBtn, 46, 46)
    leftOverlay.add(topBar, MATCH, WRAP)

    leftOverlay.space()

    // 左卡主信息区：CarPlay 绿标 + 手机名 + 状态说明
    val idRow = a.row(18)
    val heroBadge = SquircleBadge(a, SquircleBadge.CARPLAY_IDLE)
    idRow.add(heroBadge, 80, 80)
    val idCol = a.col(1)
    val heroTitle = idCol.add(a.label("", 32, c.tx, 600).apply { letterSpacing = -0.02f })
    val phoneLine = idCol.add(a.label("", 19, c.tx, 500))
    val heroSub = idCol.add(a.label("", 14, c.mu, 400).apply { maxLines = 2 })
    idRow.add(idCol, 0, WRAP, 1f)
    leftOverlay.add(idRow, MATCH, WRAP, mb = 18)

    // 左卡底部操作区（已连接：主蓝「进入投屏」+「切换手机」+「+ 配对」；未连/连接中：4 段进度 + 主操作）
    val leftFooter = FrameLayout(a)
    leftOverlay.add(leftFooter, MATCH, WRAP)
    leftCard.put(leftOverlay, MATCH, MATCH)
    root.add(leftCard, 0, MATCH, 1.18f)

    // ==================== 右侧 45%：iOS CarPlay 上下双分屏卡片 ====================
    val rightCol = a.col(18)

    // 1) 右上卡片：快捷应用 2×2 宫格（导航 HUD / 显示画面 / 系统设置 / 软件更新）
    val topWidget = a.col(14)
    topWidget.background = box(c.card, a.dp(26).toFloat(), sw, c.cardBd)
    topWidget.elevateCard(2f)
    topWidget.setPadding(a.dp(22), a.dp(18), a.dp(22), a.dp(20))

    val twHead = a.row(10)
    twHead.add(a.label("CarPlay 快捷控制", 16, c.mu, 600), 0, WRAP, 1f)
    val linkPill = a.label("", 14, c.okTx, 600).apply {
        gravity = Gravity.CENTER
        setPadding(a.dp(12), a.dp(4), a.dp(12), a.dp(4))
        setOnClickListener { a.show(if (BuildConfig.DEBUG_PAGE) MainActivity.DEBUG_PAGE else MainActivity.LOG_PAGE) }
    }
    twHead.add(linkPill, WRAP, WRAP)
    topWidget.add(twHead, MATCH, WRAP)

    val quickGrid = FrameLayout(a)
    topWidget.add(quickGrid, MATCH, 0, 1f)
    rightCol.add(topWidget, MATCH, 0, 1.14f)

    // 2) 右下卡片：真实 iOS CarPlay Now Playing 音乐卡片
    val mediaWidget = a.col(0)
    mediaWidget.background = box(c.card, a.dp(26).toFloat(), sw, c.cardBd)
    mediaWidget.elevateCard(2f)
    mediaWidget.setPadding(a.dp(22), a.dp(18), a.dp(22), a.dp(18))

    val trackRow = a.row(16)
    trackRow.add(SquircleBadge(a, SquircleBadge.ALBUM), 72, 72)
    val trackCol = a.col(1)
    val songView = trackCol.add(a.label("", 21, c.tx, 600))
    val subSongView = trackCol.add(a.label("", 15, c.mu, 400))
    trackRow.add(trackCol, 0, WRAP, 1f)
    val eqBars = MiniEqBarsView(a)
    trackRow.add(eqBars, 24, 22)
    mediaWidget.add(trackRow, MATCH, WRAP)

    // 细长苹果风实时进度条 + 音频链路说明行
    var progFraction = 0f
    val progTrack = object : View(a) {
        private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(cv: android.graphics.Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val r = h / 2f
            p.color = Theme.c.ctl
            cv.drawRoundRect(0f, 0f, w, h, r, r, p)
            if (progFraction > 0f) {
                p.color = Theme.c.ac
                cv.drawRoundRect(0f, 0f, maxOf(h, w * progFraction.coerceIn(0f, 1f)), h, r, r, p)
            }
        }
    }
    mediaWidget.add(progTrack, MATCH, 6, mt = 16, mb = 8)

    val audioMetaRow = a.row(8)
    val audioSourceLabel = audioMetaRow.add(a.label("", 13, c.mu, 500), 0, WRAP, 1f)
    val audioHintLabel = audioMetaRow.add(a.label("", 13, c.mu, 400))
    mediaWidget.add(audioMetaRow, MATCH, WRAP)

    mediaWidget.space()

    // 底部播放控制 + 断开连接胶囊
    val mediaBottom = a.row(8)
    fun mediaBtn(glyphKind: Int, bgColor: Int, size: Int, keyCode: Int): Pair<FrameLayout, SolidMediaGlyph> {
        val g = SolidMediaGlyph(a, glyphKind)
        val f = FrameLayout(a).apply {
            background = a.pressable(bgColor, size / 2)
            put(g, 24, 24, Gravity.CENTER)
            setOnClickListener { Cast.uiMediaKey(keyCode) }
        }
        return f to g
    }
    val (prevBtn, _) = mediaBtn(SolidMediaGlyph.PREV, Color.TRANSPARENT, 50, 0)
    val (playBtn, playGlyph) = mediaBtn(SolidMediaGlyph.PLAY, c.ctl, 56, 2)
    val (nextBtn, _) = mediaBtn(SolidMediaGlyph.NEXT, Color.TRANSPARENT, 50, 1)
    mediaBottom.add(prevBtn, 50, 50)
    mediaBottom.add(playBtn, 56, 56)
    mediaBottom.add(nextBtn, 50, 50)
    mediaBottom.space()

    val mediaRightSlot = FrameLayout(a)
    mediaBottom.add(mediaRightSlot, WRAP, WRAP)
    mediaWidget.add(mediaBottom, MATCH, WRAP)

    rightCol.add(mediaWidget, MATCH, 0, 0.86f)
    root.add(rightCol, 0, MATCH, 1.0f)

    // ==================== 状态联动刷新 ====================
    var armed = false
    lateinit var refreshFn: () -> Unit
    val disarm = Runnable {
        armed = false
        if (root.isAttachedToWindow) refreshFn()
    }
    var timerLabel: TextView? = null
    var lastUpdateBadge = ""
    val tick = object : Runnable {
        override fun run() {
            if (!root.isAttachedToWindow || Session.state != Session.CONNECTING) return
            val sec = seconds((SystemClock.uptimeMillis() - Session.startedAt).toInt())
            timerLabel?.text = "连接中 ${sec}s"
            root.postDelayed(this, 150)
        }
    }

    fun paintTrack() {
        val s = Session
        val connected = s.state == Session.CONNECTED
        val linkKind = if (s.wired) "有线 USB" else if (Prefs[Prefs.BAND] == 0) "无线 5 GHz" else "无线 2.4 GHz"
        songView.text = Car.title.ifEmpty { if (connected) "CarPlay 音频已就绪" else "等待播放音频" }
        subSongView.text = if (Car.title.isNotEmpty()) {
            listOf(Car.artist, Car.album).filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { "Apple CarPlay 音频" }
        } else if (connected) {
            "$linkKind · ${seconds(Session.total(s.ms))} 秒建立连接"
        } else {
            "连接 CarPlay 后自动同步曲目与方向盘切歌"
        }
        playGlyph.kind = if (Car.playing) SolidMediaGlyph.PAUSE else SolidMediaGlyph.PLAY
        playGlyph.invalidate()
        eqBars.active = connected && (Car.playing || Car.title.isNotEmpty())
        progFraction = when {
            !connected -> 0f
            Car.durationMs > 0L -> (Car.elapsedMs.toFloat() / Car.durationMs.toFloat()).coerceIn(0.03f, 1f)
            Car.title.isNotEmpty() -> 0.34f
            else -> 0.16f
        }
        progTrack.invalidate()
        audioSourceLabel.text = if (connected) "AirPlay 直通 · $linkKind" else "CarPlay 音频通道待命"
        audioHintLabel.text = if (Prefs.on(Prefs.WHEEL)) "方向盘切歌已开启" else "支持触控切歌"
    }

    fun makeMiniTile(badgeKind: Int, title: String, sub: String, highlight: Boolean = false, onClick: () -> Unit): View {
        val tile = a.row(12)
        tile.background = a.pressable(c.cardSub, 18, 1, if (highlight) c.ok else c.cardBd)
        tile.setPadding(a.dp(14), 0, a.dp(12), 0)
        tile.add(SquircleBadge(a, badgeKind), 46, 46)
        val col = a.col(1)
        col.add(a.label(title, 18, c.tx, 600))
        col.add(a.label(sub, 13, if (highlight) c.okTx else c.mu, if (highlight) 600 else 400))
        tile.add(col, 0, WRAP, 1f)
        tile.add(a.icon(R.drawable.ic_cr, c.chev), 18, 18)
        tile.setOnClickListener { onClick() }
        return tile
    }

    fun refresh() {
        if (!root.isAttachedToWindow) return
        val s = Session
        val mode = WifiMode.wrong
        root.removeCallbacks(tick)
        timerLabel = null
        cockpitBg.connState = s.state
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
                statePill.background = box(c.okBg, a.dp(18).toFloat())
                stateDot.background = box(c.ok, a.dp(5).toFloat())
                stateText.text = "已连接 · $linkKind · ${seconds(Session.total(s.ms))}s"
                stateText.setTextColor(c.okTx)
                heroTitle.text = "Apple CarPlay"
                phoneLine.text = s.phone
                phoneLine.visibility = View.VISIBLE
                heroSub.text = "连接成功 · 点击「进入投屏」切换全屏画面"
                heroSub.setTextColor(c.mu)
                linkPill.text = "${seconds(Session.total(s.ms))}s · 链路正常"
                linkPill.background = a.pressable(c.okBg, 14)
                linkPill.setTextColor(c.okTx)
            }
            Session.CONNECTING -> {
                statePill.background = box(c.sel, a.dp(18).toFloat())
                stateDot.background = box(c.ac, a.dp(5).toFloat())
                stateText.setTextColor(c.selTx)
                timerLabel = stateText
                heroTitle.text = "正在连接…"
                phoneLine.text = s.phone
                phoneLine.visibility = if (s.phone.isNotEmpty()) View.VISIBLE else View.GONE
                heroSub.text = if (s.hint.isNotEmpty()) s.hint else "正在通过 $linkKind 建立会话"
                heroSub.setTextColor(c.mu)
                linkPill.text = "查看日志"
                linkPill.background = a.pressable(c.sel, 14)
                linkPill.setTextColor(c.selTx)
                tick.run()
            }
            Session.FAILED -> {
                statePill.background = box(c.badBg, a.dp(18).toFloat())
                stateDot.background = box(c.bad, a.dp(5).toFloat())
                stateText.text = "连接失败"
                stateText.setTextColor(c.bad)
                heroTitle.text = "CarPlay 未就绪"
                phoneLine.visibility = View.GONE
                heroSub.text = if (s.hint.isNotEmpty()) "${s.error} · ${s.hint}" else s.error
                heroSub.setTextColor(c.bad)
                linkPill.text = "诊断排错 ›"
                linkPill.background = a.pressable(c.badBg, 14)
                linkPill.setTextColor(c.bad)
            }
            else -> {
                statePill.background = box(c.ctl, a.dp(18).toFloat())
                stateDot.background = box(c.off, a.dp(5).toFloat())
                stateText.text = if (mode.isEmpty()) "等待接入 · $linkKind" else "Wi-Fi 异常：$mode"
                stateText.setTextColor(if (mode.isEmpty()) c.mu else c.warnTx)
                heroTitle.text = "Apple CarPlay"
                phoneLine.visibility = View.GONE
                heroSub.text = if (mode.isEmpty()) "插上 iPhone 数据线，或打开蓝牙靠近车机即可自动连接"
                else "车机的 Wi-Fi 设成了「$mode」，上电后热点会被关掉"
                heroSub.setTextColor(if (mode.isEmpty()) c.mu else c.warnTx)
                linkPill.text = "运行诊断 ›"
                linkPill.background = a.pressable(c.ctl, 14)
                linkPill.setTextColor(c.mu)
            }
        }

        // 左卡底部操作栏
        leftFooter.removeAllViews()
        val footerCol = a.col(12)
        if (s.state != Session.CONNECTED) {
            val wifiLabel = if (Prefs[Prefs.BAND] == 0) "5G 热点" else "2.4G 热点"
            val stages = if (s.wired) arrayOf("USB", "鉴权", "网络", "画面") else arrayOf("蓝牙", "鉴权", wifiLabel, "画面")
            val known = Session.total(s.prev) > 0
            val stageRow = a.row(8)
            for (idx in 0 until Session.STAGES) {
                val past = s.state != Session.IDLE && idx < s.stage
                val active = s.state == Session.CONNECTING && idx == s.stage
                val broken = s.state == Session.FAILED && idx == s.broken
                val chipBg = when {
                    broken -> c.badBg
                    active -> c.sel
                    past -> c.okBg
                    else -> c.ctl
                }
                val chipFg = when {
                    broken -> c.bad
                    active -> c.selTx
                    past -> c.okTx
                    else -> c.mu
                }
                val valTxt = when {
                    broken -> "失败"
                    active -> "进行中"
                    past -> "${seconds(s.ms[idx])}s"
                    known -> "${seconds(s.prev[idx])}s"
                    else -> "等待"
                }
                val chip = a.col(0, Gravity.CENTER_VERTICAL)
                chip.background = box(chipBg, a.dp(12).toFloat())
                chip.setPadding(a.dp(12), 0, a.dp(12), 0)
                chip.add(a.label(stages[idx], 13, chipFg, 500))
                chip.add(a.label(valTxt, 16, chipFg, 600))
                stageRow.add(chip, 0, 58, 1f)
            }
            footerCol.add(stageRow, MATCH, WRAP)
        }

        val btnRow = a.row(10)
        val primaryLabel = when (s.state) {
            Session.CONNECTED -> "进入投屏"
            Session.CONNECTING -> "取消连接"
            Session.FAILED -> "重新连接"
            else -> "立即连接"
        }
        val primaryBg = if (s.state == Session.CONNECTING) c.ctl else c.ac
        val primaryFg = if (s.state == Session.CONNECTING) c.tx else c.acTx
        val primaryBtn = a.row(8, Gravity.CENTER).apply {
            background = a.pressable(primaryBg, 27)
            setPadding(a.dp(20), 0, a.dp(20), 0)
            if (s.state == Session.CONNECTED) add(a.icon(R.drawable.ic_cast, primaryFg), 20, 20)
            add(a.label(primaryLabel, 19, primaryFg, 600))
            setOnClickListener {
                when (s.state) {
                    Session.CONNECTED -> a.showProjection()
                    Session.CONNECTING -> Link.cancel()
                    else -> Link.retry(a)
                }
            }
        }
        btnRow.add(primaryBtn, 0, 54, 1f)

        if (mode.isNotEmpty() && s.state != Session.CONNECTED && s.state != Session.CONNECTING) {
            val fixBtn = a.label("改成 Wi-Fi", 16, c.warnTx, 600).apply {
                gravity = Gravity.CENTER
                background = a.pressable(c.warnBg, 27)
                setPadding(a.dp(16), 0, a.dp(16), 0)
                setOnClickListener { WifiMode.fix() }
            }
            btnRow.add(fixBtn, WRAP, 54)
        }

        val switchBtn = a.row(6, Gravity.CENTER).apply {
            background = a.pressable(c.ctl, 27)
            setPadding(a.dp(16), 0, a.dp(16), 0)
            add(a.icon(R.drawable.ic_phone, c.tx), 18, 18)
            add(a.label("切换手机", 16, c.tx, 500))
            setOnClickListener { a.openOverlay(::phonesSheet) }
        }
        btnRow.add(switchBtn, WRAP, 54)

        val pairBtn = a.row(5, Gravity.CENTER).apply {
            background = a.pressable(c.ctl, 27)
            setPadding(a.dp(14), 0, a.dp(14), 0)
            add(a.icon(R.drawable.ic_plus, c.tx), 17, 17)
            add(a.label("配对", 16, c.tx, 500))
            setOnClickListener { FlowPage.bluetooth() }
        }
        btnRow.add(pairBtn, WRAP, 54)
        footerCol.add(btnRow, MATCH, WRAP)
        leftFooter.put(footerCol, MATCH, WRAP)

        // 右上 2×2 快捷卡片
        quickGrid.removeAllViews()
        val avail = Updater.available
        val updateReady = Updater.stage == UpdateStage.READY
        lastUpdateBadge = "$updateReady|${avail?.version.orEmpty()}"
        val updateSub = when {
            updateReady -> "待安装"
            avail != null -> "新版 ${avail.version}"
            else -> "v${BuildConfig.VERSION_NAME}"
        }
        val naviSub = if (Prefs.on(Prefs.HUD)) (if (Prefs.on(Prefs.HUD_ALWAYS)) "HUD 常驻" else "动态提前") else "已关闭"
        val dispSub = "${arrayOf("小", "中", "大")[(Prefs[Prefs.UI_SIZE] - 1).coerceIn(0, 2)]} · ${if (Prefs.on(Prefs.FPS)) "60fps" else "30fps"}"
        val sysSub = if (Prefs.on(Prefs.AUTO_START)) "自启 · ${if (Prefs.on(Prefs.WIRED)) "有线开" else "仅无线"}" else "手动打开"
        val gridCol = a.col(12)
        val r1 = a.row(12)
        r1.add(makeMiniTile(SquircleBadge.NAVI, "导航 HUD", naviSub) { a.show(3) }, 0, MATCH, 1f)
        r1.add(makeMiniTile(SquircleBadge.DISPLAY, "显示画面", dispSub) { a.show(2) }, 0, MATCH, 1f)
        val r2 = a.row(12)
        r2.add(makeMiniTile(SquircleBadge.SYSTEM, "系统设置", sysSub) { a.show(5) }, 0, MATCH, 1f)
        r2.add(makeMiniTile(SquircleBadge.UPDATE, "软件更新", updateSub, avail != null || updateReady) { a.openOverlay(::updateSheet) }, 0, MATCH, 1f)
        gridCol.add(r1, MATCH, 0, 1f)
        gridCol.add(r2, MATCH, 0, 1f)
        quickGrid.put(gridCol, MATCH, MATCH)

        // 右下卡片右侧按钮（已连接显示二次确认「断开连接」，未连接显示「日志诊断」）
        mediaRightSlot.removeAllViews()
        if (s.state == Session.CONNECTED) {
            val offWrap = FrameLayout(a).apply {
                background = if (armed) a.pressable(c.bad, 22) else a.pressable(c.badBg, 22, 1, c.bad)
                val lbl = a.label(if (armed) "确认断开" else "断开连接", 16, if (armed) c.badTx else c.bad, 600).apply {
                    gravity = Gravity.CENTER
                    setPadding(a.dp(16), 0, a.dp(16), 0)
                }
                put(lbl, WRAP, MATCH, Gravity.CENTER)
                setOnClickListener {
                    root.removeCallbacks(disarm)
                    if (armed) {
                        armed = false
                        Link.disconnect()
                    } else {
                        armed = true
                        refresh()
                        root.postDelayed(disarm, 3000)
                    }
                }
            }
            mediaRightSlot.put(offWrap, WRAP, 44)
        } else {
            val logBtn = a.label("媒体与方控 ›", 15, c.mu, 500).apply {
                gravity = Gravity.CENTER
                background = a.pressable(c.ctl, 20)
                setPadding(a.dp(14), 0, a.dp(14), 0)
                setOnClickListener { a.show(MainActivity.MEDIA_PAGE) }
            }
            mediaRightSlot.put(logBtn, WRAP, 42)
        }

        trackDirty = false
        paintTrack()
    }
    refreshFn = ::refresh
    paintTrackFn = ::paintTrack

    val onSession = Runnable { refresh() }
    // 下载进度每秒派发 4 次：只有「待安装 / 新版本」文案真变化时才重建快捷卡片，避免高频销毁重建 View
    val onUpdater = Runnable {
        if (!root.isAttachedToWindow) return@Runnable
        val badge = "${Updater.stage == UpdateStage.READY}|${Updater.available?.version.orEmpty()}"
        if (badge != lastUpdateBadge) refresh()
    }
    val onTrack = Runnable {
        if (!root.isAttachedToWindow) return@Runnable
        if (!root.isShown) {
            trackDirty = true
            return@Runnable
        }
        trackDirty = false
        paintTrack()
    }
    root.whileAttached(
        { Session.listen(onSession); Updater.listen(onUpdater); WifiMode.onChange = onSession; Car.onTrack = onTrack; refresh() },
        { Session.unlisten(onSession); Updater.unlisten(onUpdater); WifiMode.onChange = null; Car.onTrack = null; root.removeCallbacks(tick); root.removeCallbacks(disarm) },
    )

    return Page(root)
}

// ---------------------------------------------------------------- 设置二级页（iOS CarPlay 分组玻璃卡片）

private val LOOKS = arrayOf("自动", "白天", "黑夜")

internal fun MainActivity.sizeChoice(itemW: Int = 0) =
    Segmented(this, arrayOf("小", "中", "大"), (Prefs[Prefs.UI_SIZE] - 1).coerceIn(0, 2), itemW) { Prefs[Prefs.UI_SIZE] = it + 1 }

fun commonPage(a: MainActivity): Page = Page(a.col().cardSurface().apply {
    val h = 72
    setting("外观", "本应用界面，自动时跟随车灯", a.choice(Prefs.APPEARANCE, LOOKS), true, h)
    setting("投屏外观", "自动时跟随车灯", a.choice(Prefs.CAR_LOOK, LOOKS), h = h)
    setting("界面大小", "重连生效", a.sizeChoice(), h = h)
    setting("转向提示", "显示到仪表和 HUD", a.toggle(Prefs.HUD), h = h)
    setting("方向盘切歌", "左右键切换上一首、下一首", a.toggle(Prefs.WHEEL), h = h)
    setting("自动连接", "发现上次的手机时自动连接", a.toggle(Prefs.AUTO_CONNECT), h = h)
})

fun displayPage(a: MainActivity): Page {
    val c = Theme.c
    val sw = maxOf(1, a.dp(1))
    val body = a.col(16)

    val preview = CarPlayPreviewView(a)
    val fpsTag = a.label("", 14, c.selTx, 600).apply {
        background = box(c.sel, a.dp(12).toFloat())
        setPadding(a.dp(11), a.dp(4), a.dp(11), a.dp(4))
    }
    val specLine = a.label("", 17, c.tx, 500)
    fun syncPreview() {
        fpsTag.text = if (Prefs.on(Prefs.FPS)) "60 FPS" else "30 FPS"
        val lookTxt = arrayOf("自动跟车灯", "白天", "黑夜")[Prefs[Prefs.CAR_LOOK].coerceIn(0, 2)]
        val szTxt = arrayOf("小", "中", "大")[(Prefs[Prefs.UI_SIZE] - 1).coerceIn(0, 2)]
        val dockTxt = if (Prefs.on(Prefs.DOCK)) "底部" else "左侧"
        specLine.text = "当前：$lookTxt · 界面$szTxt · 程序坞在$dockTxt"
        preview.invalidate()
    }
    syncPreview()

    val previewCard = a.row(24)
    previewCard.background = box(c.card, a.dp(20).toFloat(), sw, c.cardBd)
    previewCard.elevateCard(1.5f)
    previewCard.setPadding(a.dp(22), a.dp(16), a.dp(22), a.dp(16))
    previewCard.add(preview, 300, 168)

    val infoCol = a.col(8)
    val topRow = a.row(10)
    topRow.add(a.label("CarPlay 画面实时预览", 22, c.tx, 600))
    topRow.add(fpsTag)
    infoCol.add(topRow)
    infoCol.add(specLine)
    infoCol.add(a.label("1280×720 硬件直出（disreorder 低延迟 7–10 ms），缩放/帧率/程序坞重连生效", 14, c.mu).apply { maxLines = 2 })
    previewCard.add(infoCol, 0, WRAP, 1f)
    body.add(previewCard, MATCH, WRAP)

    val h = 70
    body.add(
        a.sectionCard("外观与画面规格") {
            setting("应用界面外观", "本软件白天 / 黑夜双模式，自动跟随车灯", a.choice(Prefs.APPEARANCE, LOOKS), true, h)
            setting("CarPlay 投屏外观", "独立设定投屏内的昼夜外观", a.choice(Prefs.CAR_LOOK, LOOKS), h = h)
            setting("界面缩放大小", "控制 CarPlay 图标与文字密度，重连生效", a.sizeChoice(), h = h)
            setting("帧率", "60 帧更流畅跟手，30 帧更省处理器，重连生效", a.choice(Prefs.FPS, arrayOf("30", "60")), h = h)
            setting("程序坞位置", "CarPlay 常用图标栏停靠左侧或底部，重连生效", a.choice(Prefs.DOCK, arrayOf("左侧", "底部")), h = h)
            setting("显示车机顶栏", "投屏时顶部保留原厂时间与空调栏", a.toggle(Prefs.TOP_BAR), h = h)
            setting("显示车机底栏", "投屏时底部保留原厂悬浮快捷条", a.toggle(Prefs.BOTTOM_BAR), h = h)
        },
        MATCH,
        WRAP,
    )

    val onPref: (Pref) -> Unit = { syncPreview() }
    body.whileAttached({ Prefs.listen(onPref); syncPreview() }, { Prefs.unlisten(onPref) })
    return Page(body)
}

fun naviPage(a: MainActivity): Page {
    val c = Theme.c
    val sw = maxOf(1, a.dp(1))
    val body = a.col(16)

    val cluster = ClusterPreviewView(a)
    val clusterFrame = FrameLayout(a).apply {
        background = box(0xFF0E1016.toInt(), a.dp(20).toFloat(), sw, c.cardBd)
        elevateCard(1.5f)
        put(cluster, MATCH, MATCH)
    }
    body.add(clusterFrame, MATCH, 152)

    val speedBadgeText = if (Car.speed >= 0) "车速 ${Car.speed} km/h · 车机在线" else "未获取实时车速 · 按默认档位"
    val speedBadge = a.label(speedBadgeText, 14, if (Car.speed >= 0) c.okTx else c.mu, 600)
    val h = 70
    val card = a.sectionCard("HUD 与仪表转向联动", speedBadge) {
        setting("HUD 转向提示", "手机导航的转向箭头、距离与路名推送到原车仪表和 HUD", a.toggle(Prefs.HUD), true, h)
        setting("全程常驻显示", "忽略提前距离阈值，全程显示下一个转向路口", a.toggle(Prefs.HUD_ALWAYS), h = h)
        setting("屏蔽车机自带导航", "投屏时拦截高德、腾讯地图写入仪表，避免箭头互抢", a.toggle(Prefs.PHONE_NAVI), h = h)
        setting("32 格仪表指南针", "融合 GPS 与车机陀螺仪，导航时平滑跟随车头朝向", a.toggle(Prefs.COMPASS), h = h)
        setting("默认车速", "取不到实时车速时使用的档位", a.choice(Prefs.SPEED, arrayOf("慢 30", "中 60", "快 100")), h = h)
    }

    val ri = (a.dp(20) - sw).coerceAtLeast(0).toFloat()
    val bandBox = a.col(10).apply {
        background = android.graphics.drawable.GradientDrawable().apply {
            setColor(c.cardSub)
            cornerRadii = floatArrayOf(0f, 0f, 0f, 0f, ri, ri, ri, ri)
        }
        setPadding(a.dp(24), a.dp(12), a.dp(24), a.dp(16))
    }
    bandBox.add(a.label("分车速提前提示距离（当前车速档位高亮）", 14, c.mu, 500))
    val now = if (Car.speed < 0) -1 else if (Car.speed < 40) 0 else if (Car.speed < 80) 1 else if (Car.speed < 120) 2 else 3
    val bandRow = a.row(12)
    for (i in BANDS.indices) {
        val cur = i == now
        val p = Prefs.LEAD[i]
        val cell = a.col(8).apply {
            background = box(c.card, a.dp(14).toFloat(), sw, if (cur) c.ok else c.cardBd)
            setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10))
        }
        val top = a.row()
        top.add(a.label(BANDS[i], 14, if (cur) c.tx else c.mu, 600), 0, WRAP, 1f)
        if (cur) top.add(a.label("当前", 13, c.okTx, 600))
        cell.add(top, MATCH, WRAP)

        val ctl = a.row()
        val valView: TextView = a.label("${Prefs[p]}m", 18, c.tx, 600).apply { gravity = Gravity.CENTER }
        fun stepBtn(glyph: String, delta: Int): View = a.label(glyph, 20, c.tx, 500).apply {
            gravity = Gravity.CENTER
            background = a.pressable(c.ctl, 10)
            setOnClickListener {
                val next = (Prefs[p] + delta).coerceIn(50, 2000)
                if (next != Prefs[p]) {
                    Prefs[p] = next
                    valView.text = "${next}m"
                }
            }
        }
        ctl.add(stepBtn("−", -50), 36, 36)
        ctl.add(valView, 0, WRAP, 1f)
        ctl.add(stepBtn("+", 50), 36, 36)
        cell.add(ctl, MATCH, WRAP)
        bandRow.add(cell, 0, WRAP, 1f)
    }
    bandBox.add(bandRow, MATCH, WRAP)
    card.line()
    card.addView(
        bandBox,
        LinearLayout.LayoutParams(MATCH, WRAP).apply { setMargins(sw, 0, sw, sw) },
    )
    body.add(card, MATCH, WRAP)

    val onPref: (Pref) -> Unit = { cluster.invalidate() }
    body.whileAttached({ Prefs.listen(onPref); cluster.invalidate() }, { Prefs.unlisten(onPref) })
    return Page(body)
}

private val BANDS = arrayOf("40 以下", "40 – 80", "80 – 120", "120 以上")

fun mediaPage(a: MainActivity): Page {
    val h = 70
    val body = a.col(16)
    body.add(
        a.sectionCard("原车仪表媒体显示") {
            setting("仪表显示曲目", "同步歌名与歌手到仪表盘媒体页", a.toggle(Prefs.METER_TRACK), true, h)
            var icon = emptyList<View>()
            setting("仪表音源名改为 CarPlay", "同时解锁第三行专辑；切到爱趣听自动打开本应用", Toggle(a, Prefs.on(Prefs.METER_NAME)) { on ->
                Prefs[Prefs.METER_NAME] = if (on) 1 else 0
                for (v in icon) v.visibility = if (on) View.VISIBLE else View.GONE
            }, h = h)
            setting("仪表图标", "仪表自带的 0 到 ${Meter.ICONS} 号",
                Stepper(a, Prefs[Prefs.METER_ICON], "", 0, Meter.ICONS, 1) { Prefs[Prefs.METER_ICON] = it }, h = h)
            icon = listOf(getChildAt(childCount - 2), getChildAt(childCount - 1))
            if (!Prefs.on(Prefs.METER_NAME)) for (v in icon) v.visibility = View.GONE
            setting("仪表显示车载歌词", "自动识别 QQ 音乐 / 网易云歌词，否则显示歌名", a.toggle(Prefs.METER_LYRICS), h = h)
            setting("播报自动降音", "导航播报时压低音乐声（同步原厂导航混音设置）", a.toggle(Prefs.DUCK), h = h)
        },
        MATCH,
        WRAP,
    )
    body.add(
        a.sectionCard("方向盘按键联动") {
            setting("方向盘切歌", "方向盘左右键切换上一首 / 下一首", a.toggle(Prefs.WHEEL), true, h)
            setting("双击上一首暂停", "连按两下上一首暂停播放（单击延迟 0.4 秒）", a.toggle(Prefs.DOUBLE_PAUSE), h = h)
            setting("方向盘语音键", "选择按下方向盘语音键唤起 Siri 或原车语音", a.choice(Prefs.VOICE_KEY, arrayOf("Siri", "车机语音")), h = h)
        },
        MATCH,
        WRAP,
    )
    return Page(body)
}

fun basePage(a: MainActivity): Page {
    val c = Theme.c
    val h = 70
    val body = a.col(16)
    body.add(
        a.sectionCard("启动与连接") {
            setting("开机自启", "车机上电后自动打开并挡住原厂桌面", a.toggle(Prefs.AUTO_START), true, h)
            setting("自动连接", "发现上次的 iPhone 自动开始连接", a.toggle(Prefs.AUTO_CONNECT), h = h)
            setting("有线连接", "插上 iPhone 自动走有线；无线投屏时插线只充电", a.toggle(Prefs.WIRED), h = h)
            setting("热点频段", "5 GHz 40 MHz 更流畅抗干扰，重连生效", a.choice(Prefs.BAND, arrayOf("5 GHz", "2.4 GHz")), h = h)
            setting("投屏时断开蓝牙", "避免来电时原厂蓝牙电话页面盖住 CarPlay", a.toggle(Prefs.STAY_CUT), h = h)
            setting("拦截 MODE 键", "投屏时按方向盘 MODE 键不切走音源", a.toggle(Prefs.BLOCK_MODE), h = h)
        },
        MATCH,
        WRAP,
    )

    val warnBadge = a.label("卸载 CamryPlay 前请先关闭", 14, c.warnTx, 600).apply {
        background = box(c.warnBg, a.dp(12).toFloat())
        setPadding(a.dp(12), a.dp(4), a.dp(12), a.dp(4))
    }
    body.add(
        a.sectionCard("原厂应用管理（持久化改动）", warnBadge, c.warn) {
            setting("停用车机语音", "省处理器与内存，减少无线音频断续", a.toggle(Prefs.NO_SPEECH), true, h)
            setting("停用原厂爱趣听", "避免与 CarPlay 抢占音源焦点", a.toggle(Prefs.NO_FLOW), h = h)
            setting("停用车机微信", "减少后台常驻进程占用", a.toggle(Prefs.NO_WECHAT), h = h)
            setting("屏蔽 4G 激活弹窗", "阻止上电 25 秒弹出的激活与实名认证页，需开机自启", a.toggle(Prefs.NO_SIM_PAGE), h = h)
        },
        MATCH,
        WRAP,
    )

    val updateBtn = a.btn("检查更新", R.drawable.ic_update, Btn.CTL) { a.openOverlay(::updateSheet) }.apply {
        minimumHeight = a.dp(46)
    }
    var updateSubView: TextView? = null
    body.add(
        a.sectionCard("软件在线更新") {
            setting("自动检查更新", "有网时每 24 小时静默检查新版本，不自动下载", a.toggle(Prefs.AUTO_UPDATE), true, h)
            setting("软件更新", "", updateBtn, h = h)
            val lastRow = getChildAt(childCount - 1) as LinearLayout
            updateSubView = (lastRow.getChildAt(0) as LinearLayout).getChildAt(1) as TextView
        },
        MATCH,
        WRAP,
    )
    var lastUpdateKey = ""
    fun syncUpdateRow() {
        val avail = Updater.available
        val ready = Updater.stage == UpdateStage.READY
        val key = "$ready|${avail?.version.orEmpty()}"
        if (key == lastUpdateKey) return
        lastUpdateKey = key
        updateSubView?.text = when {
            ready -> "已下载新版本，点击立即安装"
            avail != null -> "发现新版本 ${avail.version}（当前 ${BuildConfig.VERSION_NAME}）"
            else -> "当前版本 ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）"
        }
        updateBtn.set(
            if (avail != null || ready) "查看更新" else "检查更新",
            R.drawable.ic_update,
            if (avail != null || ready) Btn.PRI else Btn.CTL,
        )
    }
    val onUpdate = Runnable { if (body.isAttachedToWindow) syncUpdateRow() }
    body.whileAttached({ Updater.listen(onUpdate); syncUpdateRow() }, { Updater.unlisten(onUpdate) })
    syncUpdateRow()
    return Page(body)
}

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
