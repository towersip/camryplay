package com.camry.play

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.camry.play.ui.CarPlayGridIcon
import com.camry.play.ui.CarPlayWallpaperView
import com.camry.play.ui.DockHeaderView
import com.camry.play.ui.LookModeIcon
import com.camry.play.ui.MATCH
import com.camry.play.ui.Page
import com.camry.play.ui.Projection
import com.camry.play.ui.SquircleBadge
import com.camry.play.ui.Theme
import com.camry.play.ui.WRAP
import com.camry.play.ui.add
import com.camry.play.ui.basePage
import com.camry.play.ui.box
import com.camry.play.ui.col
import com.camry.play.ui.commonPage
import com.camry.play.ui.connectPage
import com.camry.play.ui.debugPage
import com.camry.play.ui.displayPage
import com.camry.play.ui.dp
import com.camry.play.ui.elevateCard
import com.camry.play.ui.icon
import com.camry.play.ui.label
import com.camry.play.ui.logPage
import com.camry.play.ui.mediaPage
import com.camry.play.ui.naviPage
import com.camry.play.ui.phonesSheet
import com.camry.play.ui.pressable
import com.camry.play.ui.put
import com.camry.play.ui.quickSheet
import com.camry.play.ui.row
import com.camry.play.ui.space
import com.camry.play.ui.uploadSheet
import com.camry.play.ui.weight
import com.camry.play.update.UpdateUploadServer

/**
 * 唯一的 Activity。三层：真实 iOS CarPlay 风格主界面（流光壁纸 + 104dp 左侧图标 Dock + 分屏仪表盘/严格裁切二级页）、投屏画面、弹出面板。
 * 换页、开关面板都只是换 View，不动投屏的 Surface。
 */
class MainActivity : Activity() {
    private lateinit var root: FrameLayout
    private var shell: View? = null
    private var headWrap: LinearLayout? = null
    private var content: FrameLayout? = null
    private var title: TextView? = null
    private var subtitle: TextView? = null
    private var headRight: FrameLayout? = null
    private var dockHeader: DockHeaderView? = null
    private var gridLauncher: CarPlayGridIcon? = null
    private var gridWrap: FrameLayout? = null
    private val dockItems = arrayOfNulls<FrameLayout>(DOCK_PAGES.size)
    private val dockBars = arrayOfNulls<View>(DOCK_PAGES.size)
    private val dockLabels = arrayOfNulls<TextView>(DOCK_PAGES.size)

    private lateinit var projection: Projection
    private var overlay: View? = null

    /** 车机顶栏的高度（像素）。 */
    private var topBar = 0
    private var overlayMaker: ((MainActivity) -> View)? = null
    /** 投屏或局域网传包进行中自动昼夜切换时先挂起，等退回应用或关弹窗再重绘，避免行车中重建整屏视图或中断上传。 */
    private var themeDirty = false

    var page = 0
        private set

    /** 调试页当前的标签。 */
    var debugTab = 0

    private val onSession = Runnable { sessionChanged() }
    private val onNight = Runnable {
        Prefs[Prefs.NIGHT] = if (Car.night) 1 else 0
        applyTheme()
        Cast.night(night(Prefs.CAR_LOOK))
    }
    private val onPref: (Pref) -> Unit = {
        when (it) {
            Prefs.APPEARANCE -> applyTheme()
            Prefs.CAR_LOOK -> Cast.night(night(it))
            Prefs.TOP_BAR, Prefs.BOTTOM_BAR -> applyBars()
            Prefs.BAND -> dockHeader?.refresh()
            Prefs.STAY_CUT -> Bluetooth.recut()
            Prefs.AUTO_START -> Boot.sync(this)
            Prefs.DUCK -> Car.writeDuck { duckChanged() }
            Prefs.NO_SPEECH -> Stock.SPEECH.sync(this) { if (page == BASE_PAGE) show(page) }
            Prefs.NO_FLOW -> Stock.FLOW.sync(this) { if (page == BASE_PAGE) show(page) }
            Prefs.NO_WECHAT -> Stock.WECHAT.sync(this) { if (page == BASE_PAGE) show(page) }
            Prefs.NO_SIM_PAGE -> SimPage.sync { if (page == BASE_PAGE) show(page) }
            Prefs.DEBUG -> {
                Logs.verbose = Prefs.on(Prefs.DEBUG)
                Logs.core(if (Logs.verbose) "调试模式已打开，开始记录全部日志" else "调试模式已关闭")
                val appCtx = applicationContext
                Thread({ Share.sync(appCtx) }, "share-sync").apply { isDaemon = true }.start()
                if (page == LOG_PAGE) show(page)
            }
        }
    }

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        root = FrameLayout(this)
        setContentView(root)
        topBar = topBarHeight()
        applyBars()
        projection = Projection(this) { openOverlay(::quickSheet) }
        root.addView(projection, FrameLayout.LayoutParams(MATCH, MATCH))
        pickTheme()
        Cast.night(night(Prefs.CAR_LOOK))
        build()
        Cast.onShow = Runnable { showProjection() }
        Cast.onLeave = Runnable { hideProjection() }
        Session.listen(onSession)
        wasOn = Session.state == Session.CONNECTED
        if (wasOn) showProjection()
        for (s in Stock.values()) s.read(this)
        Prefs.listen(onPref)
        Boot.sync(this)
        Car.onNight = onNight
        if (BuildConfig.DEBUG) Demo.handle(this, intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (BuildConfig.DEBUG) Demo.handle(this, intent)
    }

