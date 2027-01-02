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
    var refreshPending = false
    var refreshFn: (() -> Unit)? = null
    var windowHidden = false
    val root = object : LinearLayout(a) {
        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (isShown && !windowHidden && refreshPending && isAttachedToWindow) refreshFn?.invoke()
        }

        override fun onWindowVisibilityChanged(visibility: Int) {
            super.onWindowVisibilityChanged(visibility)
            windowHidden = visibility != View.VISIBLE
            if (isShown && !windowHidden && refreshPending && isAttachedToWindow) refreshFn?.invoke()
        }
    }.apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.FILL_VERTICAL
        dividerDrawable = android.graphics.drawable.GradientDrawable().apply { setSize(a.dp(16), a.dp(16)) }
        showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
    }

    // ==================== 左侧 54%：CarPlay 标志性主视图大卡片 ====================
    val leftCard = FrameLayout(a)
    leftCard.background = box(c.heroStart, a.dp(26).toFloat(), sw, c.heroBd)
    leftCard.elevateCard(2f)

    val cockpitBg = HeroCarView(a)
    leftCard.put(cockpitBg, MATCH, MATCH)

    val leftOverlay = a.col(0)
    leftOverlay.setPadding(a.dp(22), a.dp(18), a.dp(22), a.dp(20))

    // 左卡顶栏：连接态状态胶囊 + 昼夜切换圆钮
    val topBar = a.row(10)
    val statePill = a.row(8, Gravity.CENTER)
    statePill.setPadding(a.dp(14), a.dp(7), a.dp(16), a.dp(7))
    val stateDot = statePill.add(View(a), 10, 10)
    val stateText = statePill.add(a.label("", 17, c.tx, 600))
    topBar.add(statePill, WRAP, WRAP)
    topBar.space()

    val lookBtn = FrameLayout(a)
    lookBtn.background = a.pressable(c.card, 25, 1, c.cardBd)
    lookBtn.putZ(LookModeIcon(a), 24, 24, Gravity.CENTER)
    lookBtn.setOnClickListener { Prefs[Prefs.APPEARANCE] = if (c.isNight) 1 else 2 }
    topBar.addZ(lookBtn, 50, 50)
    leftOverlay.add(topBar, MATCH, WRAP)

    leftOverlay.space()

    // 左卡主信息区：CarPlay 绿标 + 手机名 + 状态说明
    val idRow = a.row(16)
    val heroBadge = SquircleBadge(a, SquircleBadge.CARPLAY_IDLE)
    idRow.add(heroBadge, 84, 84)
    val idCol = a.col(2)
    val heroTitle = idCol.add(a.label("", 34, c.tx, 600).apply { letterSpacing = -0.02f })
    val phoneLine = idCol.add(a.label("", 22, c.tx, 500))
    val heroSub = idCol.add(a.label("", 17, c.mu, 400).apply { maxLines = 2 })
    idRow.add(idCol, 0, WRAP, 1f)
    leftOverlay.add(idRow, MATCH, WRAP, mb = 16)

    // 左卡底部操作区（已连接：主按钮「进入投屏」+「切换手机」+「+ 配对」；未连/连接中：4 段进度 + 主操作）
    val leftFooter = a.col(12)
    leftOverlay.add(leftFooter, MATCH, WRAP)
    leftCard.put(leftOverlay, MATCH, MATCH)
    root.add(leftCard, 0, MATCH, 1.15f)

    // ==================== 右侧 46%：iOS CarPlay 上下双分屏卡片 ====================
    val rightCol = a.col(16)

    // 1) 右上卡片：快捷应用 2×2 宫格（导航 HUD / 显示画面 / 系统设置 / 软件更新）
    val topWidget = a.col(12)
    topWidget.background = box(c.card, a.dp(26).toFloat(), sw, c.cardBd)
    topWidget.elevateCard(2f)
    topWidget.setPadding(a.dp(18), a.dp(16), a.dp(18), a.dp(16))

    val twHead = a.row(10)
    twHead.add(a.label("CarPlay 快捷控制", 18, c.mu, 600), 0, WRAP, 1f)
    val linkPill = a.label("", 16, c.okTx, 600).apply {
        gravity = Gravity.CENTER
        setPadding(a.dp(12), a.dp(4), a.dp(12), a.dp(4))
        setOnClickListener { a.show(if (Prefs.debugPageEnabled) MainActivity.DEBUG_PAGE else MainActivity.LOG_PAGE) }
    }
    twHead.add(linkPill, WRAP, WRAP)
    topWidget.add(twHead, MATCH, WRAP)

    val quickGrid = FrameLayout(a)
    topWidget.add(quickGrid, MATCH, 0, 1f)
    rightCol.add(topWidget, MATCH, 0, 1.10f)

    // 2) 右下卡片：真实 iOS CarPlay Now Playing 音乐卡片
    val mediaWidget = a.col(0)
    mediaWidget.background = box(c.card, a.dp(26).toFloat(), sw, c.cardBd)
    mediaWidget.elevateCard(2f)
    mediaWidget.setPadding(a.dp(18), a.dp(16), a.dp(18), a.dp(16))

    val trackRow = a.row(14)
    trackRow.add(SquircleBadge(a, SquircleBadge.ALBUM), 74, 74)
    val trackCol = a.col(2)
    val songView = trackCol.add(a.label("", 23, c.tx, 600))
    val subSongView = trackCol.add(a.label("", 17, c.mu, 400))
    trackRow.add(trackCol, 0, WRAP, 1f)
    val eqBars = MiniEqBarsView(a)
    trackRow.add(eqBars, 26, 24)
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
    mediaWidget.add(progTrack, MATCH, 7, mt = 14, mb = 8)

    val audioMetaRow = a.row(8)
    val audioSourceLabel = audioMetaRow.add(a.label("", 15, c.mu, 500), 0, WRAP, 1f)
    val audioHintLabel = audioMetaRow.add(a.label("", 15, c.mu, 400))
    mediaWidget.add(audioMetaRow, MATCH, WRAP)

    mediaWidget.space()

    // 底部播放控制 + 断开连接胶囊
    val mediaBottom = a.row(8)
    fun mediaBtn(glyphKind: Int, bgColor: Int, size: Int, keyCode: Int): Pair<FrameLayout, SolidMediaGlyph> {
        val g = SolidMediaGlyph(a, glyphKind)
        val f = FrameLayout(a).apply {
            background = a.pressable(bgColor, size / 2)
            put(g, 26, 26, Gravity.CENTER)
            setOnClickListener { Cast.uiMediaKey(keyCode) }
        }
        return f to g
    }
    val (prevBtn, _) = mediaBtn(SolidMediaGlyph.PREV, Color.TRANSPARENT, 52, 0)
    val (playBtn, playGlyph) = mediaBtn(SolidMediaGlyph.PLAY, c.ctl, 58, 2)
    val (nextBtn, _) = mediaBtn(SolidMediaGlyph.NEXT, Color.TRANSPARENT, 52, 1)
    mediaBottom.add(prevBtn, 52, 52)
    mediaBottom.add(playBtn, 58, 58)
    mediaBottom.add(nextBtn, 52, 52)
    mediaBottom.space()

    val mediaRightSlot = FrameLayout(a)
    mediaBottom.add(mediaRightSlot, WRAP, WRAP)
    mediaWidget.add(mediaBottom, MATCH, WRAP)

    rightCol.add(mediaWidget, MATCH, 0, 0.90f)
    root.add(rightCol, 0, MATCH, 1.0f)

    // ==================== 状态联动刷新 ====================
    var armed = false
    lateinit var disarm: Runnable
    var timerLabel: TextView? = null
    var lastUpdateBadge = ""
    fun visible() = root.isShown && !windowHidden

    val tick = object : Runnable {
        override fun run() {
            if (!root.isAttachedToWindow || Session.state != Session.CONNECTING) return
            if (!visible()) {
                refreshPending = true
                return
            }
            val sec = seconds((SystemClock.uptimeMillis() - Session.startedAt).toInt())
            timerLabel?.text = "连接中 ${sec}s"
            root.postDelayed(this, 200)
        }
    }

    var lastTitle: String? = null
    var lastArtist: String? = null
    var lastAlbum: String? = null
    fun paintTrack(force: Boolean = false) {
        val s = Session
        val connected = s.state == Session.CONNECTED
        // 手机只更新进度时，不重新排版四个文本控件。
        if (force || lastTitle != Car.title || lastArtist != Car.artist || lastAlbum != Car.album) {
            lastTitle = Car.title
            lastArtist = Car.artist
            lastAlbum = Car.album
            val linkKind = if (s.wired) "有线 USB" else if (Prefs[Prefs.BAND] == 0) "无线 5 GHz" else "无线 2.4 GHz"
            songView.text = Car.title.ifEmpty { if (connected) "CarPlay 音频已就绪" else "等待播放音频" }
            subSongView.text = when {
                Car.title.isEmpty() && connected -> "$linkKind · ${seconds(Session.total(s.ms))} 秒建立连接"
                Car.title.isEmpty() -> "连接 CarPlay 后自动同步曲目与方向盘切歌"
                Car.artist.isEmpty() -> Car.album.ifEmpty { "Apple CarPlay 音频" }
                Car.album.isEmpty() -> Car.artist
                else -> "${Car.artist} · ${Car.album}"
            }
            audioSourceLabel.text = if (connected) "AirPlay 直通 · $linkKind" else "CarPlay 音频通道待命"
            audioHintLabel.text = if (Prefs.on(Prefs.WHEEL)) "方向盘切歌已开启" else "支持触控切歌"
        }
        val kind = if (Car.playing) SolidMediaGlyph.PAUSE else SolidMediaGlyph.PLAY
        if (playGlyph.kind != kind) {
            playGlyph.kind = kind
            playGlyph.invalidate()
        }
        eqBars.active = connected && (Car.playing || Car.title.isNotEmpty())
        val fraction = when {
            !connected -> 0f
            Car.durationMs > 0L -> (Car.elapsedMs.toFloat() / Car.durationMs.toFloat()).coerceIn(0.03f, 1f)
            Car.title.isNotEmpty() -> 0.34f
            else -> 0.16f
        }
        if (progFraction != fraction) {
            progFraction = fraction
            progTrack.invalidate()
        }
    }

    fun makeMiniTile(badgeKind: Int, title: String, sub: String, highlight: Boolean = false, onClick: () -> Unit): View {
        val tile = a.row(10)
        tile.background = a.pressable(c.cardSub, 18, 1, if (highlight) c.ok else c.cardBd)
        tile.setPadding(a.dp(12), 0, a.dp(10), 0)
        tile.add(SquircleBadge(a, badgeKind), 48, 48)
        val col = a.col(2)
        col.add(a.label(title, 19, c.tx, 600))
        col.add(a.label(sub, 15, if (highlight) c.okTx else c.mu, if (highlight) 600 else 400))
        tile.add(col, 0, WRAP, 1f)
        tile.add(a.icon(R.drawable.ic_cr, c.chev), 16, 16)
        tile.setOnClickListener { onClick() }
        return tile
    }

    // 四个阶段只创建一次。阶段推进时更新文案和颜色，按钮、快捷卡片不参与重建。
    val stageRow = a.row(8)
    val chips = Array(Session.STAGES) {
        val chip = a.col(0, Gravity.CENTER_VERTICAL)
        chip.setPadding(a.dp(10), 0, a.dp(10), 0)
        stageRow.addZ(chip, 0, 62, 1f)
        chip
    }
    val backgrounds = IntArray(Session.STAGES)
    val names = Array(Session.STAGES) { chips[it].add(a.label("", 15, c.mu, 500)) }
    val times = Array(Session.STAGES) { chips[it].add(a.label("", 18, c.mu, 600)) }
    val actionSlot = FrameLayout(a)
    leftFooter.add(stageRow, MATCH, WRAP)
    leftFooter.add(actionSlot, MATCH, WRAP)

    fun updateStages() {
        val s = Session
        stageRow.visibility = if (s.state == Session.CONNECTED) View.GONE else View.VISIBLE
        if (s.state != Session.CONNECTED) {
            val wifiLabel = if (Prefs[Prefs.BAND] == 0) "5G 热点" else "2.4G 热点"
            val known = Session.total(s.prev) > 0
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
                val name = when (idx) {
                    0 -> if (s.wired) "USB" else "蓝牙"
                    1 -> "鉴权"
                    2 -> if (s.wired) "网络" else wifiLabel
                    else -> "画面"
                }
                if (names[idx].text != name) names[idx].text = name
                if (times[idx].text != valTxt) times[idx].text = valTxt
                if (chips[idx].background == null || names[idx].currentTextColor != chipFg || backgrounds[idx] != chipBg) {
                    backgrounds[idx] = chipBg
                    chips[idx].background = box(chipBg, a.dp(12).toFloat())
                    names[idx].setTextColor(chipFg)
                    times[idx].setTextColor(chipFg)
                }
            }
        }
    }

    fun updateActions(mode: String) {
        val s = Session
        val btnRow = a.row(8)
        val primaryLabel = when (s.state) {
            Session.CONNECTED -> "进入投屏"
            Session.CONNECTING -> "取消连接"
            Session.FAILED -> "重新连接"
            else -> "立即连接"
        }
        val primaryBg = if (s.state == Session.CONNECTING) c.ctl else c.ac
        val primaryFg = if (s.state == Session.CONNECTING) c.tx else c.acTx
        val primaryBtn = a.row(8, Gravity.CENTER).apply {
            background = a.pressable(primaryBg, 28)
            setPadding(a.dp(18), 0, a.dp(18), 0)
            if (s.state == Session.CONNECTED) addZ(a.icon(R.drawable.ic_cast, primaryFg), 22, 22)
            add(a.label(primaryLabel, 20, primaryFg, 600))
            setOnClickListener {
                when (s.state) {
                    Session.CONNECTED -> a.showProjection()
                    Session.CONNECTING -> Link.cancel()
                    else -> Link.retry(a)
                }
            }
        }
        btnRow.addZ(primaryBtn, 0, 56, 1f)

        if (mode.isNotEmpty() && s.state != Session.CONNECTED && s.state != Session.CONNECTING) {
            val fixBtn = a.label("改成 Wi-Fi", 18, c.warnTx, 600).apply {
                gravity = Gravity.CENTER
                background = a.pressable(c.warnBg, 28)
                setPadding(a.dp(14), 0, a.dp(14), 0)
                setOnClickListener { WifiMode.fix() }
            }
            btnRow.addZ(fixBtn, WRAP, 56)
        }

        val switchBtn = a.row(6, Gravity.CENTER).apply {
            background = a.pressable(c.ctl, 28)
            setPadding(a.dp(14), 0, a.dp(14), 0)
            addZ(a.icon(R.drawable.ic_phone, c.tx), 19, 19)
            add(a.label("切换手机", 18, c.tx, 500))
            setOnClickListener { a.openOverlay(::phonesSheet) }
        }
        btnRow.addZ(switchBtn, WRAP, 56)

        val pairBtn = a.row(5, Gravity.CENTER).apply {
            background = a.pressable(c.ctl, 28)
            setPadding(a.dp(13), 0, a.dp(13), 0)
            addZ(a.icon(R.drawable.ic_plus, c.tx), 18, 18)
            add(a.label("配对", 18, c.tx, 500))
            setOnClickListener { FlowPage.bluetooth() }
        }
        btnRow.addZ(pairBtn, WRAP, 56)
        actionSlot.removeAllViews()
        actionSlot.put(btnRow, MATCH, WRAP)
    }

    var lastGridSig = ""
    fun currentGridSig(): String {
        val avail = Updater.available
        val updateReady = Updater.stage == UpdateStage.READY
        return "${Prefs.on(Prefs.HUD)}|${Prefs.on(Prefs.HUD_ALWAYS)}|${Prefs[Prefs.UI_SIZE]}|${Prefs.on(Prefs.FPS)}|" +
            "${Prefs.on(Prefs.AUTO_START)}|${Prefs.on(Prefs.WIRED)}|$updateReady|${avail?.version.orEmpty()}"
    }

    fun updateGrid() {
        // 右上 2×2 快捷卡片
        quickGrid.removeAllViews()
        val avail = Updater.available
        val updateReady = Updater.stage == UpdateStage.READY
        lastUpdateBadge = "$updateReady|${avail?.version.orEmpty()}"
        lastGridSig = currentGridSig()
        val updateSub = when {
            updateReady -> "待安装"
            avail != null -> "新版 ${avail.version}"
            else -> "v${BuildConfig.VERSION_NAME}"
        }
        val naviSub = if (Prefs.on(Prefs.HUD)) (if (Prefs.on(Prefs.HUD_ALWAYS)) "HUD 常驻" else "动态提前") else "已关闭"
        val dispSub = "${arrayOf("小", "中", "大")[(Prefs[Prefs.UI_SIZE] - 1).coerceIn(0, 2)]} · ${if (Prefs.on(Prefs.FPS)) "60fps" else "30fps"}"
        val sysSub = if (Prefs.on(Prefs.AUTO_START)) "自启 · ${if (Prefs.on(Prefs.WIRED)) "有线开" else "仅无线"}" else "手动打开"
        val gridCol = a.col(10)
        val r1 = a.row(10)
        r1.add(makeMiniTile(SquircleBadge.NAVI, "导航 HUD", naviSub) { a.show(3) }, 0, MATCH, 1f)
        r1.add(makeMiniTile(SquircleBadge.DISPLAY, "显示画面", dispSub) { a.show(2) }, 0, MATCH, 1f)
        val r2 = a.row(10)
        r2.add(makeMiniTile(SquircleBadge.SYSTEM, "系统设置", sysSub) { a.show(5) }, 0, MATCH, 1f)
        r2.add(makeMiniTile(SquircleBadge.UPDATE, "软件更新", updateSub, avail != null || updateReady) { a.openOverlay(::updateSheet) }, 0, MATCH, 1f)
        gridCol.add(r1, MATCH, 0, 1f)
        gridCol.add(r2, MATCH, 0, 1f)
        quickGrid.put(gridCol, MATCH, MATCH)
    }

    fun updateMediaAction() {
        val s = Session
        // 右下卡片右侧按钮（已连接显示二次确认「断开连接」，未连接显示「媒体与方控」）
        mediaRightSlot.removeAllViews()
        if (s.state == Session.CONNECTED) {
            val offWrap = FrameLayout(a).apply {
                background = if (armed) a.pressable(c.bad, 24) else a.pressable(c.badBg, 24, 1, c.bad)
                val lbl = a.label(if (armed) "确认断开" else "断开连接", 18, if (armed) c.badTx else c.bad, 600).apply {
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
                        updateMediaAction()
                        root.postDelayed(disarm, 3000)
                    }
                }
            }
            mediaRightSlot.putZ(offWrap, WRAP, 48)
        } else {
            val logBtn = a.label("媒体与方控 ›", 17, c.mu, 500).apply {
                gravity = Gravity.CENTER
                background = a.pressable(c.ctl, 22)
                setPadding(a.dp(14), 0, a.dp(14), 0)
                setOnClickListener { a.show(MainActivity.MEDIA_PAGE) }
            }
            mediaRightSlot.putZ(logBtn, WRAP, 46)
        }
    }

    disarm = Runnable {
        armed = false
        if (root.isAttachedToWindow && Session.state == Session.CONNECTED) updateMediaAction()
    }

    var lastState = -1
    var lastMode = ""
    var lastPillKey = ""
    var lastTrackMeta = ""
    var gridDirty = true
    fun refresh() {
        if (!root.isAttachedToWindow) return
        if (!visible()) {
            refreshPending = true
            return
        }
        refreshPending = false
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

        val linkKind = if (s.wired) "有线 USB" else if (Prefs[Prefs.BAND] == 0) "无线 5 GHz" else "无线 2.4 GHz"
        val pillKey = "${s.state}|${mode.isEmpty()}"
        val pillChanged = pillKey != lastPillKey
        if (pillChanged) lastPillKey = pillKey
        when (s.state) {
            Session.CONNECTED -> {
                if (pillChanged) {
                    statePill.background = box(c.okBg, a.dp(18).toFloat())
                    stateDot.background = box(c.ok, a.dp(5).toFloat())
                    stateText.setTextColor(c.okTx)
                    heroSub.setTextColor(c.mu)
                    linkPill.background = a.pressable(c.okBg, 14)
                    linkPill.setTextColor(c.okTx)
                }
                stateText.text = "已连接 · $linkKind · ${seconds(Session.total(s.ms))}s"
                heroTitle.text = "Apple CarPlay"
                phoneLine.text = s.phone
                phoneLine.visibility = View.VISIBLE
                heroSub.text = "连接成功 · 点击「进入投屏」切换全屏画面"
                linkPill.text = "${seconds(Session.total(s.ms))}s · 链路正常"
            }
            Session.CONNECTING -> {
                if (pillChanged) {
                    statePill.background = box(c.sel, a.dp(18).toFloat())
                    stateDot.background = box(c.ac, a.dp(5).toFloat())
                    stateText.setTextColor(c.selTx)
                    heroSub.setTextColor(c.mu)
                    linkPill.background = a.pressable(c.sel, 14)
                    linkPill.setTextColor(c.selTx)
                }
                timerLabel = stateText
                heroTitle.text = "正在连接…"
                phoneLine.text = s.phone
                phoneLine.visibility = if (s.phone.isNotEmpty()) View.VISIBLE else View.GONE
                heroSub.text = if (s.hint.isNotEmpty()) s.hint else "正在通过 $linkKind 建立会话"
                linkPill.text = "查看日志"
                tick.run()
            }
            Session.FAILED -> {
                if (pillChanged) {
                    statePill.background = box(c.badBg, a.dp(18).toFloat())
                    stateDot.background = box(c.bad, a.dp(5).toFloat())
                    stateText.setTextColor(c.bad)
                    heroSub.setTextColor(c.bad)
                    linkPill.background = a.pressable(c.badBg, 14)
                    linkPill.setTextColor(c.bad)
                }
                stateText.text = "连接失败"
                heroTitle.text = "CarPlay 未就绪"
                phoneLine.visibility = View.GONE
                heroSub.text = if (s.hint.isNotEmpty()) "${s.error} · ${s.hint}" else s.error
                linkPill.text = "诊断排错 ›"
            }
            else -> {
                if (pillChanged) {
                    statePill.background = box(c.ctl, a.dp(18).toFloat())
                    stateDot.background = box(c.off, a.dp(5).toFloat())
                    stateText.setTextColor(if (mode.isEmpty()) c.mu else c.warnTx)
                    heroSub.setTextColor(if (mode.isEmpty()) c.mu else c.warnTx)
                    linkPill.background = a.pressable(c.ctl, 14)
                    linkPill.setTextColor(c.mu)
                }
                stateText.text = if (mode.isEmpty()) "等待接入 · $linkKind" else "Wi-Fi 异常：$mode"
                heroTitle.text = "Apple CarPlay"
                phoneLine.visibility = View.GONE
                heroSub.text = if (mode.isEmpty()) "插上 iPhone 数据线，或打开蓝牙靠近车机即可自动连接"
                else "车机的 Wi-Fi 设成了「$mode」，上电后热点会被关掉"
                linkPill.text = "运行诊断 ›"
            }
        }

        updateStages()
        val stateChanged = lastState != s.state
        if (stateChanged || lastMode != mode) {
            updateActions(mode)
            lastMode = mode
        }
        if (stateChanged) {
            armed = false
            root.removeCallbacks(disarm)
            updateMediaAction()
            lastState = s.state
        }
        if (gridDirty || currentGridSig() != lastGridSig) {
            updateGrid()
            gridDirty = false
        }
        val trackMeta = "${s.state}|$linkKind|${Prefs.on(Prefs.WHEEL)}"
        val forceTrack = trackMeta != lastTrackMeta
        if (forceTrack) lastTrackMeta = trackMeta
        paintTrack(force = forceTrack)
    }
    refreshFn = ::refresh

    val onSession = Runnable { refresh() }
    val onPref: (Pref) -> Unit = {
        when (it) {
            Prefs.HUD, Prefs.HUD_ALWAYS, Prefs.FPS, Prefs.AUTO_START, Prefs.WIRED -> {
                gridDirty = true
                refresh()
            }
            Prefs.BAND, Prefs.WHEEL -> refresh()
        }
    }
    // 下载进度每秒派发 4 次：只有「待安装 / 新版本」文案真变化时才重建快捷卡片，避免高频销毁重建 View
    val onUpdater = Runnable {
        if (!root.isAttachedToWindow) return@Runnable
        val badge = "${Updater.stage == UpdateStage.READY}|${Updater.available?.version.orEmpty()}"
        if (badge != lastUpdateBadge) {
            gridDirty = true
            refresh()
        }
    }
    val onTrack = Runnable {
        if (!root.isAttachedToWindow) return@Runnable
        if (!visible()) {
            refreshPending = true
            return@Runnable
        }
        paintTrack()
    }
    root.whileAttached(
        {
            windowHidden = false
            Session.listen(onSession)
            Prefs.listen(onPref)
            Updater.listen(onUpdater)
            WifiMode.onChange = onSession
            Car.onTrack = onTrack
            refresh()
        },
        {
            Session.unlisten(onSession)
            Prefs.unlisten(onPref)
            Updater.unlisten(onUpdater)
            if (WifiMode.onChange === onSession) WifiMode.onChange = null
            if (Car.onTrack === onTrack) Car.onTrack = null
            root.removeCallbacks(tick)
            root.removeCallbacks(disarm)
        },
    )

    return Page(root)
}

