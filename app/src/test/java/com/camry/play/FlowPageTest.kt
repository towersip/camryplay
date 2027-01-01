package com.camry.play

import android.app.Application
import android.os.Binder
import android.os.Parcel
import org.junit.After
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 投屏时把原厂页面表里的「爱趣听」指到我们。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], application = Application::class)
class FlowPageTest {
    /** 原厂的页面管理：只认查一条、写一条。每条后面的几项用一个数代表。 */
    private class Manager : Binder() {
        var known = true
        var page: String? = "没写过"
        var tail = 0
        val writes = ArrayList<String?>()
        val homes = HashMap<String, String?>()
        var beforeRead: (() -> Unit)? = null
        val restored = CountDownLatch(2)
        var went: String? = null

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            data.enforceInterface("jp.pioneer.ceam.carmodeservice.ICarModeStub")
            if (code == 3) {
                assertEquals(1, data.readInt())
                went = data.readString()
                assertEquals("类型和标志", listOf(1, 0), listOf(data.readInt(), data.readInt()))
                assertEquals(emptyList<String>(), data.createStringArrayList())
                assertEquals(listOf(0, 0, -1), listOf(data.readInt(), data.readByte().toInt(), data.readInt()))
                assertEquals(listOf("", ""), listOf(data.readString(), data.readString()))
                assertEquals("没有多写", 0, data.dataAvail())
                reply!!.writeNoException()
                return true
            }
            val id = data.readString()
            reply!!.writeNoException()
            if (code == 6) {
                beforeRead?.invoke()
                assertEquals(FlowPage.OURS, id)
                reply.writeInt(if (known) 1 else 0)
                if (known) for (s in listOf(FlowPage.OURS, "", "com.gtmc.app.fengyunyx.b819")) reply.writeString(s)
                if (known) reply.writeInt(77)
                return true
            }
            assertEquals(8, code)
            if (id in FlowPage.HOMES) {
                homes[id!!] = if (data.readInt() == 0) null else { data.readString(); data.readString(); data.readString() }
                if (homes[id] == null) restored.countDown()
                return true
            }
            assertEquals(FlowPage.FLOW, id)
            page = null
            if (data.readInt() != 0) {
                assertEquals(FlowPage.OURS, data.readString())
                assertEquals("", data.readString())
                page = data.readString()
                tail = data.readInt()
            }
            writes.add(page)
            return true
        }
    }

    private val manager = Manager()

    private fun set(name: String, v: Any?) = FlowPage::class.java.getDeclaredField(name).apply { isAccessible = true }.set(FlowPage, v)

    @Before
    fun connect() {
        Prefs.init(RuntimeEnvironment.getApplication())
        // 别的测试启动过整个 app 的话，它的监听还在：我们一改开关，车机线程就同时也去写表，和这里撞上
        @Suppress("UNCHECKED_CAST")
        Prefs.unlisten(FlowPage::class.java.getDeclaredField("changed").apply { isAccessible = true }.get(FlowPage) as (Pref) -> Unit)
        Prefs[Prefs.METER_NAME] = 1
        Video.front = false
        set("manager", manager)
        set("now", -1)
        set("holding", false)
        set("held", null)
    }

    @After
    fun leave() {
        connect()
        set("manager", null)
        Prefs[Prefs.METER_NAME] = Prefs.METER_NAME.def
    }

    private fun page(front: Boolean = false): String? {
        Video.front = front
        FlowPage.push()
        return manager.page
    }

    /** 「仪表音源名」开着：爱趣听那一页指向我们，不看在不在投屏。 */
    @Test
    fun pointsAtUsWhileTheSwitchIsOn() {
        Prefs[Prefs.METER_NAME] = 0
        assertNull("刚启动先擦掉上次留下的", page())
        Prefs[Prefs.METER_NAME] = 1
        assertEquals("com.gtmc.app.fengyunyx.b819", page())
        assertEquals("后面几项照抄", 77, manager.tail)
        assertEquals("我们在前面：什么都不打开", "", page(front = true))
        assertEquals("com.gtmc.app.fengyunyx.b819", page())
        Prefs[Prefs.METER_NAME] = 0
        assertNull("关掉开关，爱趣听照旧", page())
        assertEquals(5, manager.writes.size)
        page(front = true)
        assertEquals("没变就不去写", 5, manager.writes.size)
    }

    @Test
    fun opensTheStockBluetoothPage() {
        assertTrue(FlowPage.go(FlowPage.BLUETOOTH))
        assertEquals("MM_09_04_01", manager.went)
        set("manager", null)
        assertFalse("没连上不出错", FlowPage.go(FlowPage.BLUETOOTH))
    }

    /** 上电时桌面那条写空，挡好了说一声；之后还原。 */
    @Test
    fun holdsTheHomePageBack() {
        fun homes(): Set<String?> {
            FlowPage.writeHomes()
            assertEquals(FlowPage.HOMES.toSet(), manager.homes.keys)
            return manager.homes.values.toSet()
        }
        var told = 0
        assertEquals("启动时先擦掉上次留下的", setOf<String?>(null), homes())
        set("manager", null)                    // 刚上电还没连上
        FlowPage.hold { told++ }
        assertEquals(0, told)
        set("manager", manager)
        assertEquals(setOf<String?>(""), homes())
        homes()
        assertEquals("只说一次", 1, told)
        set("manager", null)
        FlowPage.release()
        set("manager", manager)
        assertEquals(setOf<String?>(null), homes())

        manager.known = false
        set("holding", true)
        set("held", { told++ })
        homes()
        assertEquals("没写成不能说挡好了", 1, told)
    }

    @Test
    fun releaseDoesNotWaitForBinderOrRunCancelledCallback() {
        val reading = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val timedOut = AtomicBoolean()
        val called = AtomicBoolean()
        manager.beforeRead = {
            reading.countDown()
            if (!resume.await(3, TimeUnit.SECONDS)) timedOut.set(true)
        }
        FlowPage.hold { called.set(true) }
        try {
            assertTrue(reading.await(3, TimeUnit.SECONDS))
            FlowPage.release()
        } finally {
            resume.countDown()
        }
        assertTrue("写入结束后应还原两条桌面记录", manager.restored.await(3, TimeUnit.SECONDS))
        assertFalse("主线程不应等 Binder 返回", timedOut.get())
        assertFalse("已取消的拦截不能再通知启动", called.get())
        assertTrue(manager.homes.values.all { it == null })
    }

    @Test
    fun triesAgainWhenOurPageIsNotThereYet() {
        manager.known = false
        page()
        assertEquals("没有我们那一条就不写", 0, manager.writes.size)
        manager.known = true
        assertEquals("com.gtmc.app.fengyunyx.b819", page())
    }

    @Test
    fun survivesWithoutTheService() {
        set("manager", null)
        page()
        set("manager", object : Binder() {})     // 接口对不上
        page()
        assertEquals(0, manager.writes.size)
    }
}
