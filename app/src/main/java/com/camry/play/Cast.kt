package com.camry.play

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import com.camry.play.carplay.Aac
import com.camry.play.carplay.AirPlay
import com.camry.play.carplay.Crypto
import com.camry.play.carplay.Iap2Session
import com.camry.play.carplay.Identity
import com.camry.play.carplay.Info
import com.camry.play.carplay.Opus
import com.camry.play.carplay.PairStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.UUID

/**
 * 把投屏的各块接起来：设备身份和配对记录、监听、解码、隧道里的 iAP2、界面上的连接状态。
 * app 启动时准备一次，之后监听一直开着；手机每连一次只做这次会话自己的事。
 * 给界面用的几个方法（[touch]、[night]、[mediaKey]、[disconnect]）都不阻塞，主线程直接调。
 */
object Cast : AirPlay.Host, Iap2Session.Io, PairStore, Video.Host {
    const val PORT = 7000

    /** 出画面以后等多久再做 [darken]。实测 1.6 秒时高德的小窗已经画好。 */
    private const val DARKEN_MS = 2000L

    /** 出画面以后等多久再后台预热指南针 GPS：完全避开开机与首帧连接窗口，不影响连接速度。 */
    private const val WARM_COMPASS_MS = 3000L

    /** 两下上一首隔多久以内算双击。实车日志里有意快按，多数隔 0.2–0.3 秒。 */
    private const val DOUBLE_MS = 400L

    /** 界面大小三档（小、中、大）报给手机的屏幕物理宽度，毫米。报得越小，手机把界面画得越大。 */
    private val WIDTH_MM = intArrayOf(300, 250, 200)

    private val main = Handler(Looper.getMainLooper())
    private val rng = SecureRandom()
    private lateinit var app: Context
    private lateinit var pairs: SharedPreferences
    // 手机最早在 /info 才需要图标。后台预热和 /info 共用同一份结果，界面线程不等它。
    private val icon = lazy {
        try {
            cachedIcon(File(app.cacheDir, "carplay-icon"), BuildConfig.VERSION_CODE, ::renderIcon)
        } catch (e: Exception) {
            Logs.warn("车机图标加载失败：$e")
            null
        }
    }

    @Volatile
    private var air: AirPlay? = null

    @Volatile
    private var identity: Identity? = null

    /** 准备到可以和手机说话了（[iap] 给得出参数）。 */
    val ready: Boolean get() = identity != null

    /** 车机自己的蓝牙地址。蓝牙接上以后由它填。 */
    @Volatile
    var bluetooth = "00:00:00:00:00:00"

    /** 首帧已经显示出来，该切到投屏画面了。主线程上调。 */
    var onShow: Runnable? = null

    /** 用户在手机的 CarPlay 主屏上点了回车机的图标。主线程上调。 */
    var onLeave: Runnable? = null

    /** MODE 键设为全屏/分屏但当前布局尚未标定程序坞导航位时触发。主线程上调。 */
    var onModeNeedCalibration: Runnable? = null

    // 隧道里的 iAP2：会话期间有一个自己的线程，收到的字节和定时器都在它上面跑
    private var iapThread: HandlerThread? = null

    @Volatile
    private var iap: Handler? = null

    /** 正在投屏，或者正要出画面。 */
    val live get() = iap != null

    /** 手机已经连上投屏端口（正在握手或已经投屏）。 */
    val active get() = live || air?.active == true
    // 旧线程的 quitSafely 仍会执行已排队的任务，隧道和定时器不能跨会话共用。
    @Volatile private var channel: Channel? = null

    private class Channel(val handler: Handler) : Runnable {
        private val out = object : HudFeed.Out {
            override fun turn(maneuver: Int, distance: Int, road: String) {
                if (channel === this@Channel) Car.turn(maneuver, distance, road)
            }

            override fun clear(why: String) {
                if (channel === this@Channel) Car.clear(why)
            }
        }
        val guide = Guide(handler, out) { channel === this }
        var tunnel: Iap2Session? = null

        override fun run() {
            if (channel !== this) return
            tunnel?.tick(SystemClock.uptimeMillis())
            arm()
        }

        fun arm() {
            handler.removeCallbacks(this)
            val at = tunnel?.nextDeadline() ?: return
            if (at != Long.MAX_VALUE) handler.postAtTime(this, at)
        }
    }

