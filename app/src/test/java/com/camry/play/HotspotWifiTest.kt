package com.camry.play

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** 系统 Wi-Fi 没开、打不开的时候：替它开一次，还不行就把原因说出来，用户重试时再开。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], application = Application::class)
class HotspotWifiTest {
    private val app = RuntimeEnvironment.getApplication()
    private val wifi = app.getSystemService(Context.WIFI_SERVICE) as WifiManager

    /** 通知在两条线程之间来回：各转几遍，都做完为止。 */
    private fun settle() {
        val h = Hotspot::class.java.getDeclaredField("handler").apply { isAccessible = true }.get(null) as Handler
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idle()
            shadowOf(h.looper).idle()
        }
    }

    /** 系统 Wi-Fi 变成这个状态，照真的那样发通知。 */
    private fun turn(state: Int) {
        shadowOf(wifi).setWifiState(state)
        app.sendBroadcast(Intent(WifiManager.WIFI_STATE_CHANGED_ACTION))
        settle()
    }

    private fun f(name: String) = Hotspot::class.java.getDeclaredField(name).apply { isAccessible = true }

    /** Hotspot 整个进程只有一个：别的测试留下的先清掉。 */
    @Before
    fun clear() {
        Session.end()
        for (n in arrayOf("up", "started", "starting", "asked", "stale", "dialing", "active", "quiet")) f(n).setBoolean(null, false)
        f("problem").set(null, "")
        f("reopened").setLong(null, -60_000L)
        Prefs.init(app)
    }

    /** 手机一直进不来：起来了也整个重起一遍。蓝牙那边马上就知道现在没有热点，不会抢着去连。 */
    @Test
    fun dhcpExitOnlyTearsDownItsOwnHotspotAndShare() {
        Hotspot.start(app)
        settle()
        val file = java.io.File(app.cacheDir, "fake.sock")
        val old = DhcpLink(file, {}, {})
        val current = DhcpLink(file, {}, {})
        f("link").set(null, current)
        f("up").setBoolean(null, true)
        Share.start(app, java.net.InetAddress.getLoopbackAddress(), 0)
        var changes = 0
        var seenState = ""
        var seenDhcpState = ""
        var seenProblem = ""
        Hotspot.onChange = Runnable {
            changes++
            seenState = Hotspot.state
            seenDhcpState = Hotspot.dhcpState
            seenProblem = Hotspot.problem
        }
        try {
            Hotspot.dhcpGone(old)
            settle()
            assertTrue(Hotspot.up && Share.running)
            assertEquals(0, changes)
            Hotspot.dhcpGone(current)
            settle()
            assertFalse(Hotspot.up || Share.running)
            assertEquals(1, changes)
            assertEquals("-已停", seenState)
            assertEquals("-DHCP 程序退出了", seenDhcpState)
            assertTrue(seenProblem.isNotEmpty())
        } finally {
            Share.stop()
            Hotspot.onChange = null
        }
    }

    @Test
    fun rebuildsAHotspotThatIsUp() {
        shadowOf(wifi).setWifiState(WifiManager.WIFI_STATE_DISABLED)
        Hotspot.start(app)
        settle()
        shadowOf(wifi).setWifiState(WifiManager.WIFI_STATE_ENABLED)
        f("up").setBoolean(null, true)
        f("started").setBoolean(null, true)
        Hotspot.retry(false)
        settle()
        assertTrue("好好的不动它", Hotspot.up && Hotspot.started)
        // Wi-Fi 还没开好：旧的先收掉，新的等它开好才起
        shadowOf(wifi).setWifiState(WifiManager.WIFI_STATE_ENABLING)
        f("dhcpState").set(null, "+在跑")
        Hotspot.retry(true)
        assertFalse(Hotspot.up || Hotspot.started)
        settle()
        assertEquals("旧的那一套先收掉", "-已停", Hotspot.dhcpState)
        assertEquals("", Hotspot.problem)
        turn(WifiManager.WIFI_STATE_ENABLED)
        assertTrue("真的去重起了：" + Hotspot.problem, Hotspot.problem.startsWith("root 通道用不了"))
        assertFalse(f("stale").getBoolean(null))
    }

    /** 从开始连手机到断开（或没连上）停着扫描，其余时候放开；中间换手的那一下不来回开关。 */
    @Test
    fun scanningStopsFromDialingUntilTheEnd() {
        shadowOf(wifi).setWifiState(WifiManager.WIFI_STATE_DISABLED)
        Hotspot.start(app)
        settle()
        val sent = ArrayList<String>()
        val chip = Hotspot.chip
        Hotspot.chip = { sent.add(if (it == Hotspot.QUIET) "停" else "放开"); null }
        val h = f("handler").get(null) as Handler
        fun later() = shadowOf(h.looper).idleFor(java.time.Duration.ofSeconds(2))
        fun check(vararg want: String) {
            assertEquals(want.toList(), sent)
            sent.clear()
        }
        try {
            f("up").setBoolean(null, true)
            // 没连上
            Hotspot.dialing(true)
            settle()
            check("停")
            Hotspot.dialing(false)
            settle()
            check()
            later()
            check("放开")
            // 连上、投屏、断开
            Hotspot.dialing(true)
            Hotspot.dialing(false)
            Session.begin("iPhone", 0)
            later()
            check("停")
            Session.reach(3, 10)
            assertEquals(Session.CONNECTED, Session.state)
            later()
            check()
            Session.end()
            later()
            check("放开")
            // 连到一半失败，马上又连：不放开
            Session.begin("iPhone", 0)
            settle()
            Session.fail("x", "", 5)
            Session.begin("iPhone", 6)
            later()
            check("停")
            Session.fail("x", "", 7)
            later()
            check("放开")
            // 热点没起来时不发命令
            f("up").setBoolean(null, false)
            Hotspot.dialing(true)
            later()
            check()
        } finally {
            Hotspot.chip = chip
            Hotspot.dialing(false)
            Session.end()
        }
    }

    @Test
    fun opensWifiOnceThenSaysWhatIsWrong() {
        shadowOf(wifi).setWifiState(WifiManager.WIFI_STATE_DISABLED)
        Hotspot.start(app)
        settle()
        assertTrue("替系统打开", wifi.isWifiEnabled)
        assertEquals("正在开，不算失败", "", Hotspot.problem)
        // Wi-Fi 好了，接着去起热点；这里没有 root 通道，热点起不来，原因要说出来
        turn(WifiManager.WIFI_STATE_ENABLED)
        assertTrue(Hotspot.problem, Hotspot.problem.startsWith("root 通道用不了"))
        assertFalse(Hotspot.started || Hotspot.up)

        turn(WifiManager.WIFI_STATE_ENABLING)
        turn(WifiManager.WIFI_STATE_DISABLED)
        assertEquals("车机的 Wi-Fi 没有打开", Hotspot.problem)
        assertFalse("只替它开一次，不和用户抢", wifi.isWifiEnabled)

        // 用户点了重试：再开一次，热点也真的再起一次
        Hotspot.retry(false)
        settle()
        assertTrue(wifi.isWifiEnabled)
        assertEquals("正在开，不算失败", "", Hotspot.problem)
        turn(WifiManager.WIFI_STATE_ENABLED)
        assertTrue(Hotspot.problem, Hotspot.problem.startsWith("root 通道用不了"))
    }

    /** 系统 Wi-Fi 还在开的时候蓝牙就能先去连手机、握手鉴权；热点没起来就不让蓝牙继续等。 */
    @Test
    fun bluetoothMayStartWhileTheWifiIsStillOpening() {
        shadowOf(wifi).setWifiState(WifiManager.WIFI_STATE_DISABLED)
        Hotspot.start(app)
        settle()
        assertTrue("系统 Wi-Fi 还在开，先让蓝牙去连", Hotspot.started)
        turn(WifiManager.WIFI_STATE_ENABLED)
        assertFalse("热点没起来，不能留着 started", Hotspot.started || Hotspot.up)
    }

    /** 开机时系统自己已经在开 Wi-Fi（WIFI_STATE_ENABLING）：同样立刻放行蓝牙并提前准备，不白等。 */
    @Test
    fun enablingWifiAtBootPrewarmsAndStartsBluetooth() {
        shadowOf(wifi).setWifiState(WifiManager.WIFI_STATE_ENABLING)
        Hotspot.start(app)
        settle()
        assertTrue("系统 Wi-Fi 正在开，应立刻放行蓝牙并行握手", Hotspot.started)
        assertEquals("", Hotspot.problem)
        turn(WifiManager.WIFI_STATE_ENABLED)
        assertTrue(Hotspot.problem.startsWith("root 通道用不了"))
        assertFalse(Hotspot.started || Hotspot.up)
    }

    /** 有线连接期间拔线，不用再等系统报告 Wi-Fi 已开好。 */
    @Test
    fun prewarmsWhileWifiIsOpeningAfterEarlyCableRemoval() {
        shadowOf(wifi).setWifiState(WifiManager.WIFI_STATE_DISABLED)
        Wired.connecting = true
        try {
            Hotspot.start(app)
            settle()
            turn(WifiManager.WIFI_STATE_ENABLING)
            assertFalse(Hotspot.started)
            Wired.connecting = false
            Hotspot.go()
            settle()
            assertTrue(Hotspot.started)
            assertFalse(Hotspot.up)
            assertEquals("", Hotspot.problem)
            turn(WifiManager.WIFI_STATE_ENABLED)
            assertTrue(Hotspot.problem.startsWith("root 通道用不了"))
        } finally {
            Wired.connecting = false
        }
    }

    /** 插着 iPhone 上电：系统 Wi-Fi 照样先开，热点等有线连完；那时 Wi-Fi 还没开好也不算失败。 */
    @Test
    fun waitsForTheWiredConnection() {
        shadowOf(wifi).setWifiState(WifiManager.WIFI_STATE_DISABLED)
        Wired.connecting = true
        try {
            Hotspot.start(app)
            settle()
            assertTrue("系统 Wi-Fi 照样先开", wifi.isWifiEnabled)
            turn(WifiManager.WIFI_STATE_ENABLED)
            assertEquals("有线还在连，没去起热点", "", Hotspot.problem)

            Wired.connecting = false
            shadowOf(wifi).setWifiState(WifiManager.WIFI_STATE_DISABLED)
            Hotspot.go()
            settle()
            assertEquals("Wi-Fi 还没开好，不算没打开", "", Hotspot.problem)
            shadowOf(wifi).setWifiState(WifiManager.WIFI_STATE_ENABLED)
            Hotspot.go()
            settle()
            assertTrue("有线连完了，去起热点", Hotspot.problem.startsWith("root 通道用不了"))
        } finally {
            Wired.connecting = false
        }
    }

    /** 投屏中被关掉：马上再打开；一分钟里又被关，就不和它抢。没在投屏时不管。 */
    @Test
    fun reopensWifiTurnedOffWhileCasting() {
        shadowOf(wifi).setWifiState(WifiManager.WIFI_STATE_DISABLED)
        Hotspot.start(app)
        settle()
        val h = f("handler").get(null) as Handler
        val chip = Hotspot.chip
        Hotspot.chip = { null }
        fun casting() {
            f("up").setBoolean(null, true)
            Session.begin("iPhone", 0)
            settle()
        }
        try {
            casting()
            turn(WifiManager.WIFI_STATE_DISABLED)
            assertTrue("马上再打开", wifi.isWifiEnabled)
            assertEquals("车机的 Wi-Fi 被关掉了，正在重新打开", Hotspot.problem)

            // 命令发了、状态还没变，这时又来一条旧通知：不算没打开
            turn(WifiManager.WIFI_STATE_DISABLED)
            assertEquals("车机的 Wi-Fi 被关掉了，正在重新打开", Hotspot.problem)
            // 过了八秒还关着，才算
            f("up").setBoolean(null, false)
            shadowOf(h.looper).idleFor(java.time.Duration.ofSeconds(9))
            assertEquals("车机的 Wi-Fi 没有打开", Hotspot.problem)

            // 一分钟里又被关：不再替它开
            casting()
            turn(WifiManager.WIFI_STATE_DISABLED)
            assertFalse(wifi.isWifiEnabled)
            assertEquals("车机的 Wi-Fi 没有打开", Hotspot.problem)

            // 过了一分钟：可以再开
            shadowOf(h.looper).idleFor(java.time.Duration.ofSeconds(61))
            casting()
            turn(WifiManager.WIFI_STATE_DISABLED)
            assertTrue(wifi.isWifiEnabled)

            // 没在投屏：不管
            Session.end()
            settle()
            shadowOf(h.looper).idleFor(java.time.Duration.ofSeconds(61))
            f("up").setBoolean(null, true)
            turn(WifiManager.WIFI_STATE_DISABLED)
            assertFalse(wifi.isWifiEnabled)
        } finally {
            Hotspot.chip = chip
            Session.end()
        }
    }

    /** 预热超时或系统 Wi-Fi 静默卡住时（up=false, started=true, problem=""），用户点重试仍必须重新拉起 Wi-Fi 和热点。 */
    @Test
    fun retryRestartsHotspotWhenPrewarmStalledWithoutProblem() {
        shadowOf(wifi).setWifiState(WifiManager.WIFI_STATE_DISABLED)
        Hotspot.start(app)
        settle()
        // 模拟 prewarm 结束后系统 Wi-Fi 又掉回关闭且没发广播：up=false, started=true, problem=""
        shadowOf(wifi).setWifiState(WifiManager.WIFI_STATE_DISABLED)
        f("up").setBoolean(null, false)
        f("started").setBoolean(null, true)
        f("starting").setBoolean(null, false)
        f("problem").set(null, "")

        Hotspot.retry(false)
        settle()
        assertTrue("retry(false) 必须重新打开系统 Wi-Fi", wifi.isWifiEnabled)
        assertTrue("retry(false) 必须重新进入准备流程", Hotspot.started)
    }
}
