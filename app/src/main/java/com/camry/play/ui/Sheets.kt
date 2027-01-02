package com.camry.play.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import com.camry.play.Cast
import com.camry.play.FlowPage
import com.camry.play.Hotspot
import com.camry.play.Link
import com.camry.play.Logs
import com.camry.play.MainActivity
import com.camry.play.Phone
import com.camry.play.Prefs
import com.camry.play.R
import com.camry.play.Session
import com.camry.play.Share
import com.camry.play.ThreeFinger
import com.camry.play.Video
import com.camry.play.carplay.TouchReport
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

// ---------------------------------------------------------------- 切换手机

fun phonesSheet(a: MainActivity): View {
    val c = Theme.c
    val body = a.col()
    body.add(a.label("切换手机", 34, weight = 500), mb = 14)
    val rows = a.col()
    if (Link.phones.isEmpty()) {
        rows.add(a.label("还没有配对过的手机", 22, c.mu).apply { gravity = Gravity.CENTER_VERTICAL }, MATCH, 88)
    }
    val lastAddr = Prefs.lastPhone
    val byAddr = !Session.wired && lastAddr.isNotEmpty() && Link.phones.any { it.address == lastAddr }
    for (i in Link.phones.indices) {
        val p = Link.phones[i]
        val current = Session.state == Session.CONNECTED && (if (byAddr) p.address == lastAddr else p.name == Session.phone)
        if (i > 0) rows.line()
        val r = a.row(16)
        r.add(a.icon(R.drawable.ic_phone), 30, 30)
        val t = a.col()
        t.add(a.label(p.name, 24, weight = 500))
        t.add(a.label(if (current) (if (Session.wired) "有线 · 已连接" else "无线 · 已连接") else used(p), 20, c.mu))
        r.add(t, 0, WRAP, 1f)
        if (current) {
            r.add(a.label("当前", 20, c.selTx, 600), mr = 16)
        } else {
            r.addZ(a.btn("连接", 0, Btn.CTL2) {
                Link.connect(a, p)
                a.closeOverlay()
            }, WRAP, 56)
        }
        val del = FrameLayout(a)
        del.background = a.pressable(c.ctl2)
        del.putZ(a.icon(R.drawable.ic_trash), 24, 24, Gravity.CENTER)
        del.setOnClickListener {
            Link.forget(p)
            a.openOverlay(::phonesSheet)
        }
        r.addZ(del, 64, 56)
        rows.addZ(r, MATCH, 86)
    }
    // 短列表按内容撑开，空间不足时只压缩列表，保留完整的标题与操作区。
    body.add(ScrollView(a).apply { addView(rows, MATCH, WRAP) }, MATCH, WRAP, 1f)
    body.line()
    val foot = a.row()
    foot.addZ(a.btn("配对新手机", R.drawable.ic_plus, Btn.CTL2) {
        a.closeOverlay()
        FlowPage.bluetooth()
    }, WRAP, 64)
    foot.space()
    foot.addZ(a.btn("完成", 0, Btn.PRI) { a.closeOverlay() }, WRAP, 64).setPadding(a.dp(48), 0, a.dp(48), 0)
    body.add(foot, MATCH, WRAP, mt = 24)
    return a.modal(760, body)
}

private fun used(p: Phone): String {
    if (p.near) return "蓝牙已连接"
    if (p.lastUsed == 0L) return "已配对"
    val days = (System.currentTimeMillis() - p.lastUsed) / 86400000
    return if (days <= 0) "今天用过" else "$days 天前用过"
}

// ---------------------------------------------------------------- 日志 · 发到手机

/** 手机连着车机热点时打开的地址。 */
const val SHARE_URL = "${Hotspot.ADDRESS}:${Share.PORT}"

