package com.camry.play

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.camry.play.carplay.AirPlay
import com.camry.play.carplay.Iap2Session
import com.camry.play.carplay.Identity
import com.camry.play.carplay.Info
import com.camry.play.carplay.Outbox
import com.camry.play.carplay.Plist
import com.camry.play.ui.quickSheet
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Socket
import java.time.Duration

/**
 * 方向盘电话键与触屏媒体控制全场景校验：
 * - 闲时（已连 CarPlay、无电话）：唤出 CarPlay 拨号页（校验 Plist 报文 url=mobilephone:），且若停留在设置页同步切回投屏画面；
 * - 会话已断开临界态：不误拦车机原厂电话键；
 * - 首页触屏媒体按钮：不受「方向盘切歌」与「双击暂停」拦截，且曲目变化实时刷新首页底栏。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], qualifiers = "w1280dp-h720dp-land-mdpi")
class CallKeyTest {
    private fun setField(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    private fun config(dockBottom: Boolean, widthMm: Int = 250) =
        Info.Config("Toyota", "Camry", "Toyota", "AA:BB:CC:DD:EE:FF", 1280, 720, widthMm, 60, null, "Toyota", dockBottom = dockBottom)

    private fun attachMockSession(dockBottom: Boolean = false, widthMm: Int = 250): Pair<AirPlay, Outbox> {
        val cfg = config(dockBottom, widthMm)
        val id = Identity(ByteArray(32), ByteArray(64), "AA:BB:CC:DD:EE:FF")
        val air = AirPlay(cfg, id, Cast, Chip.mfi, { ByteArray(it) }, Cast)
        val fakeSock = object : Socket() {
            override fun getInetAddress(): InetAddress = InetAddress.getLoopbackAddress()
            override fun getOutputStream() = ByteArrayOutputStream()
        }
        val sessionCls = Class.forName("com.camry.play.carplay.AirPlay\$Session")
        val ctor = sessionCls.getDeclaredConstructor(AirPlay::class.java, Socket::class.java).apply { isAccessible = true }
        val session = ctor.newInstance(air, fakeSock)
        val outbox = Outbox()
        sessionCls.getDeclaredField("outbox").apply { isAccessible = true }.set(session, outbox)
        setField(air, "session", session)
        setField(Cast, "air", air)
        return air to outbox
    }

    @After
    fun restore() {
        setField(Cast, "air", null)
        setField(Cast, "iap", null)
        setField(Cast, "call", Iap2Session.NO_CALL)
        setField(Audio, "inCall", false)
        Cast.onModeNeedCalibration = null
        Car.title = ""
        Car.artist = ""
        Car.album = ""
        Car.playing = false
        Car.onTrack = null
        Prefs[Prefs.WHEEL] = 1
        Prefs[Prefs.DOUBLE_PAUSE] = 0
        Prefs[Prefs.BLOCK_MODE] = 0
        Prefs[Prefs.DOCK] = 0
        Prefs[Prefs.UI_SIZE] = 2
        for (bottom in booleanArrayOf(false, true)) {
            for (mm in intArrayOf(300, 250, 200)) Prefs.clearModeNavPoint(bottom, mm)
        }
        setField(Cast, "modeExpanded", false)
        setField(Cast, "modeCalibrating", false)
        Video.front = false
        Session.end()
    }

    @Test
    fun closedEventChannelDoesNotSwallowVoiceAndDialKeys() {
        val (air, queue) = attachMockSession()
        queue.close()
        assertFalse(air.requestUi("mobilephone:"))
        assertFalse(air.siri(true))
    }

    @Test
    fun delayedPreviousCannotCrossSessionEnd() {
        Prefs[Prefs.DOUBLE_PAUSE] = 1
        Cast.mediaKey(0)
        Cast.onSessionEnd("断线")
        val main = shadowOf(Looper.getMainLooper())
        main.idle()
        val (_, box) = attachMockSession()
        main.idleFor(java.time.Duration.ofMillis(450))
        val sentinel = byteArrayOf(42)
        assertTrue(box.command(sentinel))
        assertTrue("旧会话按键不能发给新手机", box.take(ByteArray(12)) === sentinel)
    }

    @Test
    fun delayedPreviousCannotCrossFastReconnect() {
        Prefs[Prefs.DOUBLE_PAUSE] = 1
        val main = shadowOf(Looper.getMainLooper())
        try {
            Cast.mediaKey(0)
            // 模拟手机重新连接：onSessionEnd 与 onSession 连续发生，主线程尚未执行 onSessionEnd 清理时 live 已为真
            Cast.onSessionEnd("手机重新连接")
            Cast.onSession("192.168.50.2")
            val (_, box) = attachMockSession()
            main.idleFor(java.time.Duration.ofMillis(450))
            val sentinel = byteArrayOf(42)
            assertTrue(box.command(sentinel))
            assertTrue("快速重连后旧会话延迟切歌不能发给新手机", box.take(ByteArray(12)) === sentinel)
        } finally {
            Cast.onSessionEnd("测试结束")
            main.idle()
        }
    }

    @Test
    fun idlePhoneKeySwitchesFromSettingsBackToProjection() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a = controller.get()
        Session.begin("iPhone 16 Pro", 0)
        for (i in 1..Session.STAGES) Session.stageDone(i * 500L)
        a.hideProjection()
        a.show(MainActivity.BASE_PAGE) // 用户停留在设置页
        shadowOf(Looper.getMainLooper()).idle()

        fun projectionActive(): Boolean = MainActivity::class.java.getDeclaredField("projection")
            .apply { isAccessible = true }.get(a)
            .let { it.javaClass.getMethod("getActive").invoke(it) as Boolean }

        assertFalse("此时停在设置页", projectionActive())

        setField(Cast, "iap", Handler(Looper.getMainLooper()))
        setField(Cast, "call", Iap2Session.NO_CALL)
        setField(Audio, "inCall", false)

        // AirPlay 会话未就绪或已断的临界态：不得误拦车机原厂电话键
        assertFalse("无活跃 AirPlay 会话时应交还车机", Cast.phoneKey(true))

        val (_, outbox) = attachMockSession()
        assertTrue("闲时按下电话键应由 CarPlay 接管", Cast.phoneKey(true))
        assertTrue("松开也归我们", Cast.phoneKey(false))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("在设置页按通话键应同时切回投屏画面", projectionActive())

        val raw = outbox.take(ByteArray(12))
        assertNotNull("应入队 requestUI 命令", raw)
        val cmd = Plist.decode(raw!!) as Map<*, *>
        assertEquals("requestUI", cmd["type"])
        assertEquals("mobilephone:", (cmd["params"] as Map<*, *>)["url"])

        controller.pause().stop().destroy()
    }

    @Test
    fun uiMediaKeyBypassesWheelPrefsAndHomeRefreshesTrack() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a = controller.get()
        Session.begin("iPhone 16 Pro", 0)
        for (i in 1..Session.STAGES) Session.stageDone(i * 500L)
        a.hideProjection()
        shadowOf(Looper.getMainLooper()).idle()

        val (_, outbox) = attachMockSession()
        Prefs[Prefs.WHEEL] = 0
        Prefs[Prefs.DOUBLE_PAUSE] = 1
        Cast.uiMediaKey(0)
        val first = outbox.take(ByteArray(12))
        val release = outbox.take(ByteArray(12))
        assertNotNull("关闭方向盘切歌后，触屏上一首仍应立即发出", first)
        assertNotNull("应伴随松开报文", release)
        val cmd = Plist.decode(first!!) as Map<*, *>
        assertEquals("hidSendReport", cmd["type"])
        assertEquals(Info.MEDIA, cmd["uuid"])

        // 模拟切歌回调：首页底栏应实时刷新歌名
        Car.title = "晴天"
        Car.artist = "周杰伦"
        Car.album = "叶惠美"
        Car.playing = true
        Car.onTrack?.run()
        shadowOf(Looper.getMainLooper()).idle()
        val found = ArrayList<android.view.View>()
        a.window.decorView.findViewsWithText(found, "晴天", android.view.View.FIND_VIEWS_WITH_TEXT)
        assertTrue("首页底部音乐栏应实时刷新新歌名", found.isNotEmpty())

        controller.pause().stop().destroy()
    }

    @Test
    fun telephonyLatencyIsReportedInInfoPlist() {
        val id = Identity(ByteArray(32), ByteArray(64), "AA:BB:CC:DD:EE:FF")
        val cfg = Info.Config("Toyota", "Camry", "Toyota", "AA:BB:CC:DD:EE:FF", 1280, 720, 250, 60, null, "Toyota")
        val decoded = Plist.decode(Info.build(cfg, id)) as Map<*, *>
        val latencies = decoded["audioLatencies"] as List<*>
        val callEntry = latencies.map { it as Map<*, *> }.first { it["audioType"] == "telephony" }
        assertEquals(40_000L, callEntry["inputLatencyMicros"])
        assertEquals(45_000L, callEntry["outputLatencyMicros"])
    }

    @Test
    fun modeKeySupportsOffBlockAndCalibratedDockNavToggle() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a = controller.get()
        val main = shadowOf(Looper.getMainLooper())
        Session.begin("iPhone 16 Pro", 0)
        for (i in 1..Session.STAGES) Session.stageDone(i * 500L)
        a.hideProjection()
        a.show(MainActivity.BASE_PAGE)
        main.idle()

        setField(Cast, "iap", Handler(Looper.getMainLooper()))
        val (_, outbox) = attachMockSession()

        // 0 = 不拦截：归还车机
        Prefs[Prefs.BLOCK_MODE] = 0
        assertFalse(Cast.modeKey())

        // 1 = 仅拦截：吞掉按键但不向手机发任何 HID 报文
        Prefs[Prefs.BLOCK_MODE] = 1
        assertTrue(Cast.modeKey())
        outbox.close()
        assertEquals(null, outbox.take(ByteArray(12)))

        // 2 = 全屏/分屏，未标定时绝不盲点主内容区（避免九宫格误开播客），仅安全发送原生 AC Home 并提示标定
        val (air0, uncalBox) = attachMockSession(dockBottom = false, widthMm = 250)
        Prefs[Prefs.BLOCK_MODE] = 2
        assertTrue(Cast.modeKey())
        val uncalPress = Plist.decode(uncalBox.take(ByteArray(12))!!) as Map<*, *>
        val uncalRelease = Plist.decode(uncalBox.take(ByteArray(12))!!) as Map<*, *>
        assertEquals(Info.MEDIA, uncalPress["uuid"])
        assertEquals(Info.KEY_HOME, (uncalPress["hidReport"] as ByteArray)[0].toInt())
        assertEquals(Info.KEY_NONE, (uncalRelease["hidReport"] as ByteArray)[0].toInt())
        main.idle()
        val hints = ArrayList<View>()
        a.window.decorView.findViewsWithText(hints, "未标定程序坞导航位", View.FIND_VIEWS_WITH_TEXT)
        assertTrue("未标定时应在投屏顶部显示非阻塞标定提示", hints.any { it.visibility == View.VISIBLE })

        // 队列已关时仍拦下 MODE，但发送失败不能改变下一次方向。
        Cast.saveModeNavPoint(56, 305)
        uncalBox.close()
        assertTrue(Cast.modeKey())
        assertFalse(air0.dockBottom)

        // 重新挂新队列测试已标定后的双向交替切换（左侧程序坞 250mm）
        val (air, box) = attachMockSession(dockBottom = false, widthMm = 250)
        Prefs[Prefs.DOCK] = 0

        // 第 1 次按下：点击已标定的左侧程序坞导航位 (56, 305) 展开全屏导航
        assertTrue(Cast.modeKey())
        val down1 = Plist.decode(box.take(ByteArray(12))!!) as Map<*, *>
        val up1 = Plist.decode(box.take(ByteArray(12))!!) as Map<*, *>
        assertEquals("hidSendReport", down1["type"])
        assertEquals(Info.TOUCH, down1["uuid"])
        val rDown1 = down1["hidReport"] as ByteArray
        val rUp1 = up1["hidReport"] as ByteArray
        assertEquals(12, rDown1.size)
        assertEquals(1, rDown1[1].toInt())
        assertEquals(0, rUp1[1].toInt())
        assertEquals(56, (rDown1[2].toInt() and 0xff) or ((rDown1[3].toInt() and 0xff) shl 8))
        assertEquals(305, (rDown1[4].toInt() and 0xff) or ((rDown1[5].toInt() and 0xff) shl 8))

        // 第 2 次按下：发送原生 HID Home 键（序号 7 = AC Home 0x0223）回分屏
        assertTrue(Cast.modeKey())
        val homePress = Plist.decode(box.take(ByteArray(12))!!) as Map<*, *>
        val homeRelease = Plist.decode(box.take(ByteArray(12))!!) as Map<*, *>
        assertEquals(Info.MEDIA, homePress["uuid"])
        assertEquals(Info.KEY_HOME, (homePress["hidReport"] as ByteArray)[0].toInt())
        assertEquals(Info.KEY_NONE, (homeRelease["hidReport"] as ByteArray)[0].toInt())

        // 改了程序坞或界面大小设置但手机还没重连，仍使用当前会话上报的布局与对应标定。
        Prefs[Prefs.DOCK] = 1
        Prefs[Prefs.UI_SIZE] = 3
        air.config = config(dockBottom = true, widthMm = 200)
        assertFalse(air.dockBottom)
        assertEquals(250, air.widthMm)
        assertTrue(Cast.modeKey())
        val stillLeft = Plist.decode(box.take(ByteArray(12))!!) as Map<*, *>
        box.take(ByteArray(12))
        val rStill = stillLeft["hidReport"] as ByteArray
        assertEquals(56, (rStill[2].toInt() and 0xff) or ((rStill[3].toInt() and 0xff) shl 8))
        assertEquals(305, (rStill[4].toInt() and 0xff) or ((rStill[5].toInt() and 0xff) shl 8))

        // 新会话切到底部程序坞且未标定时，不得误用左侧坐标，应安全退回原生 AC Home。
        val (_, bottomBox) = attachMockSession(dockBottom = true, widthMm = 250)
        assertTrue(Cast.modeKey())
        val fallbackBottom = Plist.decode(bottomBox.take(ByteArray(12))!!) as Map<*, *>
        bottomBox.take(ByteArray(12))
        assertEquals(Info.MEDIA, fallbackBottom["uuid"])
        assertEquals(Info.KEY_HOME, (fallbackBottom["hidReport"] as ByteArray)[0].toInt())

        // 标定底部程序坞 (280, 668) 后，点击底部坐标
        Cast.saveModeNavPoint(280, 668)
        assertTrue(Cast.modeKey())
        val downBottom = Plist.decode(bottomBox.take(ByteArray(12))!!) as Map<*, *>
        bottomBox.take(ByteArray(12))
        val rBottom = downBottom["hidReport"] as ByteArray
        assertEquals(280, (rBottom[2].toInt() and 0xff) or ((rBottom[3].toInt() and 0xff) shl 8))
        assertEquals(668, (rBottom[4].toInt() and 0xff) or ((rBottom[5].toInt() and 0xff) shl 8))

        // 不同界面大小（200mm）独立存储，未标定时不串用 250mm 坐标；切回左侧 250mm 仍保留原标定
        val (_, largeBox) = attachMockSession(dockBottom = false, widthMm = 200)
        assertNull(Cast.modeNavPoint())
        assertTrue(Cast.modeKey())
        val fallbackLarge = Plist.decode(largeBox.take(ByteArray(12))!!) as Map<*, *>
        largeBox.take(ByteArray(12))
        assertEquals(Info.MEDIA, fallbackLarge["uuid"])
        assertEquals(Info.KEY_HOME, (fallbackLarge["hidReport"] as ByteArray)[0].toInt())

        attachMockSession(dockBottom = false, widthMm = 250)
        assertEquals(56 to 305, Cast.modeNavPoint())

        // 验证 HID 描述符包含 0x0223 (AC Home) 且最大序号 >= 7
        val desc = Info.MEDIA_DESCRIPTOR
        val hasAcHome = (0..desc.size - 3).any {
            desc[it] == 0x0A.toByte() && desc[it + 1] == 0x23.toByte() && desc[it + 2] == 0x02.toByte()
        }
        assertTrue("MEDIA_DESCRIPTOR 必须声明 AC Home (0x0223)", hasAcHome)

        controller.pause().stop().destroy()
    }

    @Test
    fun modeNavCalibrationOverlayRejectsMainAreaAndSavesDockTap() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a = controller.get()
        val main = shadowOf(Looper.getMainLooper())
        Session.begin("iPhone 16 Pro", 0)
        for (i in 1..Session.STAGES) Session.stageDone(i * 500L)
        a.hideProjection()
        a.show(MainActivity.BASE_PAGE)
        main.idle()

        attachMockSession(dockBottom = false, widthMm = 250)

        fun findExact(text: String): List<View> {
            val out = ArrayList<View>()
            a.window.decorView.findViewsWithText(out, text, View.FIND_VIEWS_WITH_TEXT)
            return out.filter { it is TextView && it.text.toString() == text }
        }

        fun findContaining(text: String): List<View> {
            val out = ArrayList<View>()
            a.window.decorView.findViewsWithText(out, text, View.FIND_VIEWS_WITH_TEXT)
            return out.filter { it is TextView && it.visibility == View.VISIBLE }
        }

        fun clickAncestor(v: View) {
            var cur: View? = v
            while (cur != null && !cur.isClickable) cur = cur.parent as? View
            assertTrue("找不到可点击父容器", cur != null && cur.performClick())
            main.idle()
        }

        fun overlayView(): ViewGroup? =
            MainActivity::class.java.getDeclaredField("overlay").apply { isAccessible = true }.get(a) as? ViewGroup

        fun tapOn(v: View, x: Float, y: Float) {
            val t = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0)
            val up = MotionEvent.obtain(t, t + 30, MotionEvent.ACTION_UP, x, y, 0)
            v.dispatchTouchEvent(down)
            v.dispatchTouchEvent(up)
            down.recycle()
            up.recycle()
            main.idle()
        }

        // 默认不拦截时隐藏「程序坞导航位」子行；切到「全屏/分屏」后立即显示
        assertTrue("未开启全屏/分屏时隐藏标定行", findExact("程序坞导航位").isEmpty())
        clickAncestor(findExact("全屏/分屏").first())
        assertEquals(2, Prefs[Prefs.BLOCK_MODE])
        assertTrue("开启全屏/分屏后显示标定行", findExact("程序坞导航位").isNotEmpty())
        assertTrue("未标定时显示投屏标定按钮", findExact("投屏标定").isNotEmpty())

        // 点「投屏标定」进入投屏并打开标定覆盖层
        clickAncestor(findExact("投屏标定").first())
        val ov = overlayView()
        assertNotNull("应打开程序坞标定覆盖层", ov)
        val touchLayer = ov!!.getChildAt(0)

        // 误点主画面九宫格播客位置 (450, 360)：必须拒绝且不保存
        tapOn(touchLayer, 450f, 360f)
        assertNull("主画面点击不得保存为程序坞导航位", Cast.modeNavPoint())
        assertNotNull("误点主画面后覆盖层保持打开供重选", overlayView())
        assertTrue("应提示点到主画面", findContaining("点到主画面了").isNotEmpty())

        // 点一下左侧程序坞 (40, 260)：先预览不自动关闭、不提前保存，可继续微调
        tapOn(touchLayer, 40f, 260f)
        main.idleFor(Duration.ofMillis(1500))
        assertNotNull("点选后不得自动消失，必须等用户点确认保存", overlayView())
        assertNull("未点确认保存前不得写入坐标", Cast.modeNavPoint())
        assertTrue("应显示已选坐标供核对", findContaining("40, 260").isNotEmpty())

        // 再次点左侧程序坞高德导航图标 (56, 305) 微调，然后点「确认保存」才保存并关闭
        tapOn(touchLayer, 56f, 305f)
        assertTrue("微调后应刷新待确认坐标", findContaining("56, 305").isNotEmpty())
        clickAncestor(findExact("确认保存").first())
        assertEquals(56 to 305, Cast.modeNavPoint())
        assertNull("点击确认保存后应关闭标定层", overlayView())
        assertTrue("保存后应在投屏顶部提示已保存", findContaining("已保存程序坞导航位 (56, 305)").isNotEmpty())

        // 退回设置页：状态已实时刷新为已标定，且点「清除」可重置
        a.hideProjection()
        main.idle()
        assertTrue("设置页应实时显示已标定坐标", findContaining("56, 305").isNotEmpty())
        clickAncestor(findExact("清除").first())
        assertNull("点清除后标定坐标应为空", Cast.modeNavPoint())
        assertTrue("清除后恢复未标定说明", findContaining("未标定").isNotEmpty())

        // 从设置页点「投屏标定」后点「取消」：不保存并退回设置页
        clickAncestor(findExact("投屏标定").first())
        assertNotNull(overlayView())
        tapOn(overlayView()!!.getChildAt(0), 50f, 300f)
        clickAncestor(findExact("取消").first())
        assertNull("点取消不得保存坐标", Cast.modeNavPoint())
        assertNull(overlayView())
        val projActive = MainActivity::class.java.getDeclaredField("projection").apply { isAccessible = true }.get(a)
            .let { it.javaClass.getMethod("getActive").invoke(it) as Boolean }
        assertFalse("从设置页进入标定后点取消应退回设置页", projActive)

        // 底部程序坞布局：快捷面板入口打开标定，拒绝主画面 (380, 310)，接受底部程序坞 (280, 668) 并手动确认保存
        attachMockSession(dockBottom = true, widthMm = 250)
        a.showProjection()
        a.openOverlay(::quickSheet)
        main.idle()
        clickAncestor(findExact("标定导航位").first())
        val ovBottom = overlayView()
        assertNotNull(ovBottom)
        val bottomTouch = ovBottom!!.getChildAt(0)
        tapOn(bottomTouch, 380f, 310f)
        assertNull("底部程序坞模式不得接受主画面坐标", Cast.modeNavPoint())
        tapOn(bottomTouch, 280f, 668f)
        assertNotNull("底部点选后同样需手动确认", overlayView())
        clickAncestor(findExact("确认保存").first())
        assertEquals(280 to 668, Cast.modeNavPoint())
        assertNull(overlayView())

        // 切到后台 onStop 时若标定层仍打开，必须自动关闭
        a.startModeNavCalibration()
        main.idle()
        assertNotNull(overlayView())
        controller.pause().stop()
        main.idle()
        assertNull("退到后台必须关闭标定覆盖层", overlayView())

        controller.destroy()
    }

    @Test
    fun modeKeyIsInterceptedWithoutInterruptingCalibrationAndBackRespectsOrigin() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a = controller.get()
        val main = shadowOf(Looper.getMainLooper())
        Session.begin("iPhone 16 Pro", 0)
        for (i in 1..Session.STAGES) Session.stageDone(i * 500L)
        a.hideProjection()
        a.show(MainActivity.BASE_PAGE)
        main.idle()

        fun overlayView(): ViewGroup? =
            MainActivity::class.java.getDeclaredField("overlay").apply { isAccessible = true }.get(a) as? ViewGroup

        fun projectionActive(): Boolean = MainActivity::class.java.getDeclaredField("projection")
            .apply { isAccessible = true }.get(a)
            .let { it.javaClass.getMethod("getActive").invoke(it) as Boolean }

        setField(Cast, "iap", Handler(Looper.getMainLooper()))
        val (_, outbox) = attachMockSession(dockBottom = false, widthMm = 250)
        Prefs[Prefs.BLOCK_MODE] = 2

        // 从设置页进入标定：未标定与已标定状态下按 MODE 键都只能静默拦截，不能发 HID、也不能关闭标定层
        a.startModeNavCalibration(fromSettings = true)
        main.idle()
        assertTrue(Cast.modeCalibrating)
        assertNotNull(overlayView())
        assertTrue("未标定标定中按 MODE 键应拦截", Cast.modeKey())
        Cast.saveModeNavPoint(56, 305)
        assertTrue("已标定标定中按 MODE 键也应拦截", Cast.modeKey())
        main.idle()
        assertNotNull("标定中按 MODE 键不得关闭标定覆盖层", overlayView())
        outbox.close()
        assertNull("标定中按 MODE 键不得向手机发送任何 HID 报文", outbox.take(ByteArray(12)))

        // 从设置页进入标定后按硬件返回键：与点击「取消」一致，关闭覆盖层并退回设置页
        a.onBackPressed()
        main.idle()
        assertNull(overlayView())
        assertFalse(Cast.modeCalibrating)
        assertFalse("从设置页标定时按返回键应退回设置页", projectionActive())

        // 从投屏快捷面板进入标定后按硬件返回键：仅关闭覆盖层，留在投屏画面
        a.showProjection()
        a.startModeNavCalibration(fromSettings = false)
        main.idle()
        assertNotNull(overlayView())
        assertTrue(Cast.modeCalibrating)
        a.onBackPressed()
        main.idle()
        assertNull(overlayView())
        assertFalse(Cast.modeCalibrating)
        assertTrue("从投屏标定时按返回键应留在投屏画面", projectionActive())

        controller.pause().stop().destroy()
    }

    @Test
    fun modeNavCalibrationHintFitsWithoutClippingAtAllUiSizes() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a = controller.get()
        val main = shadowOf(Looper.getMainLooper())
        Session.begin("iPhone 16 Pro", 0)
        for (i in 1..Session.STAGES) Session.stageDone(i * 500L)
        attachMockSession(dockBottom = false, widthMm = 250)
        val savedSize = Prefs[Prefs.UI_SIZE]
        val savedBar = Prefs[Prefs.TOP_BAR]
        try {
            MainActivity::class.java.getDeclaredField("topBar").apply { isAccessible = true }.setInt(a, 71)
            Prefs[Prefs.TOP_BAR] = 1
            for (sz in 1..3) {
                Prefs[Prefs.UI_SIZE] = sz
                a.startModeNavCalibration(fromSettings = false)
                main.idle()
                val found = ArrayList<View>()
                a.window.decorView.findViewsWithText(found, "绿色高亮程序坞里的导航图标", View.FIND_VIEWS_WITH_TEXT)
                val hint = found.firstOrNull { it is TextView } as? TextView
                assertNotNull("界面大小 $sz 应显示标定引导文案", hint)
                assertTrue("标定引导文案 maxLines 至少为 3 防大号字裁切", hint!!.maxLines >= 3)
                assertTrue("标定引导文案行高应完整排布", hint.lineCount <= hint.maxLines)
                a.closeOverlay()
                main.idle()
            }
        } finally {
            Prefs[Prefs.UI_SIZE] = savedSize
            Prefs[Prefs.TOP_BAR] = savedBar
            main.idle()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun fastReconnectPreservesConnectedPhoneName() {
        val main = shadowOf(Looper.getMainLooper())
        try {
            Session.begin("小明的iPhone", 0, false)
            for (i in 1..Session.STAGES) Session.stageDone(i * 200L)
            assertEquals(Session.CONNECTED, Session.state)
            assertEquals("小明的iPhone", Session.phone)

            Cast.onSessionEnd("手机重新连接")
            Cast.onSession("192.168.50.2")
            main.idle()
            assertEquals("快速重连应保留已连接手机名称而非退回 iPhone", "小明的iPhone", Session.phone)
        } finally {
            Cast.onSessionEnd("测试结束")
            main.idle()
            Session.end()
        }
    }
}
