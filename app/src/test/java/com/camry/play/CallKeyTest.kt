package com.camry.play

import android.os.Handler
import android.os.Looper
import com.camry.play.carplay.AirPlay
import com.camry.play.carplay.Iap2Session
import com.camry.play.carplay.Identity
import com.camry.play.carplay.Info
import com.camry.play.carplay.Outbox
import com.camry.play.carplay.Plist
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

    private fun config(dockBottom: Boolean) =
        Info.Config("Toyota", "Camry", "Toyota", "AA:BB:CC:DD:EE:FF", 1280, 720, 250, 60, null, "Toyota", dockBottom = dockBottom)

    private fun attachMockSession(dockBottom: Boolean = false): Pair<AirPlay, Outbox> {
        val cfg = config(dockBottom)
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
        Car.title = ""
        Car.artist = ""
        Car.album = ""
        Car.playing = false
        Car.onTrack = null
        Prefs[Prefs.WHEEL] = 1
        Prefs[Prefs.DOUBLE_PAUSE] = 0
        Prefs[Prefs.BLOCK_MODE] = 0
        Prefs[Prefs.DOCK] = 0
        setField(Cast, "modeExpanded", false)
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
    fun modeKeySupportsOffBlockAndFullscreenSplitToggle() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a = controller.get()
        Session.begin("iPhone 16 Pro", 0)
        for (i in 1..Session.STAGES) Session.stageDone(i * 500L)
        a.hideProjection()
        a.show(MainActivity.BASE_PAGE)
        shadowOf(Looper.getMainLooper()).idle()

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

        // 队列已关时仍要拦下 MODE，但发送失败不能改变下一次的方向。
        Prefs[Prefs.BLOCK_MODE] = 2
        assertTrue(Cast.modeKey())

        // 重新挂新队列测试 2 = 全屏/分屏 双向交替切换
        val (air, box) = attachMockSession()
        Prefs[Prefs.DOCK] = 0

        // 第 1 次按下：模拟点击左侧分屏地图区 (450, 360) 展开整屏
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
        assertEquals(450, (rDown1[2].toInt() and 0xff) or ((rDown1[3].toInt() and 0xff) shl 8))
        assertEquals(360, (rDown1[4].toInt() and 0xff) or ((rDown1[5].toInt() and 0xff) shl 8))

        // 第 2 次按下：发送原生 HID Home 键（序号 7 = AC Home 0x0223）回分屏
        assertTrue(Cast.modeKey())
        val homePress = Plist.decode(box.take(ByteArray(12))!!) as Map<*, *>
        val homeRelease = Plist.decode(box.take(ByteArray(12))!!) as Map<*, *>
        assertEquals(Info.MEDIA, homePress["uuid"])
        assertEquals(Info.KEY_HOME, (homePress["hidReport"] as ByteArray)[0].toInt())
        assertEquals(Info.KEY_NONE, (homeRelease["hidReport"] as ByteArray)[0].toInt())

        // 改了程序坞设置但手机还没重连，仍使用上次上报的位置。
        Prefs[Prefs.DOCK] = 1
        air.config = config(dockBottom = true)
        assertFalse(air.dockBottom)
        // 新会话才使用底部程序坞坐标 (380, 310)。
        val (_, bottomBox) = attachMockSession(dockBottom = true)
        assertTrue(Cast.modeKey())
        val down3 = Plist.decode(bottomBox.take(ByteArray(12))!!) as Map<*, *>
        bottomBox.take(ByteArray(12))
        val rDown3 = down3["hidReport"] as ByteArray
        assertEquals(380, (rDown3[2].toInt() and 0xff) or ((rDown3[3].toInt() and 0xff) shl 8))
        assertEquals(310, (rDown3[4].toInt() and 0xff) or ((rDown3[5].toInt() and 0xff) shl 8))

        // 验证 HID 描述符包含 0x0223 (AC Home) 且最大序号 >= 7
        val desc = Info.MEDIA_DESCRIPTOR
        val hasAcHome = (0..desc.size - 3).any {
            desc[it] == 0x0A.toByte() && desc[it + 1] == 0x23.toByte() && desc[it + 2] == 0x02.toByte()
        }
        assertTrue("MEDIA_DESCRIPTOR 必须声明 AC Home (0x0223)", hasAcHome)

        controller.pause().stop().destroy()
    }
}
