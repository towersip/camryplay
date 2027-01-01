package com.camry.play

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.view.Surface
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 解码器建不起来时的重试。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25])
class VideoTest {
    private val surface = Surface(SurfaceTexture(0))
    private val made = AtomicInteger()
    private val make = Video.make
    private val nap = Video.nap

    @After
    fun restore() {
        Video.surface(null)
        join()
        Video.make = make
        Video.nap = nap
    }

    private fun threads() = Thread.getAllStackTraces().keys.filter { it.name == "video" }

    private fun join() = threads().forEach {
        it.join(5000)
        assertTrue("解码线程没有结束", !it.isAlive)
    }

    private fun broken(s: Surface): MediaCodec {
        made.incrementAndGet()
        throw IllegalStateException("媒体服务没起来")
    }

    /** 一直建不成：试够次数就停，界面回来再重新数。 */
    @Test
    fun givesUpAfterSomeTries() {
        Video.make = ::broken
        Video.nap = {}
        Video.surface(surface)
        join()
        assertEquals(Video.TRIES, made.get())
        Video.surface(surface)
        join()
        assertEquals(Video.TRIES * 2, made.get())
    }

    /** 等着重试时界面走了又回来，给的是同一个 Surface：老的那条线程不能接着试，不然会有两个解码器抢。 */
    @Test
    fun oldTurnStopsWhenTheSameSurfaceComesBack() {
        val waiting = CountDownLatch(1)
        val go = CountDownLatch(1)
        Video.make = ::broken
        Video.nap = {
            waiting.countDown()
            go.await(5, TimeUnit.SECONDS)
        }
        Video.surface(surface)
        assertTrue(waiting.await(5, TimeUnit.SECONDS))
        val old = threads().single()
        Video.surface(null)
        Video.surface(surface)
        go.countDown()
        old.join(5000)
        join()
        assertEquals(1 + Video.TRIES, made.get())
    }

    /** 复用同一个 Surface 对象时，等待与唤醒也要分代。 */
    @Test
    fun replacingDeferredSurfaceCancelsOnlyTheOldWait() {
        Video.make = ::broken
        Video.nap = {}
        Video.surface(surface, deferMs = 10_000L)
        val old = threads().single()
        Video.surface(surface, deferMs = 10_000L)
        old.join(2_000L)
        assertTrue("换窗口要立即取消上一代等待", !old.isAlive)
        assertEquals(0, made.get())
        Video.wake()
        join()
        assertEquals(Video.TRIES, made.get())

        // 没有首帧回调时也有超时兜底。
        Video.surface(surface, deferMs = 5L)
        join()
        assertEquals(Video.TRIES * 2, made.get())
    }

    /** 首帧完成或连接开始时立即创建解码器，窗口销毁时取消等待。 */
    @Test
    fun deferredDecoderWaitsForWakeAndCancelsCleanlyOnSurfaceDestroyed() {
        Video.make = ::broken
        Video.nap = {}
        Video.surface(surface, deferMs = 5_000L)
        Thread.sleep(60)
        assertEquals("错峰期间不应抢占式创建解码器", 0, made.get())
        Video.surface(null)
        join()
        assertEquals("未唤醒前窗口销毁不应再创建解码器", 0, made.get())

        Video.surface(surface, deferMs = 5_000L)
        Thread.sleep(60)
        assertEquals(0, made.get())
        Video.wake()
        join()
        assertEquals("唤醒后应立即按正常重试创建解码器", Video.TRIES, made.get())
    }
}
