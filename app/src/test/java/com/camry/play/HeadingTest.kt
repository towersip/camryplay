package com.camry.play

import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import jp.pioneer.ceam.MeterService.MeterServiceController
import jp.pioneer.ceam.handler.GpsChipsController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** 仪表指南针：从定位得出方向，以及只在导航期间收 GPS、发给仪表。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25])
class HeadingTest {
    private fun at(sec: Int, lat: Double = 23.0, lon: Double = 113.0, bearing: Float? = null, gpsKmh: Float? = null) = Location("gps").apply {
        latitude = lat
        longitude = lon
        accuracy = 5f
        time = sec * 1000L
        elapsedRealtimeNanos = sec * 1_000_000_000L
        if (bearing != null) this.bearing = bearing
        if (gpsKmh != null) this.speed = gpsKmh / 3.6f
    }

    @Test
    fun usesTheBearingOnlyWhileMoving() {
        val h = Heading()
        assertFalse("停着时的方向不可信", h.fix(at(1, bearing = 200f), 0))
        assertEquals(-1f, h.dir)
        assertTrue(h.fix(at(2, bearing = 90f), 40))
        assertEquals(90f, h.dir)
        assertFalse("还在同一格", h.fix(at(3, bearing = 93f), 40))
        assertTrue(h.fix(at(4, bearing = 100f), 40))
        assertFalse(h.fix(at(5, bearing = 0f), 0))
        assertEquals("停下保持原来的", 100f, h.dir)
        // 正北两边是同一格
        assertTrue(h.fix(at(6, bearing = 358f), 40))
        assertFalse(h.fix(at(7, bearing = 2f), 40))
        h.reset()
        assertEquals(-1f, h.dir)
        assertTrue(h.fix(at(8, bearing = 2f), 40))
    }

    @Test
    fun worksItOutFromTwoPlaces() {
        val h = Heading()
        assertFalse(h.fix(at(1), 20))
        assertFalse("才挪了一米多", h.fix(at(2, lon = 112.99999), 20))
        assertTrue(h.fix(at(3, lon = 112.9999), 20))
        assertEquals("往西", 270f, h.dir, 1f)
        // 隔太久的不拿来算
        assertFalse(h.fix(at(30, lat = 23.01, lon = 112.9999), 20))
        assertTrue(h.fix(at(31, lat = 23.0101, lon = 112.9999), 20))
        assertEquals("往北", 0f, h.dir, 1f)
    }

    @Test
    fun gyroFillsInBetweenFixes() {
        val h = Heading()
        assertFalse("还不知道方向，没法累加", h.gyro(20f, 100, 40))
        assertTrue(h.fix(at(1, bearing = 0f), 40))
        // 每秒往右转 20 度，转 90 度：一格一格走，不跳格
        var moves = 0
        for (i in 1..45) {
            val was = h.dir
            if (h.gyro(20f, 100, 40)) moves++
            assertTrue(h.dir - was < 11.25f)
            // 定位慢半拍，不能把指针拉回去
            if (i % 10 == 0) assertFalse(h.fix(at(1 + i / 10, bearing = i * 2f - 20f), 40))
        }
        assertEquals(8, moves)
        assertEquals(90f, h.dir, 0.1f)
        // 走直了：头一次定位还可能是转弯时的，不用；接着的才拿来校正
        assertFalse(h.fix(at(6, bearing = 70f), 40))
        assertFalse(h.fix(at(7, bearing = 70f), 40))
        assertEquals(90f, h.dir, 0.1f)
        assertFalse(h.fix(at(8, bearing = 93f), 40))
        assertEquals(93f, h.dir, 0.1f)
        // 停着不累加；往左转过正北
        assertFalse(h.gyro(-20f, 100, 0))
        assertEquals(93f, h.dir, 0.1f)
        for (i in 1..50) h.gyro(-20f, 100, 10)
        assertEquals(453f - 100f * h.scale, h.dir, 0.1f)
        h.reset()
        assertTrue("重新开始时头一次定位就算数", h.fix(at(20, bearing = 45f), 40))
    }

    /** 从 [from] 开始用 4.5 秒转 [by] 度，陀螺仪只报 [part]；转完走直 3 秒。返回刚转完时指针差几度。 */
    private fun Heading.turn(sec: Int, from: Float, by: Float, part: Float, speed: Int = 40): Float {
        for (i in 1..45) {
            gyro(by / 4.5f * part, 100, speed)
            if (i % 10 == 0) fix(at(sec + i / 10, bearing = (from + by * (i - 10) / 45f + 360f) % 360f), speed)
        }
        val to = (from + by + 360f) % 360f
        val off = Math.abs(dir - to).let { minOf(it, 360f - it) }
        for (i in 5..8) fix(at(sec + i, bearing = to), speed)
        assertEquals(to, dir, 0.1f)
        return off
    }