/** 二维码。[text] 换了就重画。 */
private class QrView(ctx: Context) : View(ctx) {
    private val paint = Paint()
    private var dots = emptyArray<BooleanArray>()
    var text = ""
        set(v) {
            if (v == field) return
            field = v
            dots = qr(v)
            invalidate()
        }

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.WHITE)
        paint.color = 0xFF111111.toInt()
        val pad = width / 19f
        val cell = (width - 2 * pad) / QR_SIZE
        for (r in dots.indices) for (k in dots.indices) {
            if (dots[r][k]) c.drawRect(pad + k * cell, pad + r * cell, pad + (k + 1) * cell, pad + (r + 1) * cell, paint)
        }
    }
}

/** 手机没连热点时先给 Wi-Fi 的二维码，连上了自己换成下载页的。无线投屏时手机本来就连着，直接是下载页。 */
fun exportSheet(a: MainActivity): View {
    val c = Theme.c
    val left = a.col(12, Gravity.CENTER_HORIZONTAL)
    val code = QrView(a)
    val under = a.label("", 20).apply { typeface = Typeface.MONOSPACE }
    left.add(code, 249, 249)
    left.add(under)

    val right = a.col()
    val title = a.label("发到手机", 34, weight = 500)
    val hint = a.label("", 20, c.mu)
    right.add(title)
    right.add(hint, mt = 8, mb = 22)
    for ((icon, text) in arrayOf(R.drawable.ic_export to "下载日志", R.drawable.ic_camera to "截取车机画面")) {
        right.line()
        val r = a.row(14)
        r.add(a.icon(icon), 24, 24)
        r.add(a.label(text, 24))
        right.add(r, MATCH, 62)
    }
    right.space()
    val state = a.label("", 20, c.mu)
    right.add(state)

    fun show(joined: Boolean) {
        code.text = if (joined) "http://$SHARE_URL" else "WIFI:T:WPA;S:${Hotspot.ssid()};P:${Hotspot.passphrase()};;"
        under.text = if (joined) SHARE_URL else Hotspot.ssid()
        title.text = if (joined) "发到手机" else "先连车机 Wi-Fi"
        hint.text = if (joined) "用手机相机扫码，或打开左侧地址" else "用手机相机扫码加入，连上后这里会换成下载码"
        state.text = if (Share.running) "仅调试模式可用" else "热点还没有起来，现在打不开"
        state.setTextColor(if (Share.running) c.mu else c.warn)
    }
    // 看手机在不在热点上要走 root 通道，不在主线程做
    val look = Runnable {
        Thread({
            val joined = Hotspot.occupied()
            code.post { if (code.isAttachedToWindow) show(joined) }
        }, "export-look").apply { isDaemon = true }.start()
    }

    val top = a.row(40, Gravity.FILL_VERTICAL)
    top.add(left)
    top.add(right, 0, MATCH, 1f)
    val body = a.col()
    body.add(top, MATCH, WRAP)
    val foot = a.row(16)
    val note = a.label("", 20, c.mu)
    val saving = AtomicBoolean(false)
    foot.addZ(a.btn("保存日志", R.drawable.ic_export, Btn.CTL2) {
        if (!saving.compareAndSet(false, true)) return@btn
        note.text = "正在保存"
        Thread({
            val msg = try {
                saveLog(a)
            } finally {
                saving.set(false)
            }
            note.post { if (note.isAttachedToWindow) note.text = msg }
        }, "export").apply { isDaemon = true }.start()
    }, WRAP, 64)
    foot.add(note, 0, WRAP, 1f)
    foot.addZ(a.btn("完成", 0, Btn.PRI) { a.closeOverlay() }, WRAP, 64).setPadding(a.dp(48), 0, a.dp(48), 0)
    body.add(foot, MATCH, WRAP, mt = 28)
    // 无线投着屏的手机一定在热点上，不用等查完再换
    show(Session.state == Session.CONNECTED && !Session.wired)
    body.whileAttached({
        Hotspot.onChange = look
        look.run()
    }, { if (Hotspot.onChange === look) Hotspot.onChange = null })
    return a.modal(840, body)
}