    override fun onResume() {
        super.onResume()
        Video.front = true
        FlowPage.moved()
        Audio.back()
        Wired.power()
        Car.readDuck { duckChanged() }
    }

    private fun duckChanged() {
        if (page == MEDIA_PAGE) show(page)
        val make = overlayMaker
        if (make != null) openOverlay(make)
    }

    override fun onPause() {
        Video.front = false
        FlowPage.moved()
        Boot.left(this)
        super.onPause()
    }

    override fun onStop() {
        // 切离前台（例如按 Home、倒车影像、原厂收音机）时立即停掉手机传包端口，防止后台长期监听 8990
        if (UpdateUploadServer.running) {
            UpdateUploadServer.stop()
            if (overlayMaker === ::uploadSheet) closeOverlay()
        }
        super.onStop()
    }

    override fun onDestroy() {
        Session.unlisten(onSession)
        Prefs.unlisten(onPref)
        Car.onNight = null
        Cast.onShow = null
        Cast.onLeave = null
        super.onDestroy()
    }

    override fun onWindowFocusChanged(has: Boolean) {
        super.onWindowFocusChanged(has)
        if (has) applyBars()
    }

    override fun onBackPressed() {
        when {
            overlay != null -> closeOverlay()
            page != 0 -> show(0)
            !projection.active && Session.state == Session.CONNECTED -> showProjection()
            else -> moveTaskToBack(true)
        }
    }

    // ---------------------------------------------------------------- 主题和系统栏

    private fun night(look: Pref): Boolean = when (Prefs[look]) {
        1 -> false
        2 -> true
        else -> Car.night
    }

    private fun pickTheme(): Boolean {
        val p = if (night(Prefs.APPEARANCE)) Theme.night else Theme.day
        if (p === Theme.c) return false
        Theme.c = p
        return true
    }

    private fun applyTheme() {
        if (!pickTheme()) return
        if (projection.active || UpdateUploadServer.running) {
            themeDirty = true
            return
        }
        themeDirty = false
        build()
        val make = overlayMaker
        if (make != null) openOverlay(make)
    }

    private fun applyBars() {
        val top = Prefs.on(Prefs.TOP_BAR)
        var flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        if (!top) flags = flags or View.SYSTEM_UI_FLAG_FULLSCREEN
        if (!Prefs.on(Prefs.BOTTOM_BAR)) flags = flags or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        window.setFlags(if (top) 0 else WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN)
        window.decorView.systemUiVisibility = flags
        if (hasWindowFocus()) Bars.bottom(this, Prefs.on(Prefs.BOTTOM_BAR))
        val pad = if (top) topBar else 0
        if (root.paddingTop != pad) root.setPadding(0, pad, 0, 0)
    }

