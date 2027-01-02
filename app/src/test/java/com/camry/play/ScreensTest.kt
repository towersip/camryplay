package com.camry.play

import android.content.Intent
import android.database.DataSetObserver
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import com.camry.play.carplay.AirPlay
import com.camry.play.carplay.Identity
import com.camry.play.carplay.Info
import com.camry.play.ui.Theme
import com.camry.play.ui.Timeline
import com.camry.play.ui.exportSheet
import com.camry.play.ui.phonesSheet
import com.camry.play.ui.zdp
import com.camry.play.ui.sizeChoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream
import java.time.Duration

/**
 * 不连车机，把每一屏按 1280×720、160 dpi 画成图片，放在 build/screens 下面给人看。
 * 同时检查连接状态机和界面能走通。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1280dp-h720dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreensTest {
    private fun shot(name: String, vararg extras: Pair<String, Any>, tap: String? = null) {
        Session.end()
        Logs.clear()
        Car.title = ""
        Car.artist = ""
        Car.album = ""
        Car.playing = false
        Car.elapsedMs = 0L
        Car.durationMs = 0L
        Car.speed = -1
        val i = Intent(Intent.ACTION_MAIN)
        for ((k, v) in extras) if (v is Int) i.putExtra(k, v) else i.putExtra(k, v as String)
        val controller = Robolectric.buildActivity(MainActivity::class.java, i).setup()
        val a = controller.get()
        shadowOf(Looper.getMainLooper()).idle()
        val v = a.window.decorView
        if (tap != null) {
            val out = ArrayList<View>()
            v.findViewsWithText(out, tap, View.FIND_VIEWS_WITH_TEXT)
            (out.first().parent as View).performClick()
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertEquals(1280, v.width)
        assertEquals(720, v.height)
        val bmp = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        v.draw(Canvas(bmp))
        val dir = File("build/screens")
        dir.mkdirs()
        FileOutputStream(File(dir, "$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        controller.pause().stop().destroy()
    }

    /** 导出页：手机没连热点时给 Wi-Fi 的码，一入网自己换成下载页的；关掉以后不再收通知。 */
    @Test
    fun exportSheetSwitchesToTheAddressOnceThePhoneJoins() {
        val up = Hotspot::class.java.getDeclaredField("up").apply { isAccessible = true }
        val chip = Hotspot.chip
        var inside = false
        Hotspot.chip = { if (it == Hotspot.OCCUPIED && inside) null else "没有" }
        try {
            up.setBoolean(null, true)
            val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
            fun shows(text: String): Boolean {
                val out = ArrayList<View>()
                a.window.decorView.findViewsWithText(out, text, View.FIND_VIEWS_WITH_TEXT)
                return out.isNotEmpty()
            }
            fun until(text: String): Boolean {
                for (k in 0 until 100) {
                    shadowOf(Looper.getMainLooper()).idle()
                    if (shows(text)) return true
                    Thread.sleep(20)
                }
                return false
            }
            a.openOverlay(::exportSheet)
            assertTrue(until("先连车机 Wi-Fi") && shows(Hotspot.ssid()))
            inside = true
            Hotspot.onChange!!.run()
            assertTrue(until("192.168.50.1:8989") && !shows("先连车机 Wi-Fi"))
            a.closeOverlay()
            assertEquals(null, Hotspot.onChange)
        } finally {
            up.setBoolean(null, false)
            Hotspot.chip = chip
        }
    }

    /** 日志页：看着「核心」时，只进「全部」的日志不让列表重画；核心有新的才重画，很长的行只排前面一段。 */
    @Test
    fun logPageRedrawsOnlyWhenItsOwnLinesChange() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        Prefs[Prefs.DEBUG] = 1
        Logs.clear()
        Logs.core("第一行")
        a.show(7)
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(Duration.ofSeconds(1))
        val list = find(a.window.decorView)!!
        var redraws = 0
        list.adapter.registerDataSetObserver(object : DataSetObserver() {
            override fun onChanged() { redraws++ }
        })
        repeat(5) {
            Logs.v { "解码参数 32 字节" }
            main.idleFor(Duration.ofSeconds(1))
        }
        assertEquals(0, redraws)
        assertEquals(1, list.adapter.count)
        repeat(5) { Logs.core("长".repeat(4000)) }
        main.idleFor(Duration.ofSeconds(1))
        assertEquals("凑在一起只重画一次", 1, redraws)
        assertEquals(6, list.adapter.count)
        val row = list.adapter.getView(5, null, list) as ViewGroup
        assertEquals(160, (row.getChildAt(2) as TextView).text.length)
        Logs.clear()
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(0, list.adapter.count)
        Prefs[Prefs.DEBUG] = 0
    }

    private fun scroller(page: Int): ScrollView {
        val a = Robolectric.buildActivity(MainActivity::class.java, Intent().putExtra("demo", "ok").putExtra("page", page)).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        fun find(v: View): ScrollView? {
            if (v is ScrollView) return v
            if (v is ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i))?.let { return it }
            return null
        }
        return find(a.window.decorView)!!
    }

    /** 整屏时首页、常用页和调试页放得下，不滚动；含实时预览与多分组卡片的设置页（显示/导航/媒体/系统）正常上下滑动，且滚动区严格裁切防遮挡顶栏。 */
    @Test
    fun pagesFitOnTheFullScreen() {
        for (p in intArrayOf(0, 1, 6)) {
            val s = scroller(p)
            assertTrue("滚动容器必须开启 clipChildren 防止遮挡顶栏", s.clipChildren && s.clipToPadding)
            assertFalse("第 $p 页", s.canScrollVertically(1))
        }
    }

    /** 矮一截（显示着顶栏）时放不下的页能滑到底，最后一行露全。 */
    @Test
    @Config(qualifiers = "w1280dp-h649dp-land-mdpi")
    fun tallPageScrollsToTheEnd() {
        // 「媒体」页音源名关着时少一行图标，放得下，不用滑
        for (p in intArrayOf(3, 5)) {
            val s = scroller(p)
            assertTrue("第 $p 页 ${s.getChildAt(0).height} / ${s.height}", s.canScrollVertically(1))
            s.scrollTo(0, 10000)
            assertFalse("第 $p 页", s.canScrollVertically(1))
            assertEquals(s.getChildAt(0).height, s.scrollY + s.height)
        }
    }

    private fun find(v: View): ListView? {
        if (v is ListView) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i))?.let { return it }
        return null
    }

    /** 时间轴：某一段再长也只占一半，别的段看得清；没有哪段过半时还是照实际比例。 */
    @Test
    fun noStageTakesMoreThanHalfOfTheTimeline() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        fun widths(vararg ms: Int): FloatArray {
            Session.end()
            Session.begin("iPhone", 0)
            var at = 0L
            for (m in ms) { at += m; Session.stageDone(at) }
            assertEquals(Session.CONNECTED, Session.state)
            val v = Timeline(a)
            Timeline::class.java.getDeclaredMethod("update").apply { isAccessible = true }.invoke(v)
            v.layout(0, 0, 912, 120)
            v.draw(Canvas(Bitmap.createBitmap(912, 120, Bitmap.Config.ARGB_8888)))
            val w = Timeline::class.java.getDeclaredField("segW").apply { isAccessible = true }.get(v) as FloatArray
            assertEquals("排满，不超出", 900f, w.sum(), 0.5f)
            for (x in w) assertTrue(w.joinToString(), x >= 119.9f && x <= 456f)
            return w.copyOf()
        }
        assertEquals("Wi-Fi 太长：正好一半", 450f, widths(3000, 2500, 30_000, 3000)[2], 0.5f)
        assertEquals("别的段也一样", 450f, widths(2800, 2500, 3000, 60_000)[3], 0.5f)
        assertEquals(450f, widths(90_000, 2700, 2900, 3200)[0], 0.5f)
        widths(100, 100, 5000, 60_000)          // 太短的段按最小宽度排，最长的就比一半再小一点
        widths(0, 0, 0, 3000)                   // 手机没走蓝牙，直接从 Wi-Fi 连上来
        val w = widths(600, 800, 1400, 1200)
        assertEquals("没有过半的，照实际比例", 1400f / 4000, w[2] / 900, 0.001f)
        Session.end()
    }

    /** 连接中：走完的段马上按这次的用时重排，不再占着上次的宽度。 */
    @Test
    fun finishedStagesTakeThisRunsWidth() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        Session.end()
        intArrayOf(2700, 1000, 900, 1100).copyInto(Session.prev)
        fun widths(): FloatArray {
            val v = Timeline(a)
            Timeline::class.java.getDeclaredMethod("update").apply { isAccessible = true }.invoke(v)
            v.layout(0, 0, 912, 120)
            v.draw(Canvas(Bitmap.createBitmap(912, 120, Bitmap.Config.ARGB_8888)))
            return (Timeline::class.java.getDeclaredField("segW").apply { isAccessible = true }.get(v) as FloatArray).copyOf()
        }
        Session.begin("iPhone", 0)
        assertEquals("蓝牙正在连：按上次的", 900f * 2700 / 5700, widths()[0], 1f)
        Session.stageDone(140)
        val w = widths()
        assertEquals("蓝牙这次只用了 0.14 秒：收到最窄", 120f, w[0], 0.5f)
        assertEquals("让出来的给后面的段", 780f * 1000 / 3000, w[1], 1f)
        Session.fail("超时", "", 15_140)
        assertEquals("失败了也一样", 120f, widths()[0], 0.5f)
        Session.end()
        Session.prev.fill(0)
    }

    /** 界面比投屏服务先好：那时定下的昼夜不能丢，不然 app 是黑的、手机一直是白的。 */
    @Test
    fun phoneGetsTheNightChosenBeforeTheServiceWasUp() {
        val service = Cast::class.java.getDeclaredField("air").apply { isAccessible = true }
        val told = AirPlay::class.java.getDeclaredField("night").apply { isAccessible = true }
        service.set(null, null)
        Prefs.init(org.robolectric.RuntimeEnvironment.getApplication())
        Prefs[Prefs.CAR_LOOK] = 2
        Robolectric.buildActivity(MainActivity::class.java).setup()
        val cfg = Info.Config("Toyota", "Camry", "Toyota", "AA:BB:CC:DD:EE:FF", 1280, 720, 200, 30, null, "Toyota")
        val air = AirPlay(cfg, Identity(ByteArray(32), ByteArray(64), "x"), Cast, Chip.mfi, { ByteArray(it) }, Cast)
        Cast.serve(air)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(true, told.get(air))
        // 之后变了照样跟着变
        Prefs[Prefs.CAR_LOOK] = 1
        assertEquals(false, told.get(air))
        // 我们自己界面的外观和它各管各的
        Prefs[Prefs.APPEARANCE] = 2
        assertEquals(false, told.get(air))
        assertTrue(Theme.c === Theme.night)
        Prefs[Prefs.APPEARANCE] = 1
        Prefs[Prefs.CAR_LOOK] = 2
        assertEquals(true, told.get(air))
        assertTrue(Theme.c === Theme.day)
        // 都是自动：一起跟车灯
        Prefs[Prefs.APPEARANCE] = 0
        Prefs[Prefs.CAR_LOOK] = 0
        for (night in booleanArrayOf(true, false)) {
            Car.night = night
            assertEquals(night, told.get(air))
            assertTrue(Theme.c === if (night) Theme.night else Theme.day)
        }
        service.set(null, null)
    }

    /** 双击上一首暂停：开着时上一首等 0.4 秒再发，下一首不等；关着和原来一样，按一下发一下。 */
    @Test
    fun pressingPreviousTwicePauses() {
        Prefs.init(org.robolectric.RuntimeEnvironment.getApplication())
        val main = shadowOf(Looper.getMainLooper())
        main.idle()
        val c = LogRing.Cursor(16)
        fun sent(): List<String> {
            Logs.core.read(c)
            return (0 until c.count).map { c.text[it]!! }.filter { it.startsWith("方向盘按了") }.map { it.substring(5, it.indexOf('，')) }
        }
        fun wait(ms: Long) = main.idleFor(Duration.ofMillis(ms))
        Logs.clear()

        Cast.mediaKey(0); Cast.mediaKey(0)
        assertEquals("关着", listOf("上一首", "上一首"), sent())

        Prefs[Prefs.DOUBLE_PAUSE] = 1
        Cast.mediaKey(0); wait(300); Cast.mediaKey(0)
        assertEquals("双击", listOf("播放暂停"), sent())
        wait(1000)
        assertEquals("双击之后不再补发", emptyList<String>(), sent())

        Cast.mediaKey(0); wait(399)
        assertEquals(emptyList<String>(), sent())
        wait(1)
        assertEquals("单击", listOf("上一首"), sent())

        Cast.mediaKey(0); wait(450); Cast.mediaKey(0); wait(450)
        assertEquals("隔得久是两次单击", listOf("上一首", "上一首"), sent())

        Cast.mediaKey(1)
        assertEquals("下一首不等", listOf("下一首"), sent())
        Cast.mediaKey(0); wait(100); Cast.mediaKey(1); wait(1000)
        assertEquals("先后不乱", listOf("上一首", "下一首"), sent())

        // 三下：前两下是双击，第三下重新算
        Cast.mediaKey(0); wait(200); Cast.mediaKey(0); wait(200); Cast.mediaKey(0); wait(1000)
        assertEquals(listOf("播放暂停", "上一首"), sent())

        Prefs[Prefs.WHEEL] = 0
        Cast.mediaKey(0)
        assertEquals("方向盘切歌关着：不等", listOf("上一首"), sent())
        Prefs[Prefs.WHEEL] = 1
        Prefs[Prefs.DOUBLE_PAUSE] = 0
    }

    /** 界面大小三档：以前选过的大小不变，只是名字变了；去掉的最小一档（0）算「小」。 */
    @Test
    fun sizeKeepsWhatWasChosen() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        assertEquals("默认是中", 1, a.sizeChoice().sel)
        for ((saved, sel) in listOf(0 to 0, 1 to 0, 2 to 1, 3 to 2)) {
            Prefs[Prefs.UI_SIZE] = saved
            assertEquals(sel, a.sizeChoice().sel)
        }
        val s = a.sizeChoice()
        assertEquals(3, s.childCount)
        s.getChildAt(1).performClick()
        assertEquals(2, Prefs[Prefs.UI_SIZE])
    }

    /** 界面在前面时连上了就进投屏，不靠第一帧来叫；界面起来以前就连上的，一起来也进投屏；断开了回到应用。 */
    @Test
    fun connectingKeepsTheSameStageAndShortcutViews() {
        Session.end()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a = controller.get()
        val main = shadowOf(Looper.getMainLooper())
        main.idle()
        fun label(text: String): View {
            val hits = ArrayList<View>()
            a.window.decorView.findViewsWithText(hits, text, View.FIND_VIEWS_WITH_TEXT)
            return hits.first { it is TextView && it.text.toString() == text }
        }
        val updates = ArrayList<Int>()
        val listener = Runnable { updates.add(Session.stage) }
        try {
            val shortcut = label("导航 HUD")
            Session.begin("test", 100)
            val button = label("取消连接")
            val stage = label("蓝牙")
            Session.listen(listener)
            Session.found("test", 110)
            Session.reach(2, 300)
            assertEquals(listOf(3), updates)
            assertEquals(listOf(200, 0, 0, 0), Session.ms.toList())
            assertTrue(shortcut === label("导航 HUD"))
            assertTrue(stage === label("蓝牙"))
            assertTrue(button === label("取消连接"))
            Session.reach(3, 400)
            main.idle()
            a.hideProjection()
            main.idle()
            assertTrue(label("进入投屏").isShown)
        } finally {
            Session.unlisten(listener)
            Session.end()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun aConnectedSessionShowsTheProjection() {
        fun active(a: MainActivity) = MainActivity::class.java.getDeclaredField("projection").apply { isAccessible = true }.get(a)
            .let { it.javaClass.getMethod("getActive").invoke(it) as Boolean }
        Session.end()
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        assertFalse(active(a))
        Session.begin("vivo", 0)
        assertFalse("还在连", active(a))
        Session.reach(Session.STAGES - 1, 1000)
        assertTrue("连上了", active(a))
        val b = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        assertTrue("起来以前就连上了", active(b))
        val shell = MainActivity::class.java.getDeclaredField("shell").apply { isAccessible = true }
        assertTrue("已连接时不应先创建隐藏的首页", shell.get(b) == null)
        Session.end()
        assertFalse(active(a))
        assertFalse(active(b))
        assertTrue("断开后必须补建首页", (shell.get(b) as View).visibility == View.VISIBLE)
        val headWrap = MainActivity::class.java.getDeclaredField("headWrap").apply { isAccessible = true }
        assertTrue("停在首页时不应提前创建隐藏的二级页顶栏", headWrap.get(b) == null)
        b.show(3)
        assertTrue("切到二级页后才按需创建顶栏", (headWrap.get(b) as View).visibility == View.VISIBLE)
        b.show(0)
        assertTrue("回到首页后顶栏隐藏", (headWrap.get(b) as View).visibility == View.GONE)
    }

    /** 显示着顶栏（车机上 71 像素）时，常用设置页最后一行仍整行看得见。 */
    @Test
    fun longPagesFitUnderTheTopBar() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        MainActivity::class.java.getDeclaredField("topBar").apply { isAccessible = true }.setInt(a, 71)
        Prefs[Prefs.TOP_BAR] = 1
        val page = MainActivity::class.java.getDeclaredField("content").apply { isAccessible = true }.get(a) as ViewGroup
        a.show(1)
        shadowOf(Looper.getMainLooper()).idle()
        val sv = page.getChildAt(0) as ScrollView
        val padWrap = sv.getChildAt(0) as ViewGroup
        val rows = padWrap.getChildAt(0) as ViewGroup
        val last = rows.getChildAt(rows.childCount - 1)
        assertEquals(720 - 71 - MainActivity.HEAD_H - 1, page.height)
        assertEquals("常用页最后一行没被压扁", 84, last.height)
        assertTrue("常用页最后一行到 ${padWrap.paddingTop + last.bottom}，只有 ${page.height}", padWrap.paddingTop + last.bottom <= page.height)
        val gridWrap = MainActivity::class.java.getDeclaredField("gridWrap").apply { isAccessible = true }.get(a) as View
        val sideCol = gridWrap.parent as View
        assertTrue("显示顶栏时左下分屏键仍保留充足下边距，实际 ${sideCol.height - gridWrap.bottom}px", sideCol.height - gridWrap.bottom >= 18)
        Prefs[Prefs.TOP_BAR] = 0
    }

    /** 切换「界面大小」（小 / 中 / 大）即时缩放本应用界面，且三档下首页/常用/调试页与顶栏均无溢出裁切。 */
    @Test
    fun uiSizeScalesAppUiImmediatelyAndFitsAllModes() {
        val main = shadowOf(Looper.getMainLooper())
        val controller = Robolectric.buildActivity(
            MainActivity::class.java,
            Intent(Intent.ACTION_MAIN).putExtra("demo", "ok").putExtra("page", 3).putExtra("key", 1),
        ).setup()
        val a = controller.get()
        main.idle()
        val titleField = MainActivity::class.java.getDeclaredField("title").apply { isAccessible = true }
        val subField = MainActivity::class.java.getDeclaredField("subtitle").apply { isAccessible = true }
        val sizes = FloatArray(3)
        try {
            for (sz in 1..3) {
                Prefs[Prefs.UI_SIZE] = sz
                main.idle()
                a.show(3)
                main.idle()
                val tv = titleField.get(a) as TextView
                val sv = subField.get(a) as TextView
                sizes[sz - 1] = tv.textSize
                val titleCol = tv.parent as View
                val head = titleCol.parent as View
                assertTrue(
                    "界面大小 $sz 顶栏文字高度 ${titleCol.height} 超过可用高度 ${head.height - head.paddingTop - head.paddingBottom}",
                    titleCol.height <= head.height - head.paddingTop - head.paddingBottom,
                )
                assertTrue("副标题字号应同步缩放", sv.textSize > 0f)
                for (p in intArrayOf(0, 1, 6)) {
                    a.show(p)
                    main.idle()
                    fun findScroll(v: View): ScrollView? {
                        if (v is ScrollView) return v
                        if (v is ViewGroup) for (i in 0 until v.childCount) findScroll(v.getChildAt(i))?.let { return it }
                        return null
                    }
                    val s = findScroll(a.window.decorView)!!
                    assertFalse("界面大小 $sz 第 $p 页不应溢出滚动", s.canScrollVertically(1))
                }
            }
            assertTrue("中号字号应大于小号: ${sizes.joinToString()}", sizes[1] > sizes[0])
            assertTrue("大号字号应大于中号: ${sizes.joinToString()}", sizes[2] > sizes[1])
        } finally {
            Prefs[Prefs.UI_SIZE] = 2
            controller.pause().stop().destroy()
            Session.end()
        }
    }

    @Test
    fun largePhoneListScrollsWithoutClippingActionsUnderTopBar() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a = controller.get()
        val main = shadowOf(Looper.getMainLooper())
        val phones = Link.phones.toList()
        val size = Prefs[Prefs.UI_SIZE]
        val bar = Prefs[Prefs.TOP_BAR]
        try {
            MainActivity::class.java.getDeclaredField("topBar").apply { isAccessible = true }.setInt(a, 71)
            Prefs[Prefs.TOP_BAR] = 1
            Prefs[Prefs.UI_SIZE] = 3
            Link.phones.clear()
            for (i in 1..5) Link.phones.add(Phone("手机 $i", "addr$i", 0))
            a.openOverlay(::phonesSheet)
            main.idle()
            val overlay = MainActivity::class.java.getDeclaredField("overlay").apply { isAccessible = true }.get(a) as ViewGroup
            val body = overlay.getChildAt(0) as ViewGroup
            val foot = body.getChildAt(body.childCount - 1) as ViewGroup
            val list = body.getChildAt(1) as ScrollView
            assertTrue(list.canScrollVertically(1))
            val y = foot.top
            list.scrollTo(0, list.getChildAt(0).height)
            main.idle()
            assertTrue(list.scrollY > 0)
            assertFalse(list.canScrollVertically(1))
            assertEquals(y, foot.top)
            for (button in listOf(foot.getChildAt(0), foot.getChildAt(foot.childCount - 1))) {
                val visible = android.graphics.Rect()
                assertTrue(button.getGlobalVisibleRect(visible))
                assertEquals(a.zdp(64), visible.height())
            }
        } finally {
            a.closeOverlay()
            Link.phones.clear()
            Link.phones.addAll(phones)
            Prefs[Prefs.TOP_BAR] = bar
            Prefs[Prefs.UI_SIZE] = size
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun drawEveryScreen() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        Prefs.init(app)
        Prefs[Prefs.UI_SIZE] = 2
        // 文档中的二维码和设备 ID 一律用测试数据。
        app.getSharedPreferences("settings", 0).edit()
            .putString("ssid", "Toyota-1234").putString("passphrase", "example-only-123").apply()
        app.getSharedPreferences("camryplay_update_v1", 0).edit().putString("client_id", "DEMO000001").apply()
        for (night in 0..1) {
            val t = if (night == 0) "day" else "night"
            shot("connect-idle-$t", "demo" to "idle", "night" to night)
            shot("connect-run-$t", "demo" to "run", "night" to night)
            shot("connect-fail-$t", "demo" to "fail", "night" to night)
            shot("connect-ok-$t", "demo" to "ok", "night" to night, "key" to 1, "page" to 0)
            shot("phones-$t", "demo" to "ok", "night" to night, "sheet" to "phones")
            for (d in listOf("idle", "run", "fail", "ok")) shot("usb-$d-$t", "demo" to "usb-$d", "night" to night)
            shot("usb-phones-$t", "demo" to "usb-ok", "night" to night, "sheet" to "phones")
            for (p in 1..5) shot("settings$p-$t", "demo" to "ok", "night" to night, "page" to p, "key" to 1)
            shot("update-$t", "demo" to "ok", "night" to night, "page" to 5, "sheet" to "update")
            Prefs[Prefs.DEBUG] = 1
            for (tab in 0..2) shot("debug$tab-$t", "demo" to "ok", "night" to night, "tab" to tab, "page" to 6, "key" to 1)
            shot("debug-reboot-$t", "demo" to "ok", "night" to night, "tab" to 0, "page" to 6, tap = "重启车机")
            shot("logs-$t", "demo" to "ok", "night" to night, "page" to 7, "logs" to "1")
            val up = Hotspot::class.java.getDeclaredField("up").apply { isAccessible = true }
            val chip = Hotspot.chip
            val wasUp = Hotspot.up
            try {
                up.setBoolean(null, true)
                Share.start(app, java.net.InetAddress.getLoopbackAddress(), 0)
                Hotspot.chip = { "未接入" }
                shot("export-wifi-$t", "demo" to "idle", "night" to night, "page" to 7, "sheet" to "export")
                Hotspot.chip = { null }
                shot("export-$t", "demo" to "ok", "night" to night, "page" to 7, "logs" to "1", "sheet" to "export")
            } finally {
                Share.stop()
                up.setBoolean(null, wasUp)
                Hotspot.chip = chip
            }
            Prefs[Prefs.DEBUG] = 0
            shot("logs-off-$t", "demo" to "ok", "night" to night, "page" to 7)
            shot("quick-$t", "demo" to "ok", "night" to night, "sheet" to "quick")
        }
    }

    @Test
    fun sessionRemembersThePreviousRun() {
        Prefs.init(org.robolectric.RuntimeEnvironment.getApplication())
        Session.end()
        Session.prev.fill(0)
        Session.begin("iPhone", 1000)
        assertEquals(Session.CONNECTING, Session.state)
        Session.stageDone(1600)
        Session.stageDone(1800)
        assertEquals(2, Session.stage)
        Session.stageDone(3400)
        Session.stageDone(4300)
        assertEquals(Session.CONNECTED, Session.state)
        assertEquals(3300, Session.total(Session.ms))
        assertEquals(0, Session.total(Session.prev))
        // 一连上就存了下来：投着屏 app 就没了，下次打开也有
        val saved = IntArray(4)
        Prefs.loadTimes(saved)
        assertTrue(saved.contentEquals(intArrayOf(600, 200, 1600, 900)))
        // 断开后，这一次就成了「上次」
        Session.end()
        assertEquals(Session.IDLE, Session.state)
        assertTrue(Session.prev.contentEquals(intArrayOf(600, 200, 1600, 900)))
        // 失败的连接不算「上次」
        Session.begin("iPhone", 0)
        Session.stageDone(500)
        Session.fail("超时", "", 15500)
        assertEquals(Session.FAILED, Session.state)
        assertEquals(15000, Session.waited)
        Session.end()
        assertTrue(Session.prev.contentEquals(intArrayOf(600, 200, 1600, 900)))
    }

    /** 有线和无线各记各的上次用时，重启后也是；最后一次走的哪种也记得。 */
    @Test
    fun wiredTimesAreKeptApart() {
        Prefs.init(org.robolectric.RuntimeEnvironment.getApplication())
        fun run(wired: Boolean, step: Int) {
            Session.begin("iPhone", 0, wired)
            for (i in 1..Session.STAGES) Session.stageDone(i * step.toLong())
            Session.end()
        }
        run(false, 700)
        run(true, 1000)
        assertTrue(Session.wired)
        assertEquals(4000, Session.total(Session.prev))
        Session.load()
        assertTrue("最后一次是有线", Session.wired)
        assertEquals(4000, Session.total(Session.prev))
        Session.begin("iPhone", 0)
        assertEquals("无线只跟无线比", 2800, Session.total(Session.prev))
        Session.end()
    }

    /** 换成有线时，让开的那次无线晚一点才断干净：不能把正在连的有线说成失败。 */
    @Test
    fun theWirelessThatGaveWayDoesNotFailTheWired() {
        Robolectric.buildActivity(MainActivity::class.java).setup()
        val main = shadowOf(Looper.getMainLooper())
        Session.begin("iPhone", 0, true)
        Cast.onSessionEnd("换成有线")
        main.idle()
        assertEquals(Session.CONNECTING, Session.state)
        Session.reach(2, 3000)
        Cast.onSessionEnd("手机断开了连接")
        main.idle()
        assertEquals("自己的断了才算失败", Session.FAILED, Session.state)
        Session.begin("iPhone", 0)
        Session.end()
    }

    /** 切换手机或新连接刚启动时，上一场投屏的结束回调不能把新连接误标为失败。 */
    @Test
    fun switchPhoneAndEarlyStageReconnectAreNotFailedByStaleSessionEnd() {
        Robolectric.buildActivity(MainActivity::class.java).setup()
        val main = shadowOf(Looper.getMainLooper())
        Session.begin("小苹果的iPhone", 0)
        Cast.onSessionEnd("切换手机")
        main.idle()
        assertEquals("切换手机的旧会话结束不能打断新手机连接", Session.CONNECTING, Session.state)

        // 即使旧会话因为网络异常在蓝牙阶段（stage < 2）晚一步触发 onSessionEnd，也不能把新手机标成失败
        Cast.onSessionEnd("手机断开了连接")
        main.idle()
        assertEquals("蓝牙阶段（stage < 2）的新连接不受旧会话结束影响", Session.CONNECTING, Session.state)

        // 进入投屏建流阶段（stage == 3）后，若投屏真的断开则正常报失败
        Session.reach(2, 1000)
        Cast.onSessionEnd("手机断开了连接")
        main.idle()
        assertEquals(Session.FAILED, Session.state)
        Session.end()
    }

    /** 有线时左下角和无线一样只写手机名，一般长度的放得下，不截断。 */
    @Test
    fun theWiredPhoneNameFitsInTheSideBar() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        Session.begin("Somebody的iPhone", 0, true)
        for (i in 1..Session.STAGES) Session.stageDone(i * 700L)
        a.hideProjection()      // 连上会自己进投屏，这里看的是回到应用以后的左下角
        shadowOf(Looper.getMainLooper()).idle()
        val out = ArrayList<View>()
        a.window.decorView.findViewsWithText(out, "Somebody的iPhone", View.FIND_VIEWS_WITH_TEXT)
        val side = out.map { it as TextView }.single { it.text.toString() == "Somebody的iPhone" }
        assertEquals(0, side.layout.getEllipsisCount(0))
        Session.end()
    }

    /** 口子过流后没电：接手机的样子时把电打开，切成 adb 时不碰，有电时不碰。 */
    @Test
    fun aDeadPortGetsItsPowerBack() {
        val ran = ArrayList<String>()
        fun port(sel: String, vbus: String) = Wired.repower({ if ("gpio34" in it) sel else vbus }, { ran.add(it); null })
        assertFalse("有电", port("0", "1"))
        assertFalse("切成 adb 了，电脑在供电", port("1", "0"))
        assertFalse("读不到", port("无", "无"))
        assertTrue(ran.isEmpty())
        assertTrue(port("0", "0"))
        assertEquals(1, ran.size)
        assertTrue("命令里再确认一遍不是 adb", "gpio34" in ran[0] && ran[0].endsWith("echo 1 > /sys/class/gpio/gpio111/value"))
        assertFalse("没开成", Wired.repower({ "0" }, { "命令没有成功" }))
    }

    /** 名字从投屏那边来，只在有线时用。没插 iPhone 时点重试不走有线。 */
    @Test
    fun wiredLearnsThePhoneNameAndRetryNeedsACable() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val main = shadowOf(Looper.getMainLooper())
        // 实际握手先创建 iAP 会话，SETUP 才送来名字。换会话后旧消息必须失效。
        val iap = Cast::class.java.getDeclaredField("iap").apply { isAccessible = true }
        val previous = iap.get(null)
        try {
            Session.begin("iPhone", 0, true)
            iap.set(null, android.os.Handler(Looper.getMainLooper()))
            Cast.onPhone("上一台")
            iap.set(null, android.os.Handler(Looper.getMainLooper()))
            main.idle()
            assertEquals("iPhone", Session.phone)
            Cast.onPhone("我的手机")
            main.idle()
            assertEquals("我的手机", Session.phone)
            Session.begin("iPhone", 0)
            Cast.onPhone("我的手机")
            main.idle()
            assertEquals("iPhone", Session.phone)
        } finally {
            iap.set(null, previous)
            Session.end()
        }
        assertFalse(Wired.retry(a.applicationContext))
    }

    /** 插上线时无线入口刚发出去：先等手机来不来，来了就只充电；用户取消了就不等。 */
    @Test
    fun theCableWaitsForThePhoneThatWasJustInvited() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val main = shadowOf(Looper.getMainLooper())
        val offered = Bluetooth::class.java.getDeclaredField("offered").apply { isAccessible = true }
        fun wait(ms: Long) = main.idleFor(java.time.Duration.ofMillis(ms))
        fun plug() = Wired::class.java.getDeclaredMethod("plugged", android.content.Context::class.java).apply { isAccessible = true }.invoke(Wired, a.applicationContext)
        try {
            Session.begin("iPhone", 0)
            offered.setLong(null, android.os.SystemClock.uptimeMillis())
            wait(1000)
            plug()
            assertTrue("先等着", Wired.busy)
            assertFalse(Wired.running)
            wait(1900)
            assertTrue("从发出去那时起等满 3 秒", Wired.busy)
            wait(200)
            assertFalse("等完了；这里没有真手机，不会接着开始", Wired.busy)

            offered.setLong(null, android.os.SystemClock.uptimeMillis())
            plug()
            assertTrue(Wired.busy)
            Wired.stop()
            assertFalse("用户取消了", Wired.busy)

            Session.reach(2, 1000)
            plug()
            assertFalse("手机已经从无线来了，只充电", Wired.busy)
        } finally {
            Wired.stop()
            offered.setLong(null, 0)
            Session.end()
        }
    }

    /** 端到端功能回归：验证程序坞、昼夜切换、首页快捷入口、媒体控制、二次确认断开、各设置项、弹窗与返回键全部正常。 */
    @Test
    fun allInteractiveFlowsWorkEndToEnd() {
        val main = shadowOf(Looper.getMainLooper())
        Prefs.init(org.robolectric.RuntimeEnvironment.getApplication())
        // Demo 的 night 参数会改为跟随车灯，延迟到达的模拟车灯状态会覆盖初始黑夜。
        Prefs[Prefs.APPEARANCE] = 2
        Prefs[Prefs.METER_NAME] = 0
        Prefs[Prefs.DEBUG] = 1
        Logs.clear()

        val controller = Robolectric.buildActivity(
            MainActivity::class.java,
            Intent(Intent.ACTION_MAIN)
                .putExtra("demo", "ok")
                .putExtra("page", 0)
                .putExtra("key", 1),
        ).setup()
        val a = controller.get()
        main.idle()

        fun findExact(text: String): List<View> {
            val out = ArrayList<View>()
            a.window.decorView.findViewsWithText(out, text, View.FIND_VIEWS_WITH_TEXT)
            return out.filter { it is TextView && it.text.toString() == text }
        }

        fun clickClickableAncestor(v: View) {
            var cur: View? = v
            while (cur != null && !cur.isClickable) cur = cur.parent as? View
            assertTrue("找不到可点击父容器", cur != null && cur.performClick())
            main.idle()
        }

        fun hasOverlay(): Boolean =
            MainActivity::class.java.getDeclaredField("overlay").apply { isAccessible = true }.get(a) != null

        fun isProjectionActive(): Boolean =
            MainActivity::class.java.getDeclaredField("projection").apply { isAccessible = true }.get(a)
                .let { it.javaClass.getMethod("getActive").invoke(it) as Boolean }

        fun findByDesc(desc: String): View {
            fun walk(v: View): View? {
                if (v.contentDescription?.toString() == desc) return v
                if (v is ViewGroup) {
                    for (idx in 0 until v.childCount) walk(v.getChildAt(idx))?.let { return it }
                }
                return null
            }
            return walk(a.window.decorView) ?: throw AssertionError("找不到 contentDescription=$desc 的控件")
        }

        // 1) 左侧纯图标 Dock 6 枚大号入口逐一点击切换，验证无文字标签、图标放大、底栏按键有充足下边距，并检查二级页顶栏留白
        val dockItemsField = MainActivity::class.java.getDeclaredField("dockItems").apply { isAccessible = true }
        val gridWrapField = MainActivity::class.java.getDeclaredField("gridWrap").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val dockItems = dockItemsField.get(a) as Array<ViewGroup?>
        for ((idx, item) in dockItems.withIndex()) {
            assertTrue("Dock 第 $idx 项应已创建", item != null)
            for (cIdx in 0 until item!!.childCount) {
                assertFalse("Dock 菜单应为纯图标，不应包含文字标签", item.getChildAt(cIdx) is TextView)
            }
            val badge = (0 until item.childCount).map { item.getChildAt(it) }
                .first { it is com.camry.play.ui.SquircleBadge }
            assertTrue("Dock 图标应放大到 >= 56px，实际 ${badge.width}×${badge.height}", badge.width >= 56 && badge.height >= 56)
        }
        val gridWrap = gridWrapField.get(a) as View
        val sideCol = gridWrap.parent as View
        assertTrue("左下分屏键应放大到 >= 60px，实际 ${gridWrap.width}×${gridWrap.height}", gridWrap.width >= 60 && gridWrap.height >= 60)
        assertTrue(
            "左下分屏键必须留有充足下边距（>= 18px），实际 ${sideCol.height - gridWrap.bottom}px",
            sideCol.height - gridWrap.bottom >= 18,
        )

        val dockTargets = listOf("导航" to 3, "媒体" to 4, "显示" to 2, "设置" to 5, "诊断" to 7, "首页" to 0)
        val titleField = MainActivity::class.java.getDeclaredField("title").apply { isAccessible = true }
        val subField = MainActivity::class.java.getDeclaredField("subtitle").apply { isAccessible = true }
        for ((label, expectedPage) in dockTargets) {
            clickClickableAncestor(findByDesc(label))
            assertEquals("点击 Dock[$label]", expectedPage, a.page)
            if (expectedPage != 0) {
                val tv = titleField.get(a) as TextView
                val sv = subField.get(a) as TextView
                assertTrue("主标题必须保留 CJK 字体留白", tv.includeFontPadding)
                assertTrue("副标题必须保留 CJK 字体留白", sv.includeFontPadding)
                val titleCol = tv.parent as View
                val head = titleCol.parent as View
                assertTrue(
                    "第 $expectedPage 页顶栏文字高度 ${titleCol.height} 超过可用高度 ${head.height - head.paddingTop - head.paddingBottom}",
                    titleCol.height <= head.height - head.paddingTop - head.paddingBottom,
                )
            }
        }
        // 在二级页点击左下分屏键应返回首页
        a.show(5)
        main.idle()
        clickClickableAncestor(findByDesc("分屏与投屏"))
        assertEquals("二级页点左下分屏键回到首页", 0, a.page)

        // 2) 首页快捷入口 + 返回首页（左下分屏键与返回键）
        clickClickableAncestor(findExact("导航 HUD").first())
        assertEquals(3, a.page)
        val lead0Before = Prefs[Prefs.LEAD[0]]
        clickClickableAncestor(findExact("+").first())
        assertEquals("分车速提前距离 +50m", (lead0Before + 50).coerceIn(50, 2000), Prefs[Prefs.LEAD[0]])
        clickClickableAncestor(findExact("−").first())
        assertEquals("分车速提前距离 -50m", lead0Before, Prefs[Prefs.LEAD[0]])
        @Suppress("DEPRECATION")
        a.onBackPressed()
        main.idle()
        assertEquals("按返回键回到首页", 0, a.page)

        // 3) 媒体页：切换「仪表音源名改为 CarPlay」动态显示/隐藏「仪表图标」（GONE 视图不会出现在 findViewsWithText）
        a.show(4)
        main.idle()
        assertTrue("默认隐藏仪表图标", findExact("仪表图标").isEmpty())
        clickClickableAncestor(findExact("仪表音源名改为 CarPlay").first())
        assertEquals(1, Prefs[Prefs.METER_NAME])
        assertTrue("开启后显示仪表图标", findExact("仪表图标").isNotEmpty())
        clickClickableAncestor(findExact("仪表音源名改为 CarPlay").first())
        assertEquals(0, Prefs[Prefs.METER_NAME])
        assertTrue("关闭后重新隐藏仪表图标", findExact("仪表图标").isEmpty())

        // 4) 系统设置页 -> 软件更新弹窗 -> 更新源弹窗 -> 手机传包弹窗 -> 关闭
        a.show(5)
        main.idle()
        clickClickableAncestor(findExact("检查更新").first())
        assertTrue("打开软件更新弹窗", hasOverlay())
        clickClickableAncestor(findExact("更新源").first())
        assertTrue("打开更新源弹窗", hasOverlay() && findExact("配置更新源").isNotEmpty())
        clickClickableAncestor(findExact("返回").first())
        assertTrue("返回软件更新弹窗", hasOverlay() && findExact("更新通道").isNotEmpty())
        clickClickableAncestor(findExact("手机传包").first())
        assertTrue(
            "打开手机传包弹窗并启动传包服务",
            hasOverlay() && com.camry.play.update.UpdateUploadServer.running && findExact("返回").isNotEmpty(),
        )
        clickClickableAncestor(findExact("关闭").first())
        assertFalse("关闭弹窗", hasOverlay())
        assertFalse("关闭传包弹窗后停止服务", com.camry.play.update.UpdateUploadServer.running)

        // 5) 日志页 -> 硬件自检（正式版随调试模式显隐）-> 3 个标签页 -> 返回日志页
        a.show(7)
        main.idle()
        Prefs[Prefs.DEBUG] = 0
        main.idle()
        assertEquals("关闭调试模式时仅调试构建保留硬件自检入口", BuildConfig.DEBUG_PAGE, findExact("硬件自检").isNotEmpty())
        Prefs[Prefs.DEBUG] = 1
        main.idle()
        assertTrue("开启调试模式后无论正式版/调试版均显示硬件自检入口", findExact("硬件自检").isNotEmpty())
        clickClickableAncestor(findExact("硬件自检").first())
        assertEquals(6, a.page)
        clickClickableAncestor(findExact("导航 → HUD").first())
        assertEquals(1, a.debugTab)
        clickClickableAncestor(findExact("音乐 → 仪表").first())
        assertEquals(2, a.debugTab)
        clickClickableAncestor(findExact("车机状态").first())
        assertEquals(0, a.debugTab)
        clickClickableAncestor(findExact("日志").first())
        assertEquals(7, a.page)

        // 6) 首页：切换手机弹窗 + 昼夜切换 + 断开连接二次确认 + 进入投屏
        a.show(0)
        main.idle()
        clickClickableAncestor(findExact("切换手机").first())
        assertTrue("打开切换手机弹窗", hasOverlay())
        clickClickableAncestor(findExact("完成").first())
        assertFalse("关闭切换手机弹窗", hasOverlay())

        assertTrue("初始黑夜，外观=${Prefs[Prefs.APPEARANCE]}，车灯=${Car.night}", Theme.c === Theme.night)
        Prefs[Prefs.APPEARANCE] = 1
        main.idle()
        assertTrue("切到白天", Theme.c === Theme.day)
        Prefs[Prefs.APPEARANCE] = 2
        main.idle()
        assertTrue("切回黑夜", Theme.c === Theme.night)

        // 断开连接二次确认：点第一次只进入确认态不立即断开，3 秒超时后自动复原
        clickClickableAncestor(findExact("断开连接").first())
        assertTrue("首次点击变成确认断开", findExact("确认断开").isNotEmpty())
        assertEquals("未二次确认前保持连接", Session.CONNECTED, Session.state)
        main.idleFor(Duration.ofSeconds(4))
        assertTrue("超时自动复原为断开连接", findExact("断开连接").isNotEmpty())

        // 点击进入投屏 -> 激活投屏画面 -> 三指快捷面板打开并关闭
        clickClickableAncestor(findExact("进入投屏").first())
        assertTrue("点击进入投屏生效", isProjectionActive())
        a.openOverlay { com.camry.play.ui.quickSheet(it) }
        main.idle()
        assertTrue("打开快捷面板", hasOverlay())
        @Suppress("DEPRECATION")
        a.onBackPressed()
        main.idle()
        assertFalse("返回键关闭快捷面板", hasOverlay())

        controller.pause().stop().destroy()
        Session.end()
        Prefs[Prefs.DEBUG] = 0
        Prefs[Prefs.APPEARANCE] = 0
    }
}