/**
 * 把全部日志存到 /sdcard/Android/data/<包名>/files/（app 自己的外部目录，不需要权限）。
 * 车机上没有可移除的 U 盘，所以不再找 U 盘。返回给用户看的一句话。
 */
private fun saveLog(ctx: Context): String {
    val dir = ctx.getExternalFilesDir(null) ?: return "车机存储不可用"
    return try {
        dir.mkdirs()
        val f = File(dir, "camryplay-log.txt")
        FileOutputStream(f).use { Logs.dump(it, false) }
        Logs.core("日志已保存：${f.path}")
        "已保存：camryplay-log.txt"
    } catch (e: Exception) {
        "保存失败：${e.message}"
    }
}

// ---------------------------------------------------------------- 投屏中

/**
 * 投屏画面这一层：视频的 Surface 在这里面，触摸从这里回传给手机。
 * 这一层一直垫在应用界面下面，Surface 也就一直在，解码器可以提前建好；[active] 是它现在是不是露在最上面。
 * 三指下滑时调 [onQuick] 打开快捷面板。
 */
class Projection(ctx: Context, private val onQuick: () -> Unit) : FrameLayout(ctx), SurfaceHolder.Callback {
    private val gesture = ThreeFinger(80 * ctx.resources.displayMetrics.density)
    private val report = TouchReport()

    /** 三指手势开始以后，到所有手指都离开之前，触摸不再发给手机。 */
    private var blocked = false

    /** 上一次往外转的移动是什么时候的。 */
    private var movedAt = 0L

    /** 投屏顶部非阻塞轻提示胶囊（例如 MODE 尚未标定提示），不拦截触摸、定时自动收起。 */
    private val hintPill: TextView
    private val clearHint = Runnable { hideHint() }

    /** 投屏画面是不是露在最上面。不是的时候不收触摸，切走时立刻释放残留触点。 */
    var active = false
        set(v) {
            if (field == v) return
            field = v
            if (!v) {
                resetTouch()
                hideHint()
            }
        }

    init {
        setBackgroundColor(Color.BLACK)
        val v = SurfaceView(ctx)
        // 画面固定按视频的尺寸出，窗口被系统栏挤小时由系统缩放
        v.holder.setFixedSize(Video.WIDTH, Video.HEIGHT)
        v.holder.addCallback(this)
        addView(v, LayoutParams(MATCH, MATCH))
        hintPill = ctx.label("", 20, 0xFFF5F5F7.toInt(), 500).apply {
            background = box(0xE61C1D22.toInt(), ctx.dp(18).toFloat(), maxOf(1, ctx.dp(1)), 0x33FFFFFF)
            setPadding(ctx.dp(22), ctx.dp(10), ctx.dp(22), ctx.dp(10))
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        put(hintPill, WRAP, WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL, mt = 18)
    }

    /** 在投屏顶部展示短时轻提示，不打断正常 CarPlay 触控。 */
    fun showHint(msg: String) {
        if (!active) return
        hintPill.removeCallbacks(clearHint)
        hintPill.text = msg
        hintPill.visibility = View.VISIBLE
        hintPill.postDelayed(clearHint, 3500L)
    }

    fun hideHint() {
        hintPill.removeCallbacks(clearHint)
        hintPill.visibility = View.GONE
    }

    /** 清空三指手势并向手机发送全部抬起，防止隐藏、失焦或取消后残留幽灵触点。 */
    fun resetTouch() {
        gesture.reset()
        blocked = false
        movedAt = 0L
        if (report.releaseAll()) send()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) resetTouch()
    }

    override fun onDetachedFromWindow() {
        resetTouch()
        hideHint()
        super.onDetachedFromWindow()
    }

