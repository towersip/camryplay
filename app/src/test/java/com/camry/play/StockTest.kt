package com.camry.play

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Looper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 禁用腾讯语音、爱趣听、车机微信：默认不动，只在用户拨了才动，各管各的，没弄成就拨回去。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], application = Application::class)
class StockTest {
    private val app = RuntimeEnvironment.getApplication()
    private val speech = "com.tencent.wecarspeech"
    private val flow = "com.tencent.wecarflow"
    private val wechat = "com.tencent.mm"
    private val root = Stock.root
    private val ran = ArrayList<String>()

    @Before
    fun install() {
        Prefs.init(app)
        for (name in arrayOf(speech, flow, wechat)) shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = name
            applicationInfo = ApplicationInfo().apply { packageName = name; enabled = true }
        })
        Stock.root = {
            ran.add(it)
            system(it.substringAfterLast(' '), "disable-user" in it)
            null
        }
    }

    @After
    fun restore() {
        Stock.root = root
    }

    private fun system(name: String, off: Boolean) = app.packageManager.setApplicationEnabledSetting(
        name, if (off) PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, 0,
    )

    @Test
    fun touchesNothingByDefault() {
        for (s in Stock.values()) {
            s.read(app)
            assertFalse(Prefs.on(s.pref))
            assertTrue(s.apply(app))
        }
        assertTrue(ran.isEmpty())
    }

    @Test
    fun disablesOnlyTheChosenOneAndRestoresFactoryState() {
        Prefs[Prefs.NO_FLOW] = 1
        for (s in Stock.values()) assertTrue(s.apply(app))
        assertTrue(Stock.FLOW.apply(app))
        Prefs[Prefs.NO_FLOW] = 0
        assertTrue(Stock.FLOW.apply(app))
        Prefs[Prefs.NO_SPEECH] = 1
        assertTrue(Stock.SPEECH.apply(app))
        Prefs[Prefs.NO_WECHAT] = 1
        for (s in Stock.values()) assertTrue(s.apply(app))
        assertEquals(
            listOf("pm disable-user --user 0 $flow", "pm default-state --user 0 $flow", "pm disable-user --user 0 $speech", "pm disable-user --user 0 $wechat"),
            ran,
        )
    }

    /** 重新装了我们、或者清过数据：开关照系统里的实际情况来，不然没法恢复。 */
    @Test
    fun followsTheSystemAfterReinstall() {
        system(speech, true)
        for (s in Stock.values()) s.read(app)
        assertTrue(Prefs.on(Prefs.NO_SPEECH))
        assertFalse(Prefs.on(Prefs.NO_FLOW))
        assertTrue(ran.isEmpty())
    }

    @Test
    fun startupReadDoesNotOverwriteASwitchChangedWhilePmIsBusy() {
        system(wechat, true)
        val applyCommand = Stock.root
        val started = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val finished = CountDownLatch(1)
        Stock.root = { cmd ->
            started.countDown()
            resume.await(5, TimeUnit.SECONDS)
            try { applyCommand(cmd) } finally { finished.countDown() }
        }
        // create 后暂不挂载窗口，启动查询的 root.post 尚未执行。
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            Prefs[Prefs.NO_SPEECH] = 1
            assertTrue(started.await(3, TimeUnit.SECONDS))
            controller.start().resume().visible()
            for (i in 1..300) {
                shadowOf(Looper.getMainLooper()).idle()
                if (Prefs.on(Prefs.NO_WECHAT)) break
                Thread.sleep(10)
            }
            assertTrue("未动过的开关仍应从系统同步", Prefs.on(Prefs.NO_WECHAT))
            assertTrue("系统查询时语音仍启用，不能覆盖用户刚刚请求的停用", Prefs.on(Prefs.NO_SPEECH))
        } finally {
            resume.countDown()
            finished.await(3, TimeUnit.SECONDS)
            controller.pause().stop().destroy()
        }
        assertTrue(Stock.SPEECH.isDisabled(app))
        assertEquals(listOf("pm disable-user --user 0 $speech"), ran)
    }

    @Test
    fun flipsBackWhenTheCommandFails() {
        Stock.root = { "命令没有成功" }
        Prefs[Prefs.NO_SPEECH] = 1
        assertFalse(Stock.SPEECH.apply(app))
        Stock.SPEECH.read(app)
        assertFalse(Prefs.on(Prefs.NO_SPEECH))
    }
}