    @SuppressLint("InternalInsetResource", "DiscouragedApi")
    private fun topBarHeight(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id != 0) resources.getDimensionPixelSize(id) else 0
    }

    // ---------------------------------------------------------------- 真实 iOS CarPlay 整屏框架

    private fun build() {
        val c = Theme.c
        window.setBackgroundDrawable(box(c.bg))
        shell?.let { root.removeView(it) }

        // 整屏容器：最底层是纯 Canvas iOS CarPlay 流光丝带壁纸，上方浮着左侧半透明 Dock 与右侧主舞台
        val stageFrame = FrameLayout(this)
        stageFrame.put(CarPlayWallpaperView(this), MATCH, MATCH)

        // 1) 左侧 104dp 真实 iOS 26/27 CarPlay 半透明垂直 Dock（时间/信号/电池 + 6 枚苹果 Squircle 应用图标 + 底部经典分屏/九宫格键）
        val side = col(0, Gravity.CENTER_HORIZONTAL)
        side.setBackgroundColor(c.rail)
        side.setPadding(dp(8), dp(14), dp(8), dp(14))
        dockHeader = side.add(DockHeaderView(this), MATCH, WRAP, mb = 10)

        for (i in DOCK_PAGES.indices) {
            val targetPage = DOCK_PAGES[i]
            val itemWrap = FrameLayout(this)
            val inner = col(1, Gravity.CENTER)
            inner.add(SquircleBadge(this, DOCK_BADGES[i]), 42, 42)
            val lbl = inner.add(label(DOCK_LABELS[i], 12, c.mu, 500).apply { gravity = Gravity.CENTER })
            itemWrap.put(inner, MATCH, MATCH, Gravity.CENTER)

            val indicator = View(this)
            itemWrap.put(indicator, 4, 28, Gravity.START or Gravity.CENTER_VERTICAL, ml = 2)

            itemWrap.setOnClickListener { show(targetPage) }
            dockItems[i] = side.add(itemWrap, MATCH, 68, mb = 5)
            dockBars[i] = indicator
            dockLabels[i] = lbl
        }
        side.space()

        // 左下角经典 iOS CarPlay 分屏 / 九宫格键
        val gridIcon = CarPlayGridIcon(this)
        gridLauncher = gridIcon
        val gw = FrameLayout(this)
        gw.background = pressable(c.ctl, 16)
        gw.put(gridIcon, 26, 26, Gravity.CENTER)
        gw.setOnClickListener {
            if (page != 0) show(0)
            else if (Session.state == Session.CONNECTED) showProjection()
            else Link.retry(this)
        }
        gridWrap = gw
        side.add(gw, 52, 52, gravity = Gravity.CENTER_HORIZONTAL)

        val railDivider = View(this).apply { setBackgroundColor(c.railLn) }

        // 2) 右侧主舞台（1175dp）：首页不显示顶栏、铺满 CarPlay 分屏仪表盘；二级页固定顶栏 + 严格裁切滚动区
        val main = col()
        main.clipChildren = true
        main.clipToPadding = true

        val hWrap = col()
        hWrap.setBackgroundColor(c.rail)
        val head = row(gravity = Gravity.CENTER_VERTICAL)
        head.setPadding(dp(28), dp(6), dp(28), dp(6))
        val titleCol = col(0, Gravity.CENTER_VERTICAL)
        title = titleCol.add(label("", 28, c.tx, weight = 600).apply { letterSpacing = -0.02f })
        subtitle = titleCol.add(label("", 14, c.mu, weight = 500))
        head.add(titleCol, 0, WRAP, 1f)
        headRight = head.add(FrameLayout(this))
        hWrap.add(head, MATCH, HEAD_H)
        hWrap.add(View(this).apply { setBackgroundColor(c.railLn) }, MATCH, maxOf(1, dp(1)))
        headWrap = hWrap
        main.add(hWrap, MATCH, WRAP)

        // 严格开启 clipChildren & clipToPadding：滚动内容绝对不会上溢遮挡顶部标题和按钮！
        content = main.add(FrameLayout(this).apply {
            clipChildren = true
            clipToPadding = true
        }, MATCH, 0, 1f)

        val layoutRow = row(gravity = Gravity.FILL_VERTICAL)
        layoutRow.add(side, DOCK_W, MATCH)
        layoutRow.add(railDivider, maxOf(1, dp(1)), MATCH)
        layoutRow.add(main, 0, MATCH, 1f)
        stageFrame.put(layoutRow, MATCH, MATCH)

        stageFrame.visibility = if (projection.active) View.GONE else View.VISIBLE
        shell = stageFrame
        root.addView(stageFrame, 1, FrameLayout.LayoutParams(MATCH, MATCH))
        sessionChanged()
        show(page)
    }

    /** 二级页顶栏右上角默认控件：圆形昼夜钮 + 合并胶囊「切换手机 | + 配对新手机」。 */
    internal fun defaultHeaderActions(): View {
        val c = Theme.c
        val sw = maxOf(1, dp(1))
        val actions = row(10)

        val lookBtn = FrameLayout(this)
        lookBtn.background = pressable(c.card, 23, 1, c.cardBd)
        lookBtn.elevateCard(1.5f)
        lookBtn.put(LookModeIcon(this), 22, 22, Gravity.CENTER)
        lookBtn.setOnClickListener { Prefs[Prefs.APPEARANCE] = if (c.isNight) 1 else 2 }
        actions.add(lookBtn, 46, 46)

        val pill = row(0)
        pill.background = box(c.card, dp(23).toFloat(), sw, c.cardBd)
        pill.elevateCard(1.5f)

        val switchPhone = row(7, Gravity.CENTER)
        switchPhone.background = pressable(Color.TRANSPARENT, 23)
        switchPhone.setPadding(dp(16), 0, dp(16), 0)
        switchPhone.add(icon(R.drawable.ic_phone, c.tx), 18, 18)
        switchPhone.add(label("切换手机", 16, c.tx, 500))
        switchPhone.setOnClickListener { openOverlay(::phonesSheet) }

        val pairPhone = row(6, Gravity.CENTER)
        pairPhone.background = pressable(Color.TRANSPARENT, 23)
        pairPhone.setPadding(dp(16), 0, dp(16), 0)
        pairPhone.add(icon(R.drawable.ic_plus, c.tx), 16, 16)
        pairPhone.add(label("配对", 16, c.tx, 500))
        pairPhone.setOnClickListener { FlowPage.bluetooth() }

        pill.add(switchPhone, WRAP, 46)
        pill.add(View(this).apply { setBackgroundColor(c.cardBd) }, 1, 22)
        pill.add(pairPhone, WRAP, 46)
        actions.add(pill, WRAP, 46)
        return actions
    }

    /** 切到第 [i] 页：0 首页（CarPlay 分屏仪表盘）、1 常用、2 显示、3 导航、4 媒体、5 设置、6 调试、7 日志。 */
    fun show(i: Int) {
        val c = Theme.c
        page = i
        val activeDock = when (i) {
            1 -> 4
            6 -> 5
            else -> DOCK_PAGES.indexOf(i)
        }
        for (k in dockItems.indices) {
            val item = dockItems[k] ?: continue
            val bar = dockBars[k] ?: continue
            val lbl = dockLabels[k] ?: continue
            val on = k == activeDock
            item.background = if (on) box(c.sel, dp(16).toFloat()) else pressable(Color.TRANSPARENT, 16)
            bar.background = if (on) box(c.ac, dp(2).toFloat()) else null
            bar.visibility = if (on) View.VISIBLE else View.INVISIBLE
            lbl.setTextColor(if (on) c.tx else c.mu)
            lbl.typeface = weight(if (on) 600 else 500)
        }
        gridLauncher?.showSplit = i != 0
        headWrap?.visibility = if (i == 0) View.GONE else View.VISIBLE

        val p: Page = when (i) {
            0 -> connectPage(this)
            1 -> commonPage(this)
            2 -> displayPage(this)
            3 -> naviPage(this)
            4 -> mediaPage(this)
            5 -> basePage(this)
            6 -> debugPage(this)
            else -> logPage(this)
        }
        title!!.text = PAGE_TITLES[i]
        subtitle!!.text = p.subtitle.ifEmpty { SUBTITLES[i] }
        subtitle!!.visibility = if (subtitle!!.text.isEmpty()) View.GONE else View.VISIBLE
        headRight!!.removeAllViews()
        headRight!!.addView(p.right ?: defaultHeaderActions())
        content!!.removeAllViews()
        val bodyView = if (i == LOG_PAGE) {
            p.content.apply { setPadding(dp(24), dp(14), dp(24), dp(14)) }
        } else {
            scroll(p.content, fullBleed = i == 0)
        }
        content!!.addView(bodyView, FrameLayout.LayoutParams(MATCH, MATCH))
    }

    /** 严格裁切的滚动容器：clipChildren & clipToPadding 均为 true，滚动时内容绝对不会盖住顶栏文字或按钮。 */
    private fun scroll(v: View, fullBleed: Boolean): View = ScrollView(this).apply {
        isFillViewport = true
        clipChildren = true
        clipToPadding = true
        overScrollMode = View.OVER_SCROLL_NEVER
        isVerticalScrollBarEnabled = false
        val inner = FrameLayout(this@MainActivity).apply {
            if (fullBleed) {
                setPadding(dp(20), dp(18), dp(20), dp(18))
            } else {
                setPadding(dp(24), dp(14), dp(24), dp(18))
            }
            addView(v, FrameLayout.LayoutParams(MATCH, MATCH))
        }
        addView(inner, FrameLayout.LayoutParams(MATCH, WRAP))
    }

    private fun sessionChanged() {
        val c = Theme.c
        val on = Session.state == Session.CONNECTED
        gridWrap?.background = if (on) pressable(c.sel, 16) else pressable(c.ctl, 16)
        dockHeader?.refresh()
        if (!on && projection.active) hideProjection()
        if (on && !wasOn && Video.front && !projection.active) showProjection()
        wasOn = on
    }

    private var wasOn = false

    // ---------------------------------------------------------------- 投屏画面和面板

    fun showProjection() {
        if (Session.state != Session.CONNECTED) return
        closeOverlay()
        projection.active = true
        shell?.visibility = View.GONE
    }

    fun hideProjection() {
        projection.active = false
        if (themeDirty) {
            themeDirty = false
            build()
        } else {
            shell?.visibility = View.VISIBLE
        }
        closeOverlay()
    }

    fun openOverlay(make: (MainActivity) -> View) {
        overlay?.let { root.removeView(it) }
        overlayMaker = make
        overlay = make(this)
        root.addView(overlay, FrameLayout.LayoutParams(MATCH, MATCH))
    }

    fun closeOverlay() {
        overlay?.let { root.removeView(it) }
        overlay = null
        overlayMaker = null
        if (themeDirty && !projection.active && !UpdateUploadServer.running) {
            themeDirty = false
            build()
        }
    }

    fun modal(width: Int, body: LinearLayout): View {
        val c = Theme.c
        val sw = maxOf(1, dp(1))
        val f = FrameLayout(this)
        f.setBackgroundColor(c.scrim)
        f.isClickable = true
        body.background = box(c.pop, dp(24).toFloat(), sw, c.cardBd)
        body.setPadding(dp(32), dp(28), dp(32), dp(28))
        body.isClickable = true
        f.put(body, width, WRAP, Gravity.CENTER)
        return f
    }

    companion object {
        const val DOCK_W = 104
        const val HEAD_H = 78

        /** 左侧真实 iOS CarPlay 窄 Dock 的 6 枚 Squircle 图标入口。 */
        val DOCK_PAGES = intArrayOf(0, 3, 4, 2, 5, 7)
        val DOCK_LABELS = arrayOf("首页", "导航", "媒体", "显示", "设置", "诊断")
        val DOCK_BADGES = intArrayOf(
            SquircleBadge.CARPLAY_OK,
            SquircleBadge.NAVI,
            SquircleBadge.MEDIA,
            SquircleBadge.DISPLAY,
            SquircleBadge.SYSTEM,
            SquircleBadge.DIAG,
        )

        val PAGE_TITLES = arrayOf("CarPlay", "常用设置", "显示画面", "导航 HUD", "媒体与方控", "系统设置", "硬件诊断", "连接与日志")
        val SUBTITLES = arrayOf(
            "",
            "高频开关与一键外观调节",
            "1280×720 硬件直出 · 昼夜外观与布局",
            "原车仪表盘与风挡 HUD 实时转向同步",
            "仪表曲目、车载歌词与方向盘快捷按键",
            "开机自启、通道策略、原厂应用与在线更新",
            "车机硬件通道自检、HUD 与仪表联调",
            "核心与完整运行日志流，支持手机扫码导出",
        )
        const val MEDIA_PAGE = 4
        const val BASE_PAGE = 5
        const val DEBUG_PAGE = 6
        const val LOG_PAGE = 7
    }
}