    override fun surfaceCreated(holder: SurfaceHolder) = Video.surface(
        holder.surface,
        deferMs = if (Session.state == Session.IDLE && !com.camry.play.Startup.isUiReady) 1_200L else 0L,
    )
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
    override fun surfaceDestroyed(holder: SurfaceHolder) = Video.surface(null)

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        if (!active) return false
        val action = e.actionMasked
        if (action == MotionEvent.ACTION_CANCEL) {
            resetTouch()
            return true
        }
        // 新一轮手势开始：无条件清掉可能残留的屏蔽态和孤儿触点，确保单指点击永不被卡死
        if (action == MotionEvent.ACTION_DOWN) {
            blocked = false
            gesture.reset()
            if (report.releaseAll()) send()
            // 系统默认把移动攒到下一次刷新才给，每次都要约一回刷新信号；我们不画东西，来了就转走。隔得太近的不要，免得发得太多
            requestUnbufferedDispatch(e)
        }
        if (action != MotionEvent.ACTION_MOVE) {
            movedAt = 0
        } else {
            val dt = e.eventTime - movedAt
            if (dt in 0 until 10) return true
            movedAt = e.eventTime
        }
        val n = e.pointerCount
        if (n <= 0) return true
        var y = 0f
        for (i in 0 until n) y += e.getY(i)
        if (gesture.onTouch(action, n, y / n)) onQuick()
        if (!blocked && gesture.holding) {
            // 第三根手指按下：先把已经按着的手指抬起来，免得手机当成拖动
            blocked = true
            if (report.releaseAll()) send()
        }
        if (blocked) {
            if (action == MotionEvent.ACTION_UP) {
                blocked = false
                gesture.reset()
            }
            return true
        }
        val w = width
        val h = height
        if (w == 0 || h == 0) return true
        val lifted = if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP) e.actionIndex else -1
        var changed = false
        for (i in 0 until n) {
            val down = i != lifted
            val px = (e.getX(i) * Video.WIDTH / w).toInt().coerceIn(0, Video.WIDTH - 1)
            val py = (e.getY(i) * Video.HEIGHT / h).toInt().coerceIn(0, Video.HEIGHT - 1)
            if (report.set(e.getPointerId(i), down, px, py)) changed = true
        }
        if (changed) send()
        return true
    }

    private fun send() {
        Cast.touch(report.bytes)
        report.sent()
    }
}

/**
 * 三指下滑的快捷面板。面板上没有导航按钮：点下面的投屏画面回到投屏，
 * 回车机主页用车机自己的 Home 键，「全部设置」和断开连接回到应用。
 */
fun quickSheet(a: MainActivity): View {
    val c = Theme.c
    val f = FrameLayout(a)
    // 面板以下整块都是回到投屏的按键，只盖一层很淡的遮罩。
    val back = View(a)
    back.setBackgroundColor(c.veil)
    back.setOnClickListener { a.closeOverlay() }
    f.put(back)

    val sheet = a.col()
    sheet.background = box(c.pop, a.dp(24).toFloat(), maxOf(1, a.dp(1)), c.cardBd)
    sheet.setPadding(a.dp(40), a.dp(20), a.dp(40), a.dp(24))
    sheet.isClickable = true
    val cols = a.row(56, Gravity.TOP)
    val l = a.col()
    val r = a.col()
    fun item(col: android.widget.LinearLayout, name: String, control: View, first: Boolean) {
        if (!first) col.line()
        val row = a.row()
        row.add(a.label(name, 24), 0, WRAP, 1f)
        row.add(control)
        if (control is Toggle) row.setOnClickListener { control.performClick() }
        col.addZ(row, MATCH, 78)
    }
    item(l, "投屏外观", a.choice(Prefs.CAR_LOOK, arrayOf("自动", "白天", "黑夜"), 92), true)
    item(l, "转向提示", a.toggle(Prefs.HUD), false)
    item(r, "界面大小", a.sizeChoice(80), true)
    item(r, "方向盘切歌", a.toggle(Prefs.WHEEL), false)
    item(l, "一直显示", a.toggle(Prefs.HUD_ALWAYS), false)
    item(r, "播报降音", a.toggle(Prefs.DUCK), false)
    cols.add(l, 0, WRAP, 1f)
    cols.add(r, 0, WRAP, 1f)
    sheet.add(cols, MATCH, WRAP)
    sheet.add(View(a), MATCH, 4)
    sheet.line()

    val foot = a.row(16)
    foot.addZ(a.btn("全部设置", R.drawable.ic_sliders) {
        a.hideProjection()
        a.show(1)
    }, WRAP, 62)
    if (Prefs[Prefs.BLOCK_MODE] == 2) {
        foot.addZ(a.btn("标定导航位", R.drawable.ic_nav, Btn.CTL2) {
            a.startModeNavCalibration()
        }, WRAP, 62)
    }
    foot.space()
    var armed = false
    val hint = foot.add(a.label("3 秒后自动取消", 20, c.mu))
    hint.visibility = View.GONE
    val off = a.btn("断开连接", R.drawable.ic_power, Btn.DANGER)
    val disarm = Runnable {
        armed = false
        hint.visibility = View.GONE
        off.set("断开连接", R.drawable.ic_power, Btn.DANGER)
    }
    off.setOnClickListener {
        off.removeCallbacks(disarm)
        if (armed) {
            Link.disconnect()
        } else {
            armed = true
            hint.visibility = View.VISIBLE
            off.set("确认断开", R.drawable.ic_power, Btn.DANGER_ON)
            off.postDelayed(disarm, 3000)
        }
    }
    foot.addZ(off, WRAP, 62)
    sheet.add(foot, MATCH, WRAP, mt = 18)
    f.put(sheet, MATCH, WRAP, Gravity.TOP, ml = 28, mt = 14, mr = 28)
    f.whileAttached({}, { off.removeCallbacks(disarm) })
    return f
}