// ---------------------------------------------------------------- 设置二级页（iOS CarPlay 分组玻璃卡片）

private val LOOKS = arrayOf("自动", "白天", "黑夜")

internal fun MainActivity.sizeChoice(itemW: Int = 0) =
    Segmented(this, arrayOf("小", "中", "大"), (Prefs[Prefs.UI_SIZE] - 1).coerceIn(0, 2), itemW) { Prefs[Prefs.UI_SIZE] = it + 1 }

fun commonPage(a: MainActivity): Page = Page(a.col().cardSurface().apply {
    val h = 84
    setting("外观", "本应用界面，自动时跟随车灯", a.choice(Prefs.APPEARANCE, LOOKS), true, h)
    setting("投屏外观", "自动时跟随车灯", a.choice(Prefs.CAR_LOOK, LOOKS), h = h)
    setting("界面大小", "本应用即时生效，CarPlay 重连生效", a.sizeChoice(), h = h)
    setting("转向提示", "显示到仪表和 HUD", a.toggle(Prefs.HUD), h = h)
    setting("方向盘切歌", "左右键切换上一首、下一首", a.toggle(Prefs.WHEEL), h = h)
    setting("自动连接", "发现上次的手机时自动连接", a.toggle(Prefs.AUTO_CONNECT), h = h)
})