    @Test
    fun learnsHowMuchTheGyroUnderReports() {
        val h = Heading()
        h.fix(at(1, bearing = 0f), 40)
        assertEquals("还没学", 13.5f, h.turn(10, 0f, 90f, 0.85f), 0.1f)
        assertTrue(h.turn(20, 90f, -90f, 0.85f) < 7f)
        assertTrue(h.turn(30, 0f, -90f, 0.85f) < 4f)
        assertTrue("掉头也一样", h.turn(40, 270f, -180f, 0.85f) < 4f)
        assertEquals(1 / 0.85f, h.scale, 0.02f)
        // 下次导航接着用
        val was = h.scale
        h.reset()
        assertEquals(was, h.scale)
        // 小弯、开得慢、差得离谱的都不学
        h.fix(at(60, bearing = 0f), 40)
        h.turn(70, 0f, 30f, 0.5f)
        assertEquals(was, h.scale)
        h.turn(80, 30f, 90f, 0.7f, speed = 10)
        assertEquals(was, h.scale)
        h.reset()
        h.fix(at(90, bearing = 0f), 40)
        h.turn(100, 0f, 90f, 0.4f)
        assertEquals(was, h.scale)
    }

    @Test
    fun doesNotFlickerBetweenTwoSectors() {
        val h = Heading()
        assertTrue(h.fix(at(1, bearing = 5f), 40))
        assertFalse(h.fix(at(2, bearing = 6f), 40))
        assertFalse(h.fix(at(3, bearing = 5f), 40))
        assertTrue(h.fix(at(4, bearing = 7f), 40))
        assertFalse(h.fix(at(5, bearing = 5f), 40))
    }

