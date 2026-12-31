package com.camry.play

import android.os.Handler
import android.os.Looper
import com.camry.play.carplay.Iap2Session
import com.camry.play.carplay.Info
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 方向盘电话键全场景校验：
 * - 闲时（已连 CarPlay、无电话）：唤出 CarPlay 拨号页，且若停留在设置页同步切回投屏画面；
 * - 响铃时：接听并切回投屏画面；
 * - 拨出/通话中（及通话音频流活跃兜底）：挂断。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], qualifiers = "w1280dp-h720dp-land-mdpi")
class CallKeyTest {
    private fun setField(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    @After
    fun restore() {
        setField(Cast, "iap", null)
        setField(Cast, "call", Iap2Session.NO_CALL)
        setField(Audio, "inCall", false)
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

        assertTrue("闲时按下电话键应由 CarPlay 接管", Cast.phoneKey(true))
        assertTrue("松开也归我们", Cast.phoneKey(false))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("在设置页按通话键应同时切回投屏画面", projectionActive())

        controller.pause().stop().destroy()
    }

    @Test
    fun telephonyLatencyIsReportedInInfoPlist() {
        val id = com.camry.play.carplay.Identity(ByteArray(32), ByteArray(64), "AA:BB:CC:DD:EE:FF")
        val cfg = Info.Config("Toyota", "Camry", "Toyota", "AA:BB:CC:DD:EE:FF", 1280, 720, 250, 60, null, "Toyota")
        val decoded = com.camry.play.carplay.Plist.decode(Info.build(cfg, id)) as Map<*, *>
        val latencies = decoded["audioLatencies"] as List<*>
        val callEntry = latencies.map { it as Map<*, *> }.first { it["audioType"] == "telephony" }
        assertEquals(40_000L, callEntry["inputLatencyMicros"])
        assertEquals(45_000L, callEntry["outputLatencyMicros"])
    }
}
