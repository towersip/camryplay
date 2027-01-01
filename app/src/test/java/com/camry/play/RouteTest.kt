package com.camry.play

import android.content.Context
import android.media.AudioManager
import android.os.Looper
import jp.pioneer.ceam.MediaManager.MediaController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 切音源、要焦点、要麦克风的次序，对着假的先锋类库跑。用一个别的测试都不用的系统版本，[Car] 和 [Route] 是它独占的。
 * 验证不了车机上实际出不出声。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27])
class RouteTest {
    private val app = RuntimeEnvironment.getApplication()
    private val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private fun settle(what: String, until: () -> Boolean) {
        val end = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            if (until()) return
            Thread.sleep(2)
        }
        fail("等不到：$what")
    }

    /** 等车机线程把排着的事做完。 */
    private fun drain() {
        for (i in 0 until 3) {
            var done = false
            Car.onSource { done = true }
            settle("车机线程") { done }
        }
    }

    private fun turn(to: Int) {
        Car.onSource { MediaController.turn(to) }
        drain()
    }

    private fun focus() = shadowOf(audio).lastAudioFocusRequest?.let { it.streamType to it.durationHint }
    private fun dropped() = shadowOf(audio).lastAbandonedAudioFocusListener

    @Test
    fun sourceFocusAndMicrophone() {
        // 冷启动尚未绘制首页，页面管理不能抢跑，第一条音源请求也不能因为延时加载拿到 null。
        val pageState = AtomicReference<String>()
        Car.postPage { pageState.set(Car.sourceState) }
        settle("页面管理") { pageState.get() != null }
        assertEquals("?未接入", pageState.get())
        val ready = AtomicReference<Boolean>()
        Car.onSource { ready.set(it != null) }
        settle("首条音源请求") { ready.get() != null }
        assertEquals(true, ready.get())
        assertEquals("+已接上", Car.sourceState)
        val stock = "com.tencent.wecarspeech"

        // 收音机响着，来一句导航：不切音源，只要播报的焦点
        Route.update(false, true, false, false, false)
        drain()
        assertEquals(201, MediaController.source)
        assertEquals(400 to AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK, focus())
        Route.update(false, false, false, false, false)
        drain()
        val guide = dropped()
        assertTrue(guide != null)

        // 放音乐：切到爱趣听，换好了才要音乐的焦点
        Route.update(true, false, false, false, true)
        settle("切到爱趣听") { MediaController.source == 300 }
        drain()
        assertEquals(1, MediaController.switches)
        assertEquals(401 to AudioManager.AUDIOFOCUS_GAIN, focus())

        // 用户切到收音机：不抢回来；导航照样能播
        turn(201)
        Route.update(true, true, false, false, false)
        drain()
        assertEquals(201, MediaController.source)
        assertEquals(1, MediaController.switches)
        assertEquals(400, focus()!!.first)
        // 切回来：音乐的焦点重新要一次
        turn(300)
        assertEquals(401, focus()!!.first)

        // 切到蓝牙音乐，再打开我们的界面：切回来，重新要焦点，叫蓝牙断开一次。收音机不动，也不断
        var returned = 0
        Route.returned = { returned++ }
        turn(205)
        drain()
        assertEquals("界面没回来就不抢", 1, MediaController.switches)
        Route.back()
        settle("从蓝牙音乐切回来") { MediaController.source == 300 }
        drain()
        assertEquals(2, MediaController.switches)
        assertEquals(401, focus()!!.first)
        turn(201)
        Route.back()
        drain()
        assertEquals(201, MediaController.source)
        turn(300)
        assertEquals("从收音机回来不算", 1, returned)
        turn(205)
        turn(0)
        turn(300)
        assertEquals("用 MODE 键回来、中间关过一下也算", 2, returned)
        turn(205)
        turn(201)
        turn(300)
        assertEquals(2, returned)
        MediaController.switches = 1

        // 通话：已经在爱趣听，不再切；麦克风归我们，进通话模式。换音源把麦克风重置了会再要回来
        Route.update(true, true, true, true, true)
        settle("麦克风") { MediaController.mic == app.packageName }
        drain()
        assertEquals(1, MediaController.switches)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audio.mode)
        turn(300)
        assertEquals(app.packageName, MediaController.mic)

        // 挂断：都还回去，音乐的焦点留着
        Route.update(true, false, false, false, false)
        drain()
        assertEquals(stock, MediaController.mic)
        assertEquals(AudioManager.MODE_NORMAL, audio.mode)
        assertTrue(dropped() === guide)

        // 会话结束：音乐的焦点也还
        Route.update(false, false, false, false, false)
        drain()
        assertFalse(dropped() === guide)

        // 车机不让切（原车通话中）：不要音乐的焦点，麦克风等核对那一次照样要
        MediaController.accept = false
        turn(208)
        Route.update(false, true, true, true, true)
        drain()
        assertEquals("还没核对，先不要", stock, MediaController.mic)
        shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)     // 测试里的时钟要人推
        settle("核对以后要麦克风") { MediaController.mic == app.packageName }
        assertEquals(208, MediaController.source)
        Route.update(false, false, false, false, false)
        drain()
        assertEquals(stock, MediaController.mic)
    }

    @Test
    fun onlyMusicTakesTheMediaChannel() {
        assertTrue(Route.isMusic(102, "media"))
        assertTrue(Route.isMusic(102, ""))
        assertTrue(Route.isMusic(100, "media"))
        for (t in arrayOf("default", "alert", "telephony", "speechRecognition", "compatibility", "")) assertFalse(t, Route.isMusic(100, t))
        assertFalse(Route.isMusic(101, "default"))
    }

    /** 车机的输出口不收声音：等一小会儿就放弃，以后每包只试一次；又收了就接着写。 */
    @Test
    fun stalledOutputNeverBlocks() {
        val pushed = ArrayList<Int>()
        var waits = 0
        val feed = Audio.Feed({ pushed.add(it) }, { waits++ })
        // 分两次写完
        var room = 6
        val take = { at: Int -> minOf(10 - at, room).also { if (room == 6) room = 4 } }
        assertTrue(feed.push(10, 2, take))
        assertEquals(listOf(3, 2), pushed)
        assertEquals(0, waits)
        // 一直写不进去
        assertFalse(feed.push(10, 2) { 0 })
        assertEquals(40, waits)
        assertFalse(feed.push(10, 2) { 0 })
        assertEquals("已经知道不收了，不再等", 40, waits)
        // 又收了
        assertTrue(feed.push(10, 2) { 10 - it })
        assertFalse(feed.push(10, 2) { 0 })
        assertEquals(80, waits)
        // 系统报错：马上放弃
        assertFalse(feed.push(10, 2) { -3 })
        assertEquals(80, waits)
    }
}
