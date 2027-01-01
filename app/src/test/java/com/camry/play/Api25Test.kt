package com.camry.play

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.widget.FrameLayout
import com.camry.play.ui.ArtCache
import com.camry.play.ui.CarPlayWallpaperView
import com.camry.play.ui.HeroCarView
import com.camry.play.ui.Theme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/**
 * 在车机的系统版本（Android 7.1，API 25）的框架代码上把每一屏搭一遍、点一遍。
 * 用了 API 25 没有的接口，这里会直接报错。这个版本画不出图，只走代码。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], qualifiers = "w1280dp-h720dp-land-mdpi")
class Api25Test {
    private fun open(vararg extras: Pair<String, Any>) {
        val i = Intent(Intent.ACTION_MAIN)
        for ((k, v) in extras) if (v is Int) i.putExtra(k, v) else i.putExtra(k, v as String)
        val controller = Robolectric.buildActivity(MainActivity::class.java, i).setup()
        shadowOf(Looper.getMainLooper()).idle()
        val v = controller.get().window.decorView
        v.draw(Canvas(Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)))
        controller.pause().stop().destroy()
    }

    @Test
    fun firstDrawJoinsWallpaperPrewarm() {
        val controller = Robolectric.buildActivity(android.app.Activity::class.java).setup()
        val oldSync = ArtCache.syncRender
        try {
            ArtCache.syncRender = false
            val view = CarPlayWallpaperView(controller.get())
            controller.get().setContentView(view)
            view.layout(0, 0, 320, 180)
            assertTrue(view.isAttachedToWindow)
            CarPlayWallpaperView.prewarm(Theme.c.isNight, 320, 180)
            view.draw(Canvas(Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888)))
            shadowOf(view).clearWasInvalidated()
            ArtCache.executor.submit {}.get(5, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("预热结束后应让首帧使用纯色底的壁纸重绘", shadowOf(view).wasInvalidated())
        } finally {
            ArtCache.syncRender = oldSync
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun heroCarViewRetainsCacheAcrossTabDetach() {
        val controller = Robolectric.buildActivity(android.app.Activity::class.java).setup()
        val oldSync = ArtCache.syncRender
        try {
            ArtCache.syncRender = false
            val box = FrameLayout(controller.get())
            val hero = HeroCarView(controller.get())
            // 异步绘制回调前会再布局，父容器也要保持与绘制请求相同的尺寸。
            box.addView(hero, FrameLayout.LayoutParams(320, 200))
            controller.get().setContentView(box)
            hero.layout(0, 0, 320, 200)
            assertTrue(hero.isAttachedToWindow)
            shadowOf(hero).clearWasInvalidated()
            hero.draw(Canvas(Bitmap.createBitmap(320, 200, Bitmap.Config.ARGB_8888)))
            ArtCache.executor.submit {}.get(5, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("首次异步画完应触发重绘显示车头位图", shadowOf(hero).wasInvalidated())

            // 模拟切去二级页再切回首页：cachedHomeBody 复用同一个 HeroCarView
            box.removeView(hero)
            box.addView(hero, FrameLayout.LayoutParams(320, 200))
            hero.layout(0, 0, 320, 200)
            shadowOf(hero).clearWasInvalidated()
            hero.draw(Canvas(Bitmap.createBitmap(320, 200, Bitmap.Config.ARGB_8888)))
            ArtCache.executor.submit {}.get(5, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse("切回首页应直接命中位图缓存，不应闪底色并重新异步渲染", shadowOf(hero).wasInvalidated())
        } finally {
            ArtCache.syncRender = oldSync
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun everyScreenBuildsOnApi25() {
        for (state in arrayOf("idle", "run", "fail", "ok")) open("demo" to state, "night" to 1)
        for (sheet in arrayOf("phones", "export", "quick")) open("demo" to "ok", "sheet" to sheet)
        for (page in 1..7) open("demo" to "ok", "page" to page, "logs" to "1", "key" to 1)
        for (tab in 0..2) open("demo" to "ok", "page" to 6, "tab" to tab)
    }

    @Test
    fun disconnectNeedsTwoTaps() {
        val controller = Robolectric.buildActivity(MainActivity::class.java, Intent().putExtra("demo", "ok")).setup()
        val a = controller.get()
        fun find(text: String): android.view.View? {
            val out = ArrayList<android.view.View>()
            a.window.decorView.findViewsWithText(out, text, android.view.View.FIND_VIEWS_WITH_TEXT)
            return (out.firstOrNull()?.parent as android.view.View?)
        }
        find("断开连接")!!.performClick()
        assertEquals(Session.CONNECTED, Session.state)   // 点一次只是变成「确认断开」
        find("确认断开")!!.performClick()
        assertEquals(Session.IDLE, Session.state)
        controller.pause().stop().destroy()
    }

    /** 电脑上没有原厂的属性：不猜车型。 */
    @Test
    fun unknownModelIsNotGuessed() = assertEquals("Camry", Car.model)

    @Test
    fun rebootNeedsTwoTaps() {
        val controller = Robolectric.buildActivity(MainActivity::class.java, Intent().putExtra("demo", "ok").putExtra("page", 6).putExtra("tab", 0)).setup()
        val a = controller.get()
        val main = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        fun find(text: String): android.view.View? {
            val out = ArrayList<android.view.View>()
            a.window.decorView.findViewsWithText(out, text, android.view.View.FIND_VIEWS_WITH_TEXT)
            return out.firstOrNull()?.parent as android.view.View?
        }
        find("重启车机")!!.performClick()
        assertEquals("点一次只是变成确认", null, find("正在重启车机"))
        main.idleFor(java.time.Duration.ofSeconds(4))
        assertEquals("3 秒不点就复原", null, find("确认重启"))
        find("重启车机")!!.performClick()
        find("确认重启")!!.performClick()
        // 电脑上没有原厂的 root 服务：真去重启了，所以会说没成
        val end = System.currentTimeMillis() + 5000
        while (find("车机没重启") == null && System.currentTimeMillis() < end) { main.idle(); Thread.sleep(5) }
        org.junit.Assert.assertNotNull(find("车机没重启"))
        controller.pause().stop().destroy()
    }
}
