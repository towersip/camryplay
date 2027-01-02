package com.camry.play

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.content.pm.ActivityInfo
import android.content.ComponentName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/** 开机自启：收到哪些通知打开、不重复抢、跟着开关走。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], application = Application::class)
class BootTest {
    private val app = RuntimeEnvironment.getApplication()

    private val showing = Boot.showing

    @Before
    fun clear() {
        Prefs.init(app)
        Prefs[Prefs.BOOT_ADB] = 0        // 默认不真去调 root，单个测试自己开
        set("openedAt", 0L)
        set("openedAction", "")
        set("home", false)
        Video.front = false
    }

    @After
    fun restore() {
        Boot.showing = showing
        Prefs[Prefs.METER_NAME] = Prefs.METER_NAME.def
    }

    private fun set(name: String, v: Any) = Boot::class.java.getDeclaredField(name).apply { isAccessible = true }.set(null, v)

    /** 离打开界面已经过了 [ms] 毫秒。 */
    private fun after(ms: Long) = set("openedAt", SystemClock.elapsedRealtime() - ms)

    /** 被这个页面盖住以后，有没有回到前台。 */
    private fun returns(page: String): Boolean {
        Boot.showing = { "u0 jp.pioneer.ceam.home/.screens.screen.$page t29".contains(it) }
        Boot.look(app, 0)
        return shadowOf(app).nextStartedActivity != null
    }

    /** 收到这条通知后打开了哪个界面，没打开是 null。 */
    private fun opened(action: String): String? {
        Boot().onReceive(app, Intent(action))
        ShadowLooper.idleMainLooper(Boot.AFTER_HOME_MS, TimeUnit.MILLISECONDS)
        return shadowOf(app).nextStartedActivity?.component?.className
    }

    /** 清单里登记着、现在会收到这条通知的接收器。 */
    private fun listening(action: String): List<String> =
        app.packageManager.queryBroadcastReceivers(Intent(action).setPackage(app.packageName), 0).map { it.activityInfo.name }

    @Test
    fun cancellingAutoStartAlsoCancelsQueuedOpenAndHomeRetry() {
        try {
            Boot().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
            Prefs[Prefs.AUTO_START] = 0
            ShadowLooper.idleMainLooper(Boot.AFTER_HOME_MS, TimeUnit.MILLISECONDS)
            assertNull(shadowOf(app).nextStartedActivity)
            assertFalse(returns("MM_07_02_01"))
        } finally {
            Prefs[Prefs.AUTO_START] = 1
            FlowPage.release()
        }
    }

    @Test
    fun simultaneousHomeProbesOnlyLaunchOnce() {
        after(500)
        val both = java.util.concurrent.CyclicBarrier(2)
        Boot.showing = { both.await(3, TimeUnit.SECONDS); true }
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            List(2) { pool.submit { Boot.look(app, 0) } }.forEach { it.get(5, TimeUnit.SECONDS) }
            assertEquals(MainActivity::class.java.name, shadowOf(app).nextStartedActivity?.component?.className)
            assertNull(shadowOf(app).nextStartedActivity)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun homeProbeRechecksForegroundAfterSlowLookup() {
        after(500)
        Boot.showing = { Video.front = true; true }
        Boot.look(app, 0)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test
    fun startupTimingStopsAtFirstDisplayedFrame() {
        Logs.clear()
        Startup.begin()
        ShadowLooper.idleMainLooper(250, TimeUnit.MILLISECONDS)
        Startup.mark("蓝牙服务就绪")
        ShadowLooper.idleMainLooper(750, TimeUnit.MILLISECONDS)
        Startup.firstFrame()
        Startup.firstFrame()
        Startup.mark("后台重连")
        val out = java.io.ByteArrayOutputStream()
        Logs.dump(out, true)
        val text = out.toString("UTF-8")
        assertTrue(text, text.contains("应用启动后 250 毫秒，蓝牙服务就绪"))
        assertTrue(text, text.contains("应用启动后 1000 毫秒，首帧已送显示"))
        assertEquals(1, Regex("首帧已送显示").findAll(text).count())
        assertFalse(text.contains("后台重连"))
    }

    @Test
    fun uiReadyReleasesDeferredStartupTasksOnceOrAfterFallback() {
        Logs.clear()
        Startup.begin()
        var ran = 0
        Startup.onUiReady(2_500L) { ran++ }
        assertEquals("首帧前不应提前执行非关键任务", 0, ran)
        Startup.markOnce("进入主界面")
        Startup.markOnce("进入主界面")
        Startup.signalUiReady()
        Startup.signalUiReady()
        assertEquals("首帧绘制完成应立即放行且只执行一次", 1, ran)
        ShadowLooper.idleMainLooper(3_000, TimeUnit.MILLISECONDS)
        assertEquals("兜底定时器到期不应重复执行", 1, ran)
        val out = java.io.ByteArrayOutputStream()
        Logs.dump(out, true)
        val text = out.toString("UTF-8")
        assertEquals(1, Regex("进入主界面").findAll(text).count())
        assertEquals(1, Regex("首页首帧绘制完成").findAll(text).count())

        // 未打开界面时，兜底定时应自动放行
        Startup.begin()
        var fallbackRan = 0
        Startup.onUiReady(1_500L) { fallbackRan++ }
        ShadowLooper.idleMainLooper(1_499, TimeUnit.MILLISECONDS)
        assertEquals(0, fallbackRan)
        ShadowLooper.idleMainLooper(1, TimeUnit.MILLISECONDS)
        assertEquals(1, fallbackRan)
    }

    @Test
    fun startupTimeoutOnlyReleasesItsOwnTask() {
        Startup.begin()
        val ran = mutableListOf<String>()
        Startup.onUiReady(2_500L) { ran.add("services") }
        Startup.onUiReady(4_000L) { ran.add("icon") }
        ShadowLooper.idleMainLooper(2_500, TimeUnit.MILLISECONDS)
        assertEquals(listOf("services"), ran)
        assertFalse("后台启动超时并不表示首页已绘制", Startup.isUiReady)

        Startup.onUiReady(2_500L) { ran.add("late") }
        ShadowLooper.idleMainLooper(1_500, TimeUnit.MILLISECONDS)
        assertEquals(listOf("services", "icon"), ran)
        Startup.signalUiReady()
        assertTrue(Startup.isUiReady)
        ShadowLooper.idleMainLooper(2_500, TimeUnit.MILLISECONDS)
        assertEquals(listOf("services", "icon", "late"), ran)
    }

    @Test
    fun bootLaunchDisablesTransitionAnimation() {
        Boot().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        ShadowLooper.idleMainLooper(Boot.AFTER_HOME_MS, TimeUnit.MILLISECONDS)
        val started = shadowOf(app).nextStartedActivity
        assertEquals(MainActivity::class.java.name, started?.component?.className)
        assertTrue(
            "开机自启应跳过系统转场动画以缩短首帧空窗",
            ((started?.flags ?: 0) and Intent.FLAG_ACTIVITY_NO_ANIMATION) != 0,
        )
    }

    @Test
    fun opensOncePerPowerOn() {
        val main = MainActivity::class.java.name
        for ((first, second) in listOf(Intent.ACTION_BOOT_COMPLETED to Boot.RESUME, Boot.RESUME to Intent.ACTION_BOOT_COMPLETED)) {
            set("openedAt", 0L)
            assertEquals(main, opened(first))
            after(20_000)
            assertNull("同一次上电，不再抢回来", opened(second))
            after(70_000)
            assertEquals("又上电一次", main, opened(second))
        }
        // 短时熄火再上电（20 秒内再次收到 RESUME）：同一种广播超过 5 秒防抖应重新打开；5 秒内防抖不重复开
        set("openedAt", 0L)
        assertEquals(main, opened(Boot.RESUME))
        after(2_000)
        assertNull("5 秒内防抖", opened(Boot.RESUME))
        after(20_000)
        assertEquals("短时熄火再上电，应重新自启", main, opened(Boot.RESUME))
        // 开机计时回到了过去，不能当成刚打开过
        after(-5_000)
        assertEquals(main, opened(Boot.RESUME))
        assertNull("别的通知不管", opened("x"))
    }

    /** 没挡住原厂桌面：先让它出来，我们再打开，才不会被它盖住。 */
    @Test
    fun opensAfterTheHomePage() {
        Boot().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        ShadowLooper.idleMainLooper(Boot.AFTER_HOME_MS - 1, TimeUnit.MILLISECONDS)
        assertNull("桌面还没出来", shadowOf(app).nextStartedActivity)
        ShadowLooper.idleMainLooper(1, TimeUnit.MILLISECONDS)
        assertEquals(MainActivity::class.java.name, shadowOf(app).nextStartedActivity?.component?.className)

        set("openedAt", 0L)
        Boot().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        Video.front = true
        ShadowLooper.idleMainLooper(Boot.AFTER_HOME_MS, TimeUnit.MILLISECONDS)
        assertNull("用户已经自己打开了", shadowOf(app).nextStartedActivity)
    }

    /** 挡住了原厂桌面就马上打开，之后不再打开第二次，过几秒还原。 */
    @Test
    fun opensAtOnceWhenTheHomePageIsHeld() {
        fun f(name: String) = FlowPage::class.java.getDeclaredField(name).apply { isAccessible = true }
        Boot().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertTrue(f("holding").getBoolean(FlowPage))
        @Suppress("UNCHECKED_CAST") (f("held").get(FlowPage) as () -> Unit)()
        ShadowLooper.idleMainLooper()
        assertEquals(MainActivity::class.java.name, shadowOf(app).nextStartedActivity?.component?.className)
        ShadowLooper.idleMainLooper(Boot.HOLD_MS, TimeUnit.MILLISECONDS)
        assertNull("只打开一次", shadowOf(app).nextStartedActivity)
        assertFalse("还原了", f("holding").getBoolean(FlowPage))
    }

    @Test
    fun secondResumeGetsItsOwnFullHoldWindow() {
        val holding = FlowPage::class.java.getDeclaredField("holding").apply { isAccessible = true }
        fun pass(ms: Long) = ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS)
        Boot().onReceive(app, Intent(Boot.RESUME))
        pass(5_500)
        Boot().onReceive(app, Intent(Boot.RESUME))
        pass(Boot.HOLD_MS - 5_500)
        assertTrue("上一轮的还原任务不能解除本轮拦截", holding.getBoolean(null))
        pass(5_499)
        assertTrue(holding.getBoolean(null))
        pass(1)
        assertFalse("本轮到期仍须还原", holding.getBoolean(null))
    }

    private fun running(on: Boolean) = Wired::class.java.getDeclaredField("running").apply { isAccessible = true }.setBoolean(null, on)

    /** 开关开着：上电 15 秒后把 USB 口切到 adb，同一次上电只切一次。关着不切。 */
    @Test
    fun opensAdbOnceAWhileAfterPowerOn() {
        val called = java.util.concurrent.Semaphore(0)
        val was = Boot.adb
        Boot.adb = { called.release(); null }
        fun pass(ms: Long) = ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS)
        try {
            Prefs[Prefs.DEBUG] = 1
            Boot().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
            pass(Boot.ADB_MS * 2)
            assertFalse("关着不切", called.tryAcquire(200, TimeUnit.MILLISECONDS))

            Prefs[Prefs.BOOT_ADB] = 1
            set("openedAt", 0L)
            Boot().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
            Boot().onReceive(app, Intent(Boot.RESUME))
            pass(Boot.ADB_MS - 100)
            assertFalse("刚上电先不切", called.tryAcquire(200, TimeUnit.MILLISECONDS))
            pass(100)
            assertTrue("到时间切", called.tryAcquire(3, TimeUnit.SECONDS))
            pass(Boot.ADB_MS * 2)
            assertFalse("只切一次", called.tryAcquire(200, TimeUnit.MILLISECONDS))

            running(true)
            set("openedAt", 0L)
            Boot().onReceive(app, Intent(Boot.RESUME))
            pass(Boot.ADB_MS * 2)
            assertFalse("正在用有线，不切", called.tryAcquire(200, TimeUnit.MILLISECONDS))
        } finally {
            running(false)
            Prefs[Prefs.DEBUG] = 0
            Prefs[Prefs.BOOT_ADB] = 0
            Boot.adb = was
        }
    }

    @Test
    fun bootAdbRequiresOptInAtPowerOnAndAtExecution() {
        val called = java.util.concurrent.Semaphore(0)
        val was = Boot.adb
        Boot.adb = { called.release(); null }
        fun changeDuringDelay(pref: Pref, from: Int, to: Int) {
            Prefs[pref] = from
            set("openedAt", 0L)
            Boot().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
            ShadowLooper.idleMainLooper(Boot.ADB_MS - 1, TimeUnit.MILLISECONDS)
            Prefs[pref] = to
            ShadowLooper.idleMainLooper(1, TimeUnit.MILLISECONDS)
            assertFalse("${pref.key} 从 $from 改为 $to 时不应切换 USB", called.tryAcquire(200, TimeUnit.MILLISECONDS))
            Prefs[pref] = 1
        }
        try {
            Prefs[Prefs.BOOT_ADB] = 1
            Prefs[Prefs.DEBUG] = 1
            if (!BuildConfig.DEBUG_PAGE) {
                changeDuringDelay(Prefs.DEBUG, 0, 1)
                changeDuringDelay(Prefs.DEBUG, 1, 0)
            }
            changeDuringDelay(Prefs.BOOT_ADB, 0, 1)
            changeDuringDelay(Prefs.BOOT_ADB, 1, 0)
            changeDuringDelay(Prefs.AUTO_START, 1, 0)
        } finally {
            Prefs[Prefs.DEBUG] = 0
            Prefs[Prefs.BOOT_ADB] = 0
            Prefs[Prefs.AUTO_START] = 1
            Boot.adb = was
        }
    }

    @Test
    fun comesBackOnceWhenTheHomePageStartsByItself() {
        assertEquals(MainActivity::class.java.name, opened(Intent.ACTION_BOOT_COMPLETED))
        assertFalse("别的页面", returns("MM_05_02_04_01"))
        assertFalse("实名认证页不管", returns("MM_07_02_09"))
        Video.front = true
        assertFalse("已经在前台", returns("MM_07_02_01"))
        Video.front = false
        assertTrue("桌面自己启动", returns("MM_07_02_01"))
        assertFalse("只回来一次，再出来就是用户按的", returns("MM_07_02_01"))
        after(70_000)
        opened(Boot.RESUME)
        assertTrue("下次上电重新算", returns("MM_07_02_01"))
        after(70_000)
        opened(Boot.RESUME)
        assertTrue("混动 813B 桌面启动时也能拉回前台", returns("MM_07_02_01_813"))
    }

    /** 过了上电那一阵再被盖住：是用户按的，连看都不看。 */
    @Test
    fun looksOnlyRightAfterPowerOn() {
        val looked = java.util.concurrent.Semaphore(0)
        Boot.showing = { if (Thread.currentThread().name == "boot" && it.endsWith("MM_07_02_01")) looked.release(); false }   // 别的测试留下的 flow 线程也会来看，不数它
        opened(Intent.ACTION_BOOT_COMPLETED)
        Boot.left(app)
        assertTrue(looked.tryAcquire(5, TimeUnit.SECONDS))
        assertTrue("一共看三次", looked.tryAcquire(2, 5, TimeUnit.SECONDS))
        after(Boot.HOME_MS + 1_000)
        Boot.left(app)
        assertFalse(looked.tryAcquire(900, TimeUnit.MILLISECONDS))
    }

    /** 切到爱趣听后打开了几次界面。[top] 是每次去看时最上面的页面。 */
    private fun follows(top: () -> String): Int {
        Boot.showing = { top().contains(it) }
        Boot.follow(app, 0)
        var n = 0
        while (shadowOf(app).nextStartedActivity != null) n++
        return n
    }

    @Test
    fun opensWhenFlowIsPicked() {
        assertEquals("爱趣听没出来", 1, follows { "u0 jp.pioneer.ceam.av/.x t1" })
        assertEquals("爱趣听盖住，只回来一次", 2, follows { "u0 com.tencent.wecarflow/.x t1" })
        assertEquals("桌面盖住，也只回来一次", 2, follows { "u0 jp.pioneer.ceam.home/.screens.screen.MM_07_02_01 t1" })
        assertEquals("混动的桌面", 2, follows { "u0 jp.pioneer.ceam.home/.screens.screen.MM_07_02_01_813 t1" })
        assertEquals("桌面的别的页不管", 1, follows { "u0 jp.pioneer.ceam.home/.screens.screen.MM_07_02_09 t1" })
        var looks = 0                          // 前两次是看地图，第三次看到爱趣听，之后是桌面
        assertEquals("爱趣听退出后露出桌面，两次都回来", 3, follows { if (looks++ < 3) "u0 com.tencent.wecarflow/.x t1" else "u0 jp.pioneer.ceam.home/.screens.screen.MM_07_02_01 t1" })
        assertEquals("腾讯地图", 0, follows { "u0 com.tencent.wecarnavi/.x t1" })
        assertEquals("高德", 0, follows { "u0 com.autonavi.amapauto/.x t1" })

        fun picked(): Boolean {
            Boot.flow(app)
            for (i in 0 until 50) {
                if (shadowOf(app).nextStartedActivity != null) return true
                Thread.sleep(2)
            }
            return false
        }
        Boot.showing = { false }
        Prefs[Prefs.METER_NAME] = 0
        assertFalse("开关关着", picked())
        Prefs[Prefs.METER_NAME] = 1
        Video.front = true
        assertFalse("已经在前台", picked())
        Video.front = false
        assertTrue(picked())
        assertFalse("两个通知挨着来只算一次", picked())
    }

    /** 上电十几秒后 4G 卡注册上网，运营商的编号变了：界面不能被重建，不然投屏画面就没了。 */
    @Test
    fun screenSurvivesTheSimRegistering() {
        val a = app.packageManager.getActivityInfo(ComponentName(app, MainActivity::class.java), 0)
        val both = ActivityInfo.CONFIG_MCC or ActivityInfo.CONFIG_MNC
        assertEquals(both, a.configChanges and both)
    }

    @Test
    fun followsTheSwitch() {
        val me = listOf(Boot::class.java.name)
        for (a in listOf(Boot.RESUME, Intent.ACTION_BOOT_COMPLETED)) {
            Prefs[Prefs.AUTO_START] = 1
            Boot.sync(app)
            assertEquals(a, me, listening(a))
            Prefs[Prefs.AUTO_START] = 0
            Boot.sync(app)
            assertEquals(a, emptyList<String>(), listening(a))
        }
        Prefs[Prefs.AUTO_START] = 1
        Boot.sync(app)
        assertEquals(me, listening(Boot.RESUME))
    }
}
