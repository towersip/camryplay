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

    private fun attachMockSession(): Pair<AirPlay, Outbox> {
        val cfg = Info.Config("Toyota", "Camry", "Toyota", "AA:BB:CC:DD:EE:FF", 1280, 720, 250, 60, null, "Toyota")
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
        Session.end()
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
}