    // 界面要的昼夜，只在主线程用。界面比投屏服务先好，那时 [air] 还没有，先记着
    private var night = false

    /**
     * 高德在 CarPlay 首页的小窗总是先按白天画，黑夜的通知到得早，它只换一半：路是黑的，地面和楼还是白的。
     * 等它画好了，切一下白天再切回来，它才整个换过去；只重发一遍黑夜没有用（都是实测）。两条紧挨着发，看不出闪。
     */
    private val darken = Runnable {
        if (night) {
            night(false)
            night(true)
        }
    }

    /** 投屏出首帧后延迟预热 GPS，不开陀螺仪、不向仪表发方向，确保进入导航时立刻有真实车头方向。 */
    private val warmCompass = Runnable {
        if (live && Prefs.on(Prefs.COMPASS)) Car.warmCompass(true)
    }

    // 上一次发给仪表的曲目，只在主线程用
    private var sentTitle = ""
    private var sentArtist = ""
    private var sentAlbum = ""
    private val lyrics = Lyrics()
    private var singing = false
    private var astray = false

    /** app 启动时在主线程调一次。 */
    fun start(context: Context) {
        app = context.applicationContext
        pairs = app.getSharedPreferences("pairs", Context.MODE_PRIVATE)
        Video.host = this
        Audio.init(app)
        Prefs.listen {
            if (it === Prefs.UI_SIZE || it === Prefs.FPS || it === Prefs.DOCK) air?.config = info()
            if (it === Prefs.COMPASS) {
                main.removeCallbacks(warmCompass)
                if (Prefs.on(Prefs.COMPASS)) {
                    if (live && Session.state == Session.CONNECTED) Car.warmCompass(true)
                } else {
                    Car.warmCompass(false)
                    Car.compass(false)
                }
            }
        }
        Thread({ prepare() }, "cast-start").start()
    }