fun displayPage(a: MainActivity): Page {
    val c = Theme.c
    val sw = maxOf(1, a.dp(1))
    val body = a.col(16)

    val preview = CarPlayPreviewView(a)
    val fpsTag = a.label("", 17, c.selTx, 600).apply {
        background = box(c.sel, a.dp(12).toFloat())
        setPadding(a.dp(12), a.dp(4), a.dp(12), a.dp(4))
    }
    val specLine = a.label("", 20, c.tx, 500)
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
    previewCard.add(preview, 320, 180)

    val infoCol = a.col(8)
    val topRow = a.row(10)
    topRow.add(a.label("CarPlay 画面实时预览", 24, c.tx, 600))
    topRow.add(fpsTag)
    infoCol.add(topRow)
    infoCol.add(specLine)
    infoCol.add(a.label("1280×720 硬件直出（disreorder 低延迟 7–10 ms）；本应用缩放即时生效，投屏缩放/帧率/程序坞重连生效", 17, c.mu).apply { maxLines = 2 })
    previewCard.add(infoCol, 0, WRAP, 1f)
    body.add(previewCard, MATCH, WRAP)

    val h = 84
    body.add(
        a.sectionCard("外观与画面规格") {
            setting("应用界面外观", "本软件白天 / 黑夜双模式，自动跟随车灯", a.choice(Prefs.APPEARANCE, LOOKS), true, h)
            setting("CarPlay 投屏外观", "独立设定投屏内的昼夜外观", a.choice(Prefs.CAR_LOOK, LOOKS), h = h)
            setting("界面缩放大小", "同时调整本应用与 CarPlay 界面大小（本应用即时生效，投屏重连生效）", a.sizeChoice(), h = h)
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
    body.addZ(clusterFrame, MATCH, 188)

    val speedBadgeText = if (Car.speed >= 0) "车速 ${Car.speed} km/h · 车机在线" else "未获取实时车速 · 按默认档位"
    val speedBadge = a.label(speedBadgeText, 17, if (Car.speed >= 0) c.okTx else c.mu, 600)
    val h = 84
    val card = a.sectionCard("HUD 与仪表转向联动", speedBadge) {
        setting("HUD 转向提示", "手机导航的转向箭头、距离与路名推送到原车仪表和 HUD", a.toggle(Prefs.HUD), true, h)
        setting("全程常驻显示", "忽略提前距离阈值，全程显示下一个转向路口", a.toggle(Prefs.HUD_ALWAYS), h = h)
        setting("屏蔽车机自带导航", "投屏时拦截高德、腾讯地图写入仪表，避免箭头互抢", a.toggle(Prefs.PHONE_NAVI), h = h)
        setting("32 格仪表指南针", "融合 GPS 与车机陀螺仪，导航时平滑跟随车头朝向", a.toggle(Prefs.COMPASS), h = h)
        setting("默认车速", "取不到实时车速时使用的档位", a.choice(Prefs.SPEED, arrayOf("慢 30", "中 60", "快 100")), h = h)
    }

    val ri = (a.dp(20) - sw).coerceAtLeast(0).toFloat()
    val bandBox = a.col(12).apply {
        background = android.graphics.drawable.GradientDrawable().apply {
            setColor(c.cardSub)
            cornerRadii = floatArrayOf(0f, 0f, 0f, 0f, ri, ri, ri, ri)
        }
        setPadding(a.dp(24), a.dp(14), a.dp(24), a.dp(18))
    }
    bandBox.add(a.label("分车速提前提示距离（当前车速档位高亮）", 17, c.mu, 500))
    val now = if (Car.speed < 0) -1 else if (Car.speed < 40) 0 else if (Car.speed < 80) 1 else if (Car.speed < 120) 2 else 3
    val bandCells = ArrayList<View>(BANDS.size)
    for (i in BANDS.indices) {
        val cur = i == now
        val p = Prefs.LEAD[i]
        val cell = a.row(12).apply {
            background = box(c.card, a.dp(14).toFloat(), sw, if (cur) c.ok else c.cardBd)
            setPadding(a.dp(18), a.dp(12), a.dp(14), a.dp(12))
        }
        val titleRow = a.row(8)
        titleRow.add(a.label(BANDS[i], 20, if (cur) c.tx else c.mu, 600))
        if (cur) {
            titleRow.add(a.label("当前", 15, c.okTx, 600).apply {
                background = box(c.okBg, a.dp(10).toFloat())
                setPadding(a.dp(10), a.dp(3), a.dp(10), a.dp(3))
            })
        }
        cell.add(titleRow, 0, WRAP, 1f)

        val ctl = a.row(6)
        val valView: TextView = a.label("${Prefs[p]} 米", 22, c.tx, 600).apply { gravity = Gravity.CENTER }
        fun stepBtn(glyph: String, delta: Int): View = a.label(glyph, 24, c.tx, 500).apply {
            gravity = Gravity.CENTER
            background = a.pressable(c.ctl, 12)
            setOnClickListener {
                val next = (Prefs[p] + delta).coerceIn(50, 2000)
                if (next != Prefs[p]) {
                    Prefs[p] = next
                    valView.text = "$next 米"
                }
            }
        }
        ctl.addZ(stepBtn("−", -50), 48, 44)
        ctl.addZ(valView, 102, WRAP)
        ctl.addZ(stepBtn("+", 50), 48, 44)
        cell.add(ctl, WRAP, WRAP)
        bandCells.add(cell)
    }
    for (rowStart in 0 until bandCells.size step 2) {
        val bandRow = a.row(12)
        bandRow.add(bandCells[rowStart], 0, WRAP, 1f)
        if (rowStart + 1 < bandCells.size) bandRow.add(bandCells[rowStart + 1], 0, WRAP, 1f)
        bandBox.add(bandRow, MATCH, WRAP)
    }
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
    val h = 84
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
    val h = 84
    val body = a.col(16)
    var navSubView: TextView? = null
    val calBtn = a.btn("投屏标定", R.drawable.ic_nav, Btn.CTL) { a.startModeNavCalibration(fromSettings = true) }.apply {
        minimumHeight = a.zdp(52)
    }
    lateinit var clearCalBtn: Btn
    fun syncNavRow() {
        val pt = Cast.modeNavPoint()
        val connected = Session.state == Session.CONNECTED
        val dockLabel = if (Cast.modeDockBottom()) "底部" else "左侧"
        navSubView?.text = if (pt != null) {
            "已标定（${dockLabel}程序坞 ${pt.first}, ${pt.second}）· 改界面大小或程序坞方向需重标"
        } else {
            "未标定（未标定时按 MODE 仅发原生主屏键，不误点应用）"
        }
        clearCalBtn.visibility = if (pt != null) View.VISIBLE else View.GONE
        calBtn.set(
            when {
                !connected -> "连接后标定"
                pt != null -> "重新标定"
                else -> "投屏标定"
            },
            R.drawable.ic_nav,
            when {
                !connected -> Btn.OFF
                pt != null -> Btn.CTL
                else -> Btn.PRI
            },
        )
    }
    clearCalBtn = a.btn("清除", 0, Btn.CTL2) {
        Cast.clearModeNavPoint()
        syncNavRow()
    }.apply { minimumHeight = a.zdp(52) }
    val navControls = a.row(10).apply {
        addZ(clearCalBtn, WRAP, 52)
        addZ(calBtn, WRAP, 52)
    }
    var navRow = emptyList<View>()
    body.add(
        a.sectionCard("启动与连接") {
            setting("开机自启", "车机上电后自动打开并挡住原厂桌面", a.toggle(Prefs.AUTO_START), true, h)
            setting("自动连接", "发现上次的 iPhone 自动开始连接", a.toggle(Prefs.AUTO_CONNECT), h = h)
            setting("有线连接", "插上 iPhone 自动走有线；无线投屏时插线只充电", a.toggle(Prefs.WIRED), h = h)
            setting("热点频段", "5 GHz 40 MHz 更流畅抗干扰，重连生效", a.choice(Prefs.BAND, arrayOf("5 GHz", "2.4 GHz")), h = h)
            setting("投屏时断开蓝牙", "避免来电时原厂蓝牙电话页面盖住 CarPlay", a.toggle(Prefs.STAY_CUT), h = h)
            setting(
                "方向盘 MODE 键",
                "全屏/分屏会交替点击已标定的程序坞导航位与原生主屏键",
                Segmented(a, arrayOf("不拦截", "仅拦截", "全屏/分屏"), Prefs[Prefs.BLOCK_MODE]) { v ->
                    Prefs[Prefs.BLOCK_MODE] = v
                    for (view in navRow) view.visibility = if (v == 2) View.VISIBLE else View.GONE
                    if (v == 2) syncNavRow()
                },
                h = h,
            )
            setting("程序坞导航位", "", navControls, h = h)
            navRow = listOf(getChildAt(childCount - 2), getChildAt(childCount - 1))
            val lastNavRow = getChildAt(childCount - 1) as LinearLayout
            navSubView = (lastNavRow.getChildAt(0) as LinearLayout).getChildAt(1) as TextView
            if (Prefs[Prefs.BLOCK_MODE] != 2) for (view in navRow) view.visibility = View.GONE
        },
        MATCH,
        WRAP,
    )
    val onSession = Runnable { if (body.isAttachedToWindow) syncNavRow() }
    val onPrefNav: (com.camry.play.Pref) -> Unit = {
        if ((it === Prefs.MODE_NAV || it === Prefs.DOCK || it === Prefs.UI_SIZE) && body.isAttachedToWindow) syncNavRow()
    }
    body.whileAttached(
        {
            Session.listen(onSession)
            Prefs.listen(onPrefNav)
            syncNavRow()
        },
        {
            Session.unlisten(onSession)
            Prefs.unlisten(onPrefNav)
        },
    )
    syncNavRow()

    val warnBadge = a.label("卸载 CamryPlay 前请先关闭", 16, c.warnTx, 600).apply {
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
        minimumHeight = a.zdp(52)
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
