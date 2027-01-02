package com.camry.play

import android.app.Application
import android.net.LocalSocket
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import com.camry.play.carplay.Identity
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** 刚上电时手机启用设备，可能比投屏的身份加载好还早：先欠着，加载好了补发开场。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], application = Application::class)
class WiredOpeningTest {
    private val thread = HandlerThread("wired-test").apply { start() }
    private val was = identity().get(null)

    private fun identity() = Cast::class.java.getDeclaredField("identity").apply { isAccessible = true }
    private fun f(name: String) = Wired::class.java.getDeclaredField(name).apply { isAccessible = true }
    private val peer = LocalSocket()
    private fun begin() = Wired::class.java.getDeclaredMethod("begin", LocalSocket::class.java).apply { isAccessible = true }.invoke(Wired, peer)
    private fun end() = Wired::class.java.getDeclaredMethod("end").apply { isAccessible = true }.invoke(Wired)

    /** 投屏的身份加载好了。 */
    private fun loaded() {
        identity().set(null, Identity(ByteArray(32), ByteArray(32), "test"))
        Wired.proceed()
        shadowOf(thread.looper).idle()
    }

    @Before
    fun start() {
        Prefs.init(RuntimeEnvironment.getApplication())
        Hotspot.start(RuntimeEnvironment.getApplication())
        identity().set(null, null)
        f("worker").set(null, Handler(thread.looper))
        f("stopped").setBoolean(null, false)
        f("peer").set(null, peer)
    }

    @After
    fun stop() {
        end()
        f("worker").set(null, null)
        f("peer").set(null, null)
        identity().set(null, was)
        thread.quit()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun opensOnceTheIdentityIsLoaded() {
        begin()
        assertNull("还没有身份，开不了场", f("session").get(null))
        loaded()
        val s = f("session").get(null)
        assertNotNull("补上了", s)
        Wired.proceed()
        shadowOf(thread.looper).idle()
        assertSame("只补一次", s, f("session").get(null))
    }

    @Test
    fun cancelledOrReplacedPeerCannotRestartTheSession() {
        f("stopped").setBoolean(null, true)
        begin()
        assertNull(f("owed").get(null))
        f("stopped").setBoolean(null, false)
        f("peer").set(null, LocalSocket())
        begin()
        loaded()
        assertNull(f("session").get(null))
    }

    @Test
    fun forgetsAPhoneThatLeft() {
        begin()
        end()               // 手机放开了设备
        loaded()
        assertNull(f("session").get(null))
    }
}