    private fun prepare() {
        val problem = Crypto.load(app.filesDir)
        if (problem != null) {
            Logs.warn("投屏起不来：$problem")
            return
        }
        val id = try {
            Identity.load(Prefs.text("identity") { Identity.create(random(32), UUID.randomUUID().toString())?.save() ?: error("") })
        } catch (e: IllegalStateException) {
            null
        }
        if (id == null) {
            Logs.warn("投屏起不来：生成不了设备身份")
            return
        }
        // AAC 不影响 /info 能力位，不挡端口启动。Opus 在当前后台线程上加载即可。
        Thread({
            // 用不了不影响别的：音乐改走系统的解码器，只是多占处理器
            Aac.load(app.filesDir)?.let { Logs.warn("自带的 AAC 解码库用不了：$it") }
        }, "cast-aac").apply { isDaemon = true }.start()

        Opus.load(app.filesDir)?.let { Logs.warn("Opus 用不了：$it") }
        val a = AirPlay(info(), id, this, Chip.mfi, ::random, this)
        try {
            a.start(PORT)
        } catch (e: IOException) {
            Logs.warn("投屏端口 $PORT 开不了：${e.message}")
            return
        }
        serve(a)
        identity = id
        Startup.mark("投屏端口就绪")
        // 无线 CarPlay 手机每次连接都会走 3072 位 SRP /pair-setup：端口就绪后立即低优先级后台预热，
        // 趁热点和蓝牙握手空窗算完，避免手机入网后同步阻塞近 1 秒甚至触发 noShow 误催。
        Thread({ a.prepare() }, "cast-srp").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }.start()
        Bluetooth.proceed()
        Wired.proceed()
        Logs.core("投屏已就绪，端口 $PORT，设备号 ${id.deviceId}，车型 ${Car.model}")
        // 车机图标最早在 /info 才用到（并且已有按需 lazy 兜底），延后到首帧画完后再低优先级预热，不占开机黄金窗口
        Startup.onUiReady(fallbackDelayMs = 4_000L) {
            Thread({ icon.value }, "cast-icon").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }.start()
        }
    }

    /** 投屏服务好了：交给界面用，把先前记着的昼夜补给它。 */
    internal fun serve(a: AirPlay) {
        air = a
        main.post { a.nightMode(night) }
    }

    private fun random(n: Int): ByteArray = ByteArray(n).also { rng.nextBytes(it) }

    private fun info() = Info.Config(
        Link.CAR_NAME, "Camry", "Toyota", bluetooth, Video.WIDTH, Video.HEIGHT,
        WIDTH_MM[(Prefs[Prefs.UI_SIZE] - 1).coerceIn(0, 2)], if (Prefs.on(Prefs.FPS)) 60 else 30, null, "Toyota", Opus.ready, Audio.outputRate(),
        dockBottom = Prefs.on(Prefs.DOCK),
        deferredIcon = icon,
    )

    /** CarPlay 主屏上回车机的那个图标：把矢量画的标志画成 192 像素的 PNG。 */
    private fun renderIcon(): ByteArray? {
        val d = app.getDrawable(R.drawable.ic_toyota) ?: return null
        val bmp = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888)
        try {
            d.setBounds(0, 0, 192, 192)
            d.draw(Canvas(bmp))
            val out = ByteArrayOutputStream(8192)
            return if (bmp.compress(Bitmap.CompressFormat.PNG, 100, out)) out.toByteArray() else null
        } finally {
            bmp.recycle()
        }
    }

    /** iAP2 会话要用的那一套参数。投屏还没准备好时是 null。 */
    internal fun iap(tunnel: Boolean): Iap2Session.Config? = identity?.let { iapConfig(it, tunnel) }

    /** 有线那条 iAP2 的参数。[usb] 是网络接口的编号，[ipv6] 是车机在 USB 网卡上的地址。 */
    internal fun iapWired(usb: Int, ipv6: String): Iap2Session.Config? = identity?.let { iapConfig(it, false, usb, ipv6) }

    private fun iapConfig(id: Identity, tunnel: Boolean, usb: Int = -1, ipv6: String = ""): Iap2Session.Config {
        val mac = ByteArray(6)
        val parts = bluetooth.split(':')
        if (parts.size == 6) for (i in 0 until 6) mac[i] = (parts[i].toIntOrNull(16) ?: 0).toByte()
        return Iap2Session.Config(
            Link.CAR_NAME, "Camry", "Toyota", Build.SERIAL ?: "", BuildConfig.VERSION_NAME, Car.model, mac,
            Hotspot.ssid(), Hotspot.passphrase(), Hotspot.channel(Prefs[Prefs.BAND] == 0), Hotspot.ADDRESS, PORT,
            id.deviceId, id.publicHex, tunnel, usb, ipv6,
        )
    }

    // ---------------------------------------------------------------- 给界面用

    /** 触摸报告（12 字节）。 */
    fun touch(report: ByteArray) {
        air?.touch(report)
    }

    fun night(on: Boolean) {
        night = on
        air?.nightMode(on)
    }

    /** 按了一下上一首，在等是不是双击。只在主线程用。 */
    private var waiting = false
    private val previous = Runnable {
        waiting = false
        send(0)
    }

    /**
     * 方向盘按键：0 上一首、1 下一首、2 播放暂停。只在主线程调。
     * 开着「双击暂停」时，上一首要等 [DOUBLE_MS] 才发：先发的话第一下就已经换了歌。
     */
    fun mediaKey(key: Int) {
        val second = waiting
        if (second) {
            main.removeCallbacks(previous)
            waiting = false
        }
        if (key == 0 && Prefs.on(Prefs.WHEEL) && Prefs.on(Prefs.DOUBLE_PAUSE)) {
            if (second) {
                Logs.core("方向盘双击上一首，当作播放暂停")
                send(2)
            } else {
                waiting = true
                main.postDelayed(previous, DOUBLE_MS)
            }
            return
        }
        // 等着的时候按了别的键：那一下上一首先发出去
        if (second) send(0)
        send(key)
    }

    /** 界面触屏媒体按钮（0 上一首、1 下一首、2 播放暂停）：不受「方向盘切歌」与「双击暂停」设置拦截。 */
    fun uiMediaKey(key: Int) {
        val code = if (key == 0) Info.KEY_PREVIOUS else if (key == 1) Info.KEY_NEXT else Info.KEY_PLAY_PAUSE
        val sent = air?.mediaKey(code) == true
        val name = if (key == 0) "上一首" else if (key == 1) "下一首" else "播放暂停"
        Logs.core("界面点了$name，" + if (sent) "已发给手机" else "没在投屏，没发")
    }

    /** 从蓝牙音乐回来、蓝牙断开了：叫手机在投屏里接着放。发的是「播放」，已经在放也不会变成暂停。用户又换走了音源就算了。 */
    fun playOn() {
        if (Route.ours && air?.mediaKey(Info.KEY_PLAY) == true) Logs.core("从蓝牙音乐回到投屏，叫手机接着放")
    }

    private fun send(key: Int) {
        val sent = Prefs.on(Prefs.WHEEL) &&
            air?.mediaKey(if (key == 0) Info.KEY_PREVIOUS else if (key == 1) Info.KEY_NEXT else Info.KEY_PLAY_PAUSE) == true
        val name = if (key == 0) "上一首" else if (key == 1) "下一首" else "播放暂停"
        Logs.core("方向盘按了$name，" + if (sent) "已发给手机" else if (Prefs.on(Prefs.WHEEL)) "没在投屏，没发" else "「方向盘切歌」关着，没发")
    }

    /** 方向盘语音键按下、松开，转成手机的 Siri 键。没在投屏或者设成车机语音返回 false，这个键就还归车机。 */
    fun siriKey(down: Boolean): Boolean {
        if (down && Prefs.on(Prefs.VOICE_KEY) || air?.siri(down) != true) return false
        Logs.core(if (down) "方向盘语音键按下，已发给手机唤起 Siri" else "方向盘语音键松开")
        return true
    }

    /** 手机上的电话：[Iap2Session.NO_CALL] 等三种。iAP2 的线程写，收按键的线程读。 */
    @Volatile
    private var call = Iap2Session.NO_CALL

    /** 切回投屏画面；若本应用在后台则一并拉到前台。 */
    private fun showCarPlayScreen() {
        val owner = iap ?: return
        main.post {
            if (iap !== owner) return@post
            onShow?.run()
            if (::app.isInitialized && !Video.front && Session.state == Session.CONNECTED) {
                runCatching {
                    app.startActivity(
                        android.content.Intent(app, MainActivity::class.java)
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
            }
        }
    }

    /**
     * 方向盘电话键按下、松开：
     * - 闲时（已连 CarPlay、无电话）：唤出 CarPlay 拨号页面，若当前在设置页同步切回投屏画面；
     * - 响铃时：接听并切回投屏画面；
     * - 拨出或通话中（含通话音频流活跃兜底）：挂断。
     * 没在投屏，或者这个电话在车机自己的蓝牙电话上，返回 false，这个键就还归车机。
     */
    fun phoneKey(down: Boolean): Boolean {
        if (!down) return true                    // 按下时已经发完了
        if (iap == null || Route.stockCall) return false
        val c = call
        if (c == Iap2Session.NO_CALL) {
            if (Audio.inCall) {
                if (air?.phoneKey(Info.PHONE_DROP) != true) return false
                Logs.core("方向盘电话键按下，通话音频活跃，已发给手机挂断")
                return true
            }
            if (air?.requestUi("mobilephone:") != true) return false
            showCarPlayScreen()
            Logs.core("方向盘电话键按下，无电话，已唤出 CarPlay 拨号页并切回投屏")
            return true
        }
        val answer = c == Iap2Session.RINGING
        if (air?.phoneKey(if (answer) Info.PHONE_HOOK else Info.PHONE_DROP) != true) return false
        if (answer) showCarPlayScreen()
        Logs.core(if (answer) "方向盘电话键按下，已发给手机接听" else "方向盘电话键按下，已发给手机挂断")
        return true
    }

    /** MODE 键切换 CarPlay 导航全屏/分屏的交替状态：false 下次点已标定的程序坞导航位，true 下次发原生 Home 键回分屏。 */
    @Volatile
    private var modeExpanded = false

    /** 当前是否正在投屏画面上标定程序坞导航位：标定期间按 MODE 键只拦截不发送触控/主屏键，避免打断标定。 */
    @Volatile
    internal var modeCalibrating = false

    /** 当前投屏会话生效的程序坞位置；未连接时取当前设置。 */
    internal fun modeDockBottom(): Boolean = air?.dockBottom ?: Prefs.on(Prefs.DOCK)

    /** 当前投屏会话生效的屏幕物理宽度（毫米）；未连接时取当前设置。 */
    internal fun modeWidthMm(): Int = air?.widthMm ?: WIDTH_MM[(Prefs[Prefs.UI_SIZE] - 1).coerceIn(0, 2)]

    /** 当前 CarPlay 布局下标定的程序坞导航图标像素坐标；未标定时返回 null。 */
    internal fun modeNavPoint(): Pair<Int, Int>? = Prefs.modeNavPoint(modeDockBottom(), modeWidthMm())

    /** 保存当前布局的程序坞导航图标坐标，并复位交替状态使下次按 MODE 优先打开全屏导航。 */
    internal fun saveModeNavPoint(x: Int, y: Int) {
        val dockBottom = modeDockBottom()
        val widthMm = modeWidthMm()
        val cx = x.coerceIn(0, Video.WIDTH - 1)
        val cy = y.coerceIn(0, Video.HEIGHT - 1)
        Prefs.setModeNavPoint(dockBottom, widthMm, cx, cy)
        modeExpanded = false
        Logs.core("已标定 MODE 程序坞导航位：($cx, $cy)（${if (dockBottom) "底部" else "左侧"}程序坞）")
    }

    /** 清除当前布局的程序坞导航图标标定。 */
    internal fun clearModeNavPoint() {
        val dockBottom = modeDockBottom()
        val widthMm = modeWidthMm()
        Prefs.clearModeNavPoint(dockBottom, widthMm)
        modeExpanded = false
        Logs.core("已清除当前布局的 MODE 程序坞导航位标定")
    }

    /**
     * 方向盘 MODE 键按下：
     * - 0 不拦截：交还原厂切音源；
     * - 1 仅拦截：在前台或投屏时拦下，避免切走音源打断音乐；
     * - 2 全屏/分屏：拦下；若当前布局已标定程序坞导航位，交替点击该常驻导航图标（兼容高德/百度/苹果地图且九宫格不误触）与发送原生 HID Home 键（0x0223）回分屏；
     *   若尚未标定，则仅安全发送原生 HID Home 键并提示用户标定，绝不盲点主内容区。
     * 返回 false 还给车机。
     */
    fun modeKey(): Boolean {
        val mode = Prefs[Prefs.BLOCK_MODE]
        if (mode == 0 || !Video.front && iap == null) return false
        if (mode == 2 && modeCalibrating) {
            Logs.core("方向盘 MODE 键按下，标定中已拦截")
            return true
        }
        if (mode == 2 && iap != null && Session.state == Session.CONNECTED) {
            val a = air
            if (a != null) {
                val pt = Prefs.modeNavPoint(a.dockBottom, a.widthMm)
                if (pt == null) {
                    if (a.homeKey()) {
                        modeExpanded = false
                        showCarPlayScreen()
                        val owner = iap
                        main.post { if (iap === owner) onModeNeedCalibration?.run() }
                        Logs.core("方向盘 MODE 键按下，尚未标定程序坞导航位，已发送 CarPlay 原生主屏键")
                        return true
                    }
                } else {
                    val toFull = !modeExpanded
                    val ok = if (toFull) a.tap(pt.first, pt.second) else a.homeKey()
                    if (ok) {
                        modeExpanded = toFull
                        showCarPlayScreen()
                        Logs.core(
                            if (toFull) "方向盘 MODE 键按下，点击程序坞导航位 (${pt.first}, ${pt.second}) 展开全屏"
                            else "方向盘 MODE 键按下，切回 CarPlay 分屏",
                        )
                        return true
                    }
                }
            }
        }
        Logs.core("方向盘 MODE 键按下，拦下了")
        return true
    }

    /** 有电话时按了别的键：记下编号。电话键在别的车上要是不是 561，日志里看得出来。 */
    fun otherKey(code: Int) {
        if (call != Iap2Session.NO_CALL) Logs.core("有电话时按了别的键：$code")
    }

    fun disconnect(why: String = "手动断开连接") {
        air?.disconnect(why)
    }

    // ---------------------------------------------------------------- 配对记录

    override fun key(phoneId: String): ByteArray? = pairs.getString(phoneId, null)?.let { Identity.unhex(it) }

    override fun remember(phoneId: String, key: ByteArray) {
        pairs.edit().putString(phoneId, Identity.hex(key)).apply()
        Logs.core("记住了一台新手机的配对")
    }

    // ---------------------------------------------------------------- 投屏会话（各条连接自己的线程上调）

    override fun log(msg: String) = Logs.core(msg)

    /** 有线时蓝牙那头没有手机的名字，从这里知道。 */
    override fun onPhone(name: String) {
        val owner = iap ?: return
        main.post { if (iap === owner && Session.wired && name.isNotEmpty()) Session.found(name, SystemClock.uptimeMillis()) }
    }

    override fun onSession(phone: String) {
        modeExpanded = false
        Bluetooth.joined()
        Video.begin()
        val t = HandlerThread("iap2")
        t.start()
        val h = Handler(t.looper)
        synchronized(this) {
            iapThread = t
            channel = Channel(h)
            iap = h
        }
        main.post {
            if (iap !== h) return@post
            // 快速重连（手机重新连接）会跳过旧会话 onSessionEnd 的主线程清理，这里兜底清掉旧延迟任务
            main.removeCallbacks(previous)
            waiting = false
            main.removeCallbacks(darken)
            main.removeCallbacks(warmCompass)
            Car.warmCompass(false)
            val now = SystemClock.uptimeMillis()
            // 正常是蓝牙那一头先开始计时；同通道已连接状态下快速重连保留原手机名，其余从这里算起
            val reusePhone = if (Session.state == Session.CONNECTED && Session.wired == Wired.running && Session.phone.isNotEmpty()) Session.phone else "iPhone"
            if (Session.state != Session.CONNECTING) Session.begin(reusePhone, now, Wired.running)
            Session.reach(2, now)
            Logs.core("手机 $phone 连上了投屏")
            sentTitle = ""
            sentArtist = ""
            sentAlbum = ""
            Car.title = ""
            Car.artist = ""
            Car.album = ""
            Car.playing = false
            Car.elapsedMs = 0L
            Car.durationMs = 0L
            Car.onTrack?.run()
            lyrics.join()
            astray = false
            // 曲目可能比这一步先到：改好以后再发一遍，仪表才会重画
            Meter.cast(true) { trackAgain() }
        }
        Wired.replay()      // 要在上面那段后面：它会把曲目清空
    }

    override fun onRecord() = Logs.v { "手机开始送画面" }

    override fun onCommand(type: String, params: Map<*, *>?) {
        when (type) {
            "requestUI" -> {
                val owner = iap ?: return
                main.post { if (iap === owner) onLeave?.run() }
            }
            "disableBluetooth" -> {
                Logs.core("手机要求放开蓝牙，改用投屏隧道")
                Bluetooth.release()
            }
            else -> Logs.v { "手机命令 $type" }     // duckAudio、unduckAudio 也到这里：播报时压不压音乐由车机管
        }
    }

    override fun onVideoConfig(sets: ByteArray) {
        Logs.v { "解码参数 ${sets.size} 字节" }
        Video.config(sets)
    }

    override fun onVideoFrame(buf: ByteBuffer, key: Boolean) = Video.frame(buf, key)

    override fun onAudioOpen(id: Int, type: Int, audioType: String, format: Int, input: Boolean, frames: Int): Boolean {
        val a = air ?: return false
        return Audio.open(a, id, type, audioType, format, input, frames)
    }

    override fun onAudio(id: Int, buf: ByteArray, off: Int, len: Int) = Audio.data(id, buf, off, len)

    override fun onAudioSampleTime(id: Int, nowNs: Long): Long = Audio.sampleTime(id, nowNs)

    override fun onAudioClose(id: Int) = Audio.close(id)

    override fun onSessionEnd(reason: String) {
        modeExpanded = false
        val t: HandlerThread?
        val old: Channel?
        synchronized(this) {
            t = iapThread
            old = channel
            channel = null
            iapThread = null
            iap = null
            call = Iap2Session.NO_CALL
        }
        old?.handler?.post {
            old.tunnel?.close()
            old.guide.stop(clearCar = false)
        }
        // 在新会话启动与 Wired.replay() 之前同步排入车辆侧清理，避免旧线程晚一步清掉新会话的 HUD 与指南针
        if (old != null) Car.stopNavigation("投屏断了")
        t?.quitSafely()
        Audio.end()
        when (reason) {
            "手机重新连接" -> Bluetooth.sessionReplaced()
            "切换手机", "换成有线" -> Bluetooth.rejoin(reconnect = false)
            else -> Bluetooth.rejoin(reconnect = true)
        }
        main.post {
            Logs.core("投屏结束：$reason")
            // 已经换成了新会话（例如手机重新连接）：不要把新会话的仪表、曲目和连接状态抹掉
            if (live) return@post
            main.removeCallbacks(previous)
            waiting = false
            main.removeCallbacks(darken)
            main.removeCallbacks(warmCompass)
            Car.warmCompass(false)
            // 仪表上我们写过的曲目清掉；没写过就不碰，免得抹掉车机自己的
            val wrote = sentTitle.isNotEmpty() && Prefs.on(Prefs.METER_TRACK)
            sentTitle = ""
            sentArtist = ""
            sentAlbum = ""
            Car.title = ""
            Car.artist = ""
            Car.album = ""
            Car.playing = false
            Car.elapsedMs = 0L
            Car.durationMs = 0L
            Car.onTrack?.run()
            // 先把名字和图标改回去再清，仪表才会用原来的重画。这中间又连上、已经有新曲目的话就不清了
            Meter.cast(false) { if (sentTitle.isNotEmpty()) trackAgain() else if (wrote) Car.sendTrack("", "", "", null) }
            // 用户主动断开或切换手机时，Link 已同步收拾好连接状态，不能把随后新发起的 CONNECTING 误判成失败
            if (reason == "手动断开连接" || reason == "切换手机") {
                if (Session.state == Session.CONNECTED) Session.end()
            } else if (Session.state == Session.CONNECTING) {
                // 刚换成有线，断的是让开的那次无线；或者已经切回蓝牙阶段重连新手机（stage < 2）
                if (Session.wired && Session.stage < 3 || Session.stage < 2) return@post
                Session.fail("投屏连接断了", reason, SystemClock.uptimeMillis())
            } else {
                Session.end()
            }
        }
    }

    // ---------------------------------------------------------------- 隧道里的 iAP2

    override fun onTunnelOpen() {
        val id = identity ?: return
        val owner = channel ?: return
        owner.handler.post {
            if (channel !== owner) return@post
            owner.tunnel?.close()
            val s = Iap2Session(iapConfig(id, true), Chip.mfi, this)
            owner.tunnel = s
            s.start(SystemClock.uptimeMillis())
            owner.arm()
        }
    }

    override fun onTunnel(buf: ByteArray, off: Int, len: Int) {
        val owner = channel ?: return
        val copy = buf.copyOfRange(off, off + len)
        owner.handler.post {
            if (channel !== owner) return@post
            owner.tunnel?.onBytes(copy, 0, copy.size, SystemClock.uptimeMillis())
            owner.arm()
        }
    }

    override fun write(buf: ByteArray, len: Int) {
        air?.tunnelWrite(buf, len)
    }

    override fun onStage(stage: Int) {
        when (stage) {
            Iap2Session.AUTHENTICATED -> Logs.core("隧道里的 iAP2 鉴权通过")
            Iap2Session.STARTED -> Logs.v { "隧道里的 iAP2 已下发投屏入口" }
            else -> Logs.v { "隧道里的 iAP2 链路建立" }
        }
    }

    override fun onTrack(s: Iap2Session) {
        val owner = iap ?: return
        val title = plain(s.title)
        val artist = plain(s.artist)
        val album = plain(s.album)
        val duration = s.durationMs
        val elapsed = s.elapsedMs
        val playing = s.playback == 1
        main.post {
            if (iap !== owner) return@post
            // 歌词一句句换的时候这两项不变，不会刷屏
            if (artist != Car.artist || album != Car.album) Logs.v { "手机报曲目：$title / $artist / $album，$duration 毫秒" }
            Car.title = title
            Car.artist = artist
            Car.album = album
            Car.playing = playing
            Car.elapsedMs = elapsed.coerceAtLeast(0L)
            Car.durationMs = duration.coerceAtLeast(0L)
            Car.onTrack?.run()
            val sings = lyrics.track(title, artist, album, duration, playing, SystemClock.uptimeMillis(), elapsed)
            if (lyrics.lost != astray) {
                astray = lyrics.lost
                Logs.core(if (astray) "重连后手机的歌词退回去了，和声音对不上，这首先只显示歌名" else "歌词又对得上声音了")
            }
            if (sings != singing) {
                singing = sings
                Logs.v { if (sings) "歌名里是歌词：${lyrics.song} / ${lyrics.artist} / ${lyrics.album}" else "歌名里不是歌词" }
            }
            // 刚连上还分不清哪项是歌手：先不发，免得仪表上错位
            if (!lyrics.sure) return@post
            // 歌名里是歌词：换回真正的歌名、歌手、专辑。开着「仪表歌词」就第一行留着歌词，
            // 没有专辑时第三行放歌名；仪表没开第三行就照手机给的（歌词、歌名），不然看不到歌名。歌词和声音对不上的这首不放歌词
            val words = sings && !lyrics.lost && Prefs.on(Prefs.METER_LYRICS)
            val raw = !sings || words && !Prefs.on(Prefs.METER_NAME)
            val first = if (raw || words) title else lyrics.song
            val second = if (raw) artist else lyrics.artist
            val third = if (raw) album else if (words) lyrics.album.ifEmpty { lyrics.song } else lyrics.album
            // 播放进度每秒都会来一次，只有内容变了才发给仪表
            if (first == sentTitle && second == sentArtist && third == sentAlbum) return@post
            sentTitle = first
            sentArtist = second
            sentAlbum = third
            // 调试页在轮播图标时，歌名那行写着编号，先不盖掉
            if (first.isNotEmpty() && Prefs.on(Prefs.METER_TRACK) && Meter.trial < 0) Car.sendTrack(first, second, third, null)
        }
    }

    /** 去掉看不见的排版字符：有的音乐软件在几个歌手中间夹着零宽空格，仪表的字库里没有。 */
    private fun plain(s: String): String = if (s.none(::hidden)) s else s.filterNot(::hidden)

    private fun hidden(c: Char) = Character.getType(c) == Character.FORMAT.toInt()

    /** 仪表来要曲目：把写过的再发一遍。没写过就不碰。只在主线程调。 */
    fun trackAgain() {
        if (sentTitle.isEmpty() || !Prefs.on(Prefs.METER_TRACK)) return
        Logs.v { "仪表曲目补发：$sentTitle" }
        Car.sendTrack(sentTitle, sentArtist, sentAlbum, null)
    }

    /** 仪表的名字和图标刚改回去：让它重画。没有正在放的曲目就发空的，顺带清掉我们留下的。只在主线程调。 */
    fun redraw() {
        if (sentTitle.isEmpty() || !Prefs.on(Prefs.METER_TRACK)) Car.sendTrack("", "", "", null) else trackAgain()
    }

    override fun onCall(s: Iap2Session) {
        call = s.call
        Logs.core(if (s.call == Iap2Session.RINGING) "手机来电" else if (s.call == Iap2Session.IN_CALL) "手机通话中" else "手机没有电话了")
    }

    override fun onRoute(s: Iap2Session) {
        Logs.v { "导航：${if (s.routeActive) "状态 ${s.routeState}，第 ${s.step} 个，动作 ${s.maneuver}，${s.distance} 米，${s.road}" else "结束（状态 ${s.routeState}${if (s.routeNamed) "" else "，没有导航软件"}）"}" }
        // 有线的那条 iAP2 在它自己的线程上，[guide] 只在这边的线程上用
        val on = s.routeActive
        val step = s.step
        val maneuver = s.maneuver
        val distance = s.distance
        val road = s.road
        val owner = channel ?: return
        owner.handler.post {
            if (channel === owner) owner.guide.update(on, step, maneuver, distance, road)
        }
    }

    override fun onClosed(reason: String) {
        call = Iap2Session.NO_CALL
        Logs.warn("隧道里的 iAP2 断了：$reason")
    }

    // ---------------------------------------------------------------- 解码

    override fun needKeyFrame() {
        air?.forceKeyFrame()
    }

    override fun onFirstFrame(shown: Boolean) {
        val owner = iap ?: return
        // 等出了画面才断开蓝牙电话：断开那一下蓝牙很忙，早做的话画面要晚半秒（实测）
        Bluetooth.part()
        main.post {
            if (iap !== owner) return@post
            val now = SystemClock.uptimeMillis()
            if (Session.state == Session.CONNECTING) {
                Session.reach(Session.STAGES - 1, now)
                Logs.ok("连接完成，从发现手机到出画面 ${(now - Session.startedAt) / 10 / 100f} 秒")
                main.postDelayed(darken, DARKEN_MS)
            }
            main.removeCallbacks(warmCompass)
            if (Prefs.on(Prefs.COMPASS)) main.postDelayed(warmCompass, WARM_COMPASS_MS)
            if (shown) onShow?.run()
            else if (Boot.booting() && Prefs.on(Prefs.AUTO_START)) showCarPlayScreen()
        }
    }
}