    private fun meter(what: String): String {
        val end = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < end) {
            synchronized(MeterServiceController.seen) {
                val s = MeterServiceController.seen
                if (s.isNotEmpty()) return s.removeAt(0)
            }
            Thread.sleep(5)
        }
        throw AssertionError("没等到：$what")
    }

    @Test
    fun meterFollowsTheCarOnlyWhileGuiding() {
        val app = RuntimeEnvironment.getApplication()
        val service = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val gps = shadowOf(service)
        fun listening(want: Boolean) {
            val end = System.currentTimeMillis() + 5000
            while (gps.getRequestLocationUpdateListeners().isNotEmpty() != want && System.currentTimeMillis() < end) Thread.sleep(5)
            assertEquals(want, gps.getRequestLocationUpdateListeners().isNotEmpty())
        }
        gps.setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        Car.clearTurn(null)
        meter("接好类库")
        // Car 是单例，别的测试先跑过的话它拿的是那个测试的定位服务
        Car::class.java.getDeclaredField("locations").run { isAccessible = true; set(Car, service) }
        listening(false)
        Car.compass(true)
        listening(true)
        val was = Car.speed
        Car.speed = 40
        gps.simulateLocation(at(10, bearing = 90f))
        assertTrue(meter("没有箭头时只发方向").let { it.startsWith("navi state=2") && it.endsWith("draw=2 head=90.0") })
        Car.turn(1, 350, "人民路")
        assertTrue(meter("箭头带着方向").let { it.startsWith("navi state=1") && it.endsWith("head=90.0") })
        gps.simulateLocation(at(12, bearing = 180f))
        assertTrue(meter("拐弯").let { it.contains("dist=350") && it.endsWith("head=180.0") })
        // 陀螺仪：竖直轴往左转是正的
        val g = GpsChipsController.GC_Gyro()
        g.valueZ = -120f
        g.interval = 100
        GpsChipsController.listener.get()!!.OnGyroscopeInfoChanged(g)
        assertTrue(meter("陀螺仪往右").let { it.contains("dist=350") && it.endsWith("head=192.0") })
        Car.clear("测试")
        assertTrue(meter("收回箭头，方向还在").endsWith("draw=2 head=192.0"))
        Car.compass(false)
        assertTrue(meter("结束").endsWith("draw=0 head=0.0"))
        listening(false)
        assertNull("陀螺仪也退订了", GpsChipsController.listener)
        Car.speed = was
    }

    @Test
    fun fallsBackWhenGpsBearingIsStuckAtNorth() {
        val h = Heading()
        // 往西开但 GPS 固件错误地把 bearing 写死为 0°
        assertTrue(h.fix(at(1, lat = 23.0, lon = 113.0000, bearing = 0f), 30))
        assertTrue("移动超过 5 米后发现实际往西，推翻假正北", h.fix(at(2, lat = 23.0, lon = 112.9999, bearing = 0f), 30))
        assertTrue(h.bogusZero)
        assertFalse(h.fromBearing)
        assertEquals(270f, h.dir, 2f)
        // 位移不足 5 米时继续报 0° 不能把方向拉回正北
        assertFalse(h.fix(at(3, lat = 23.0, lon = 112.99988, bearing = 0f), 30))
        assertEquals(270f, h.dir, 2f)
        // 真正掉头往北开时，两点位移同样能算出正北
        assertTrue(h.fix(at(4, lat = 23.0001, lon = 112.9999, bearing = 0f), 30))
        assertEquals(0f, h.dir, 2f)
        // reset 后仍记住这台车 GPS 的假 0° 特征，下次起步不再先闪正北
        h.reset()
        assertTrue(h.bogusZero)
        assertFalse(h.fix(at(10, lat = 23.0, lon = 113.0000, bearing = 0f), 30))
        assertEquals(-1f, h.dir)
        assertTrue(h.fix(at(11, lat = 23.0, lon = 113.0001, bearing = 0f), 30))
        assertEquals(90f, h.dir, 2f)
        // 一旦恢复上报非零航向，自动解除假 0° 标记
        assertTrue(h.fix(at(12, lat = 23.0, lon = 113.0002, bearing = 135f), 30))
        assertFalse(h.bogusZero)
        assertTrue(h.fromBearing)
        assertEquals(135f, h.dir, 0.1f)

        // 真正往正北开时不会误判为假 0°
        val north = Heading()
        assertTrue(north.fix(at(1, lat = 23.0000, lon = 113.0, bearing = 0f), 30))
        assertFalse(north.fix(at(2, lat = 23.0001, lon = 113.0, bearing = 0f), 30))
        assertFalse(north.bogusZero)
        assertEquals(0f, north.dir, 0.1f)
    }

    @Test
    fun recoversFromStuckZeroVehicleSpeedUsingGpsSpeed() {
        val h = Heading()
        assertFalse("停车漂移（3 km/h）仍拦截", h.fix(at(1, bearing = 120f, gpsKmh = 3f), 0))
        assertEquals(-1f, h.dir)
        assertTrue("车速源卡 0 但 GPS 明确在行车（>= 15 km/h）时放行", h.fix(at(2, bearing = 120f, gpsKmh = 25f), 0))
        assertEquals(120f, h.dir, 0.1f)
    }

    private fun await(what: String, until: () -> Boolean) {
        val end = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < end) {
            if (until()) return
            Thread.sleep(5)
        }
        throw AssertionError("没等到：$what")
    }

    @Test
    fun prewarmHoldsHeadingWithoutTouchingMeterOrGyro() {
        val app = RuntimeEnvironment.getApplication()
        val service = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val gps = shadowOf(service)
        gps.setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        Car.clearTurn(null)
        meter("接好类库")
        Car::class.java.getDeclaredField("locations").run { isAccessible = true; set(Car, service) }
        val wasSpeed = Car.speed
        val wasPref = Prefs[Prefs.COMPASS]
        try {
            Prefs[Prefs.COMPASS] = 1
            synchronized(MeterServiceController.seen) { MeterServiceController.seen.clear() }
            Car.warmCompass(true)
            await("预热注册 GPS") { gps.getRequestLocationUpdateListeners().isNotEmpty() }
            assertNull("预热阶段不得打开陀螺仪", GpsChipsController.listener)
            assertEquals("?预热中，等待定位", Car.compassText())

            Car.speed = 40
            gps.simulateLocation(at(10, bearing = 270f))
            await("预热记住方向") { Car.compassText() == "+已预热，270°" }
            Thread.sleep(40)
            synchronized(MeterServiceController.seen) {
                assertTrue("预热期间不得向仪表发方向：${MeterServiceController.seen}", MeterServiceController.seen.isEmpty())
            }

            // 停在红灯前（车速 0）开始导航：直接沿用预热的 270°，不闪正北 0°
            Car.speed = 0
            Car.compass(true)
            assertTrue(meter("沿用预热方向").let { it.startsWith("navi state=2") && it.endsWith("draw=2 head=270.0") })
            await("导航开始后打开陀螺仪") { GpsChipsController.listener != null }
            assertEquals("+导航中，270°", Car.compassText())

            Car.turn(1, 200, "解放路")
            assertTrue(meter("首条转向直接带真实方向").let { it.startsWith("navi state=1") && it.endsWith("head=270.0") })

            // 转向显示期间关闭指南针：停陀螺仪，但不重发 dir=-1f 把指针掰回正北 0°
            Car.compass(false)
            await("关指南针后退订陀螺仪") { GpsChipsController.listener == null }
            assertTrue("仍在投屏预热，保留 GPS 监听", gps.getRequestLocationUpdateListeners().isNotEmpty())
            Thread.sleep(40)
            synchronized(MeterServiceController.seen) {
                assertTrue("不应重发正北转向：${MeterServiceController.seen}", MeterServiceController.seen.isEmpty())
            }

            // 收回转向时不再泄漏预热方向，清掉仪表指南针
            Car.clear("测试结束")
            assertTrue(meter("清仪表指南针").endsWith("draw=0 head=0.0"))

            // 再次开始导航，立刻复用内存中保留的方向；结束导航后自动清仪表
            Car.compass(true)
            assertTrue(meter("再次导航立刻带方向").endsWith("draw=2 head=270.0"))
            Car.compass(false)
            assertTrue(meter("非转向结束自动清仪表").endsWith("draw=0 head=0.0"))
            assertTrue("预热仍保持", gps.getRequestLocationUpdateListeners().isNotEmpty())

            // 投屏结束：停止预热，释放 GPS
            Car.warmCompass(false)
            await("投屏结束释放 GPS") { gps.getRequestLocationUpdateListeners().isEmpty() }
            assertEquals("?投屏后预热", Car.compassText())
        } finally {
            Car.compass(false)
            Car.warmCompass(false)
            Car.speed = wasSpeed
            Prefs[Prefs.COMPASS] = wasPref
            await("清理完成") { gps.getRequestLocationUpdateListeners().isEmpty() && GpsChipsController.listener == null }
            synchronized(MeterServiceController.seen) { MeterServiceController.seen.clear() }
        }
    }

    @Test
    fun delayedPrewarmDoesNotStartBeforeFirstFrame() {
        val app = RuntimeEnvironment.getApplication()
        val service = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val gps = shadowOf(service)
        gps.setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        Car.clearTurn(null)
        meter("接好类库")
        Car::class.java.getDeclaredField("locations").run { isAccessible = true; set(Car, service) }
        val main = shadowOf(Looper.getMainLooper())
        val wasPref = Prefs[Prefs.COMPASS]
        try {
            Prefs[Prefs.COMPASS] = 1
            // 会话刚建立、首帧未出前不得启动预热
            Cast.onSession("iPhone")
            main.idle()
            Thread.sleep(40)
            assertTrue("出首帧前不得监听 GPS", gps.getRequestLocationUpdateListeners().isEmpty())

            // 出首帧后 3 秒内也不抢占，满 3 秒才启动 GPS 预热（且不开陀螺仪）
            Cast.onFirstFrame(true)
            main.idleFor(Duration.ofMillis(2900))
            Thread.sleep(40)
            assertTrue("延迟窗口内尚未开始预热", gps.getRequestLocationUpdateListeners().isEmpty())
            main.idleFor(Duration.ofMillis(200))
            await("出首帧 3 秒后开始预热 GPS") { gps.getRequestLocationUpdateListeners().isNotEmpty() }
            assertNull("预热不加载陀螺仪", GpsChipsController.listener)

            // 投屏结束立即停掉预热
            Cast.onSessionEnd("测试结束")
            main.idle()
            await("断开后释放 GPS") { gps.getRequestLocationUpdateListeners().isEmpty() }

            // 出首帧后不到 3 秒就断开：取消延迟任务，绝不泄漏 GPS 监听
            Cast.onSession("iPhone")
            main.idle()
            Cast.onFirstFrame(true)
            main.idleFor(Duration.ofMillis(1000))
            Cast.onSessionEnd("提前断开")
            main.idleFor(Duration.ofMillis(5000))
            Thread.sleep(40)
            assertTrue("提前断开后不得再启动预热", gps.getRequestLocationUpdateListeners().isEmpty())

            // 快速重连（手机重新连接）：即便 onSessionEnd 的主线程清理被 live=true 跳过，新会话出首帧前也不应残留旧预热
            Cast.onSession("iPhone")
            main.idle()
            Cast.onFirstFrame(true)
            main.idleFor(Duration.ofMillis(3100))
            await("旧会话已进入预热") { gps.getRequestLocationUpdateListeners().isNotEmpty() }
            Cast.onSessionEnd("手机重新连接")
            Cast.onSession("iPhone")
            main.idle()
            await("快速重连后出首帧前应暂停预热 GPS") { gps.getRequestLocationUpdateListeners().isEmpty() }
        } finally {
            Cast.onSessionEnd("收尾")
            main.idle()
            Car.compass(false)
            Car.warmCompass(false)
            Prefs[Prefs.COMPASS] = wasPref
            await("清理完成") { gps.getRequestLocationUpdateListeners().isEmpty() && GpsChipsController.listener == null }
            synchronized(MeterServiceController.seen) { MeterServiceController.seen.clear() }
        }
    }
}
