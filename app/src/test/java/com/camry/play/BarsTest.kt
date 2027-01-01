package com.camry.play

import android.os.Binder
import android.os.Parcel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** 底栏的开关：只改我们自己那个画面的「底栏状态」，别的属性原样写回去。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25])
class BarsTest {
    /** 假的画面管理服务：记着每个画面的属性，照车机那个服务的格式收发。 */
    private class Unit {
        val views = LinkedHashMap<String, Array<Any>>()
        var tops = listOf<String>()
        val calls = ArrayList<Int>()

        fun call(code: Int, fill: ((Parcel) -> kotlin.Unit)?, read: (Parcel) -> kotlin.Unit) {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            fill?.invoke(data)
            data.setDataPosition(0)
            transact(code, data, reply)
            reply.setDataPosition(0)
            read(reply)
            data.recycle()
            reply.recycle()
        }

        fun transact(code: Int, data: Parcel, reply: Parcel) {
            calls.add(code)
            when (code) {
                30 -> reply.writeStringList(tops)
                6 -> {
                    val v = views[data.readString()]
                    reply.writeInt(if (v == null) 0 else 1)
                    if (v != null) for (x in v) if (x is String) reply.writeString(x) else reply.writeInt(x as Int)
                }
                8 -> {
                    val id = data.readString()!!
                    assertEquals(1, data.readInt())
                    views[id] = Array(Bars.SHAPE.length) { if (Bars.SHAPE[it] == 's') data.readString()!! else data.readInt() }
                }
            }
        }
    }

    // 车机上读到的我们那个画面的属性（2026-12-21）
    private fun ours(): Array<Any> = arrayOf("COM_GTMC_APP_FENGYUNYX_B819", "", PKG, "", "", -1, 0, 1, 0, "HMIMODE_NORMAL_3RD_OTHERS", 1, "", 0, 1, "0", 1, 0, -1)
    private fun other(): Array<Any> = arrayOf("MM_07_02_01", "s", "jp.pioneer.ceam.home", "a", "c", 3, 1, 1, 0, "HMIMODE_HOME", 1, "n", 1, 1, "k", 1, 1, 1)

    private val unit = Unit().apply {
        views["MM_07_02_01"] = other()
        views["COM_GTMC_APP_FENGYUNYX_B819"] = ours()
        tops = listOf("MM_07_02_01", "COM_GTMC_APP_FENGYUNYX_B819")
    }

    @Before
    fun forget() {
        Bars.mine = null
    }

    @Test
    fun togglesDuringWriteAreSerializedAndLastRequestWins() {
        val app = RuntimeEnvironment.getApplication()
        val writing = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val refreshed = LinkedBlockingQueue<Thread>()
        val binder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface("jp.pioneer.ceam.carmodeservice.ICarModeStub")
                if (code == 8) {
                    writing.countDown()
                    resume.await(3, TimeUnit.SECONDS)
                }
                reply!!.writeNoException()
                unit.transact(code, data, reply)
                if (code == 29) refreshed.add(Thread.currentThread())
                return true
            }
        }
        fun worker() = checkNotNull(refreshed.poll(3, TimeUnit.SECONDS)) { "底栏未刷新" }
        fun join(t: Thread) {
            t.join(3000)
            assertFalse("队列清空后应退出", t.isAlive)
        }
        val id = "COM_GTMC_APP_FENGYUNYX_B819"
        Bars.onServiceDisconnected(null)
        Bars.mine = id
        try {
            Bars.bottom(app, true)
            Bars.onServiceConnected(null, binder)
            join(worker())
            Bars.bottom(app, false)
            assertTrue(writing.await(3, TimeUnit.SECONDS))
            repeat(20) { Bars.bottom(app, true) } // 与尚未写完时的缓存相同，也必须排队
            resume.countDown()
            val first = worker()
            assertEquals("两次刷新应由同一线程串行完成", first, worker())
            join(first)
            assertEquals(2, unit.calls.count { it == 8 })
            assertEquals(1, unit.views.getValue(id)[Bars.AT_BOTTOM])
            Bars.bottom(app, false)
            join(worker())
            assertEquals(0, unit.views.getValue(id)[Bars.AT_BOTTOM])
        } finally {
            resume.countDown()
            Bars.onServiceDisconnected(null)
        }
    }

    @Test
    fun hidesAndShowsOnlyOurOwnScreen() {
        assertNull(Bars.set(PKG, 0, unit::call))
        // 只有底栏状态那一项变了，别的原样
        assertEquals(ours().also { it[Bars.AT_BOTTOM] = 0 }.toList(), unit.views["COM_GTMC_APP_FENGYUNYX_B819"]!!.toList())
        assertEquals(other().toList(), unit.views["MM_07_02_01"]!!.toList())
        // 找画面、读、写、让系统界面刷一次
        assertEquals(listOf(30, 6, 6, 8, 29), unit.calls)

        // 再打开：画面叫什么已经记住了，不用再找
        unit.calls.clear()
        assertNull(Bars.set(PKG, 1, unit::call))
        assertEquals(ours().toList(), unit.views["COM_GTMC_APP_FENGYUNYX_B819"]!!.toList())
        assertEquals(listOf(6, 8, 29), unit.calls)

        // 已经是要的样子：不写，只刷
        unit.calls.clear()
        assertNull(Bars.set(PKG, 1, unit::call))
        assertEquals(listOf(6, 29), unit.calls)
    }

    @Test
    fun saysWhyWhenOurScreenIsNotThere() {
        // 我们不在最上面（比如还在桌面）：什么都不改
        unit.tops = listOf("MM_07_02_01")
        assertEquals("最上面的画面里没有我们的", Bars.set(PKG, 0, unit::call))
        assertEquals(listOf(30, 6), unit.calls)
        assertEquals(ours().toList(), unit.views["COM_GTMC_APP_FENGYUNYX_B819"]!!.toList())

        // 记着的画面后来读不到了（那个服务重启过）：下次重新找
        Bars.mine = "GONE"
        assertEquals("画面的属性读不到", Bars.set(PKG, 0, unit::call))
        assertNull(Bars.mine)
    }

    private companion object {
        const val PKG = "com.gtmc.app.fengyunyx.b819"
    }
}