/** 程序坞导航位标定的合法边界（按 1280×720 CarPlay 坐标系），覆盖小/中/大界面与 iOS 18/26 3~4 图标布局，同时拦住主画面误点。 */
internal const val MODE_DOCK_LEFT_MAX_X = 200
internal const val MODE_DOCK_BOTTOM_MIN_Y = 520

/**
 * 投屏画面上的程序坞导航位触屏标定层：
 * 高亮当前 CarPlay 程序坞区域（左侧或底部），其余主画面轻度压暗；
 * 用户可反复点按程序坞里的导航图标（高德/百度/地图）微调绿色圆环位置，点击「确认保存」后才写入并关闭，不会自动消失。
 */
fun modeNavCalibrateOverlay(a: MainActivity, returnToSettingsOnCancel: Boolean = false): View {
    val c = Theme.c
    val dockBottom = Cast.modeDockBottom()
    val edgeName = if (dockBottom) "底部" else "左侧"
    val f = FrameLayout(a)

    val existing = Cast.modeNavPoint()
    var pending: Pair<Int, Int>? = null

    lateinit var titleView: TextView
    lateinit var hintView: TextView
    lateinit var confirmBtn: Btn

    fun syncConfirm() {
        val pt = pending
        confirmBtn.set("确认保存", 0, if (pt != null) Btn.PRI else Btn.OFF)
    }

    val touchLayer = object : View(a) {
        private val dimPaint = Paint().apply { color = 0x66000000 }
        private val zoneFill = Paint().apply { color = 0x1A30D158 }
        private val zoneBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = c.ok
            style = Paint.Style.STROKE
            strokeWidth = a.dpf(3f)
        }
        private val markerRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = a.dpf(3f)
        }
        private val markerFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val rect = RectF()
        private var downId = -1

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            if (dockBottom) {
                val splitY = h * MODE_DOCK_BOTTOM_MIN_Y / Video.HEIGHT
                rect.set(0f, 0f, w, splitY)
                canvas.drawRect(rect, dimPaint)
                rect.set(0f, splitY, w, h)
                canvas.drawRect(rect, zoneFill)
                canvas.drawLine(0f, splitY, w, splitY, zoneBorder)
            } else {
                val splitX = w * MODE_DOCK_LEFT_MAX_X / Video.WIDTH
                rect.set(splitX, 0f, w, h)
                canvas.drawRect(rect, dimPaint)
                rect.set(0f, 0f, splitX, h)
                canvas.drawRect(rect, zoneFill)
                canvas.drawLine(splitX, 0f, splitX, h, zoneBorder)
            }
            val pt = pending ?: existing ?: return
            val cx = pt.first * w / Video.WIDTH
            val cy = pt.second * h / Video.HEIGHT
            val color = if (pending != null) c.ok else 0xB3FFFFFF.toInt()
            markerRing.color = color
            markerFill.color = color
            canvas.drawCircle(cx, cy, a.dpf(22f), markerRing)
            canvas.drawCircle(cx, cy, a.dpf(6f), markerFill)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> downId = e.getPointerId(0)
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> downId = -1
                MotionEvent.ACTION_UP -> {
                    val idx = e.actionIndex
                    if (downId < 0 || e.getPointerId(idx) != downId || width <= 0 || height <= 0) {
                        downId = -1
                        return true
                    }
                    downId = -1
                    val px = (e.getX(idx) * Video.WIDTH / width).toInt().coerceIn(0, Video.WIDTH - 1)
                    val py = (e.getY(idx) * Video.HEIGHT / height).toInt().coerceIn(0, Video.HEIGHT - 1)
                    val inDock = if (dockBottom) py >= MODE_DOCK_BOTTOM_MIN_Y else px <= MODE_DOCK_LEFT_MAX_X
                    if (!inDock) {
                        hintView.text = "点到主画面了，请点击${edgeName}高亮程序坞里的导航图标"
                        hintView.setTextColor(c.warnTx)
                        return true
                    }
                    pending = px to py
                    titleView.text = "确认程序坞导航位"
                    titleView.setTextColor(c.okTx)
                    hintView.text = "已选坐标 ($px, $py)，可继续点按微调，确认后点击「确认保存」"
                    hintView.setTextColor(c.mu)
                    syncConfirm()
                    invalidate()
                }
            }
            return true
        }
    }
    f.put(touchLayer)

    // 浮层提示卡固定放在右上角，绝不遮挡左侧或底部程序坞。
    val card = a.col(12)
    card.background = box(c.pop, a.dp(20).toFloat(), maxOf(1, a.dp(1)), c.cardBd)
    card.setPadding(a.dp(26), a.dp(20), a.dp(26), a.dp(20))
    card.isClickable = true
    card.elevateCard(4f)

    val head = a.row(12)
    head.addZ(a.icon(R.drawable.ic_nav, c.ok), 26, 26)
    titleView = head.add(a.label("标定程序坞导航位", 24, c.tx, 600), 0, WRAP, 1f)
    card.add(head, MATCH, WRAP)

    hintView = a.label(
        if (existing != null) {
            "当前已标定 (${existing.first}, ${existing.second})，请点击${edgeName}高亮程序坞重选，再点「确认保存」"
        } else {
            "请点击${edgeName}绿色高亮程序坞里的导航图标（高德 / 百度 / 地图），再点「确认保存」"
        },
        19,
        c.mu,
    ).apply {
        maxLines = 3
        ellipsize = null
    }
    card.add(hintView, MATCH, WRAP)

    val actions = a.row(12)
    actions.space()
    actions.addZ(a.btn("取消", 0, Btn.CTL2) {
        if (returnToSettingsOnCancel) a.hideProjection() else a.closeOverlay()
    }, WRAP, 50)
    confirmBtn = a.btn("确认保存", 0, Btn.OFF) {
        val pt = pending ?: return@btn
        Cast.saveModeNavPoint(pt.first, pt.second)
        a.closeOverlay()
        a.showProjectionHint("已保存程序坞导航位 (${pt.first}, ${pt.second})，按 MODE 键即可切换")
    }
    actions.addZ(confirmBtn, WRAP, 50)
    card.add(actions, MATCH, WRAP, mt = 4)

    f.put(card, 580, WRAP, Gravity.TOP or Gravity.END, mt = 24, mr = 28)
    return f
}
