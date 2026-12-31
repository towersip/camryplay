package com.camry.play

import android.os.Binder
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.view.KeyEvent
import jp.pioneer.ceam.KeyManager.KeyManagerController
import jp.pioneer.ceam.MediaManager.MediaController
import jp.pioneer.ceam.MeterService.MeterServiceController
import jp.pioneer.ceam.handler.GpsChipsController
import jp.pioneer.ceam.widget.MiscManager.MiscController
import jp.pioneer.ceam.widget.SettingServer.SettingServerController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 车辆侧整条路：对着假的先锋类库（src/test/java/jp/pioneer）和一个假的适配层服务跑。
 * 假的那一边是照车机上的接口写的，所以这里验证的是「我们发出去的东西和读回来的东西对不对」，
 * 验证不了车机上的类库实际会不会收。
 *
 * 用一个别的测试都不用的系统版本，这样 [Car] 这个单例是这个测试独占的；整条路放在一个测试方法里，按顺序走。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26])
class CarTest {
    private fun settle(what: String, until: () -> Boolean) {
        val end = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            if (until()) return
            Thread.sleep(2)
        }
        fail("等不到：$what")
    }

    private fun tick(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(ms))

    /** 发一样东西，等结果回来。 */
    private fun result(send: ((String?) -> Unit) -> Unit): String? {
        var done = false
        var r: String? = null
        send { r = it; done = true }
        settle("发送的结果") { done }
        return r
    }

    private fun seen(): List<String> = synchronized(MeterServiceController.seen) { ArrayList(MeterServiceController.seen).also { MeterServiceController.seen.clear() } }

    /** 假的适配层服务。[support] 是它说自己支持哪些功能。 */
    private class Server(private val support: String) : Binder() {
        var version: String? = null
        @Volatile var keyHandler: IBinder? = null
        @Volatile var speedListener: IBinder? = null
        @Volatile var vehicleListener: IBinder? = null
        var speed = 17.3f                                  // 米每秒，62.28 km/h
        var dayNight = 1

        val input = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface("com.tencent.tai.pal.input.ICabinKeyInputApiAidl")
                if (code == 1) keyHandler = data.readStrongBinder()
                return true
            }
        }
        val vehicle = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface("com.tencent.tai.pal.vehiclebasicinfo.IVehicleBasicInfoApiAidl")
                when (code) {
                    1 -> { vehicleListener = data.readStrongBinder(); reply!!.writeNoException() }
                    6 -> { reply!!.writeNoException(); reply.writeFloat(speed) }
                    7 -> { reply!!.writeNoException(); reply.writeInt(dayNight) }
                    11 -> { speedListener = data.readStrongBinder(); reply!!.writeNoException() }
                    else -> return false
                }
                return true
            }
        }

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            data.enforceInterface("com.tencent.tai.pal.IPALServiceAidl")
            when (code) {
                1 -> { version = data.readString(); reply!!.writeNoException(); reply.writeString("{\"mVersionName\":\"3.8.5.38\"}") }
                2 -> { reply!!.writeNoException(); reply.writeString(support) }
                3 -> {
                    val name = data.readString()
                    assertNull(data.readString())
                    reply!!.writeNoException()
                    reply.writeStrongBinder(if (name == "com.tencent.tai.pal.INPUT") input else if (name == "com.tencent.tai.pal.VEHICLE_BASIC_INFO") vehicle else null)
                }
                else -> return false
            }
            return true
        }

        /** 像车机那样发一个按键事件。 */
        fun key(action: Int, key: Int, down: Long, long: Boolean = false) {
            val d = Parcel.obtain()
            d.writeInterfaceToken("com.tencent.tai.pal.input.ICabinKeyEventHandlerAidl")
            d.writeInt(1); d.writeInt(1); d.writeInt(action); d.writeInt(key); d.writeLong(down); d.writeLong(down + 80)
            keyHandler!!.transact(if (long) 3 else 2, d, null, IBinder.FLAG_ONEWAY)
            d.recycle()
        }

        fun one(to: IBinder, token: String, code: Int, fill: (Parcel) -> Unit) {
            val d = Parcel.obtain()
            d.writeInterfaceToken(token)
            fill(d)
            to.transact(code, d, null, IBinder.FLAG_ONEWAY)
            d.recycle()
        }
    }

    @Test
    fun meterNightSpeedAndKeys() {
        val app = RuntimeEnvironment.getApplication()
        // App 启动时已经调过 Car.start：等它把类库接完
        assertNull(result { Car.clearTurn(it) })
        seen()

        // ---- 仪表
        assertEquals("+已接上，地图是高德", Car.meterState)

        // ---- 音源列表：仪表上的名字改了、改回去，各补发一遍；内容和车机现有的音源一致
        val root = Meter.root
        Meter.root = {
            java.io.File(app.filesDir, "run/meter.txt").writeText("ok 好了\n")
            null
        }
        Prefs[Prefs.METER_NAME] = 1
        val list = "sources " + hashMapOf(201 to true, 202 to false, 203 to false, 205 to true, 300 to true)
        for (on in booleanArrayOf(true, false)) {
            Meter.cast(on) {}
            var got = emptyList<String>()
            settle("补发音源列表") { got = got + seen(); got.any { it.startsWith("sources") } }
            assertEquals(listOf(list), got.filter { it.startsWith("sources") })
        }
        Prefs[Prefs.METER_NAME] = Prefs.METER_NAME.def
        Meter.root = root
        assertNull(result { Car.clearTurn(it) })
        val had = MediaController.sources
        MediaController.sources = IntArray(0)              // 车机还没准备好：不发空列表
        Car.sendSources()
        assertNull(result { Car.clearTurn(it) })
        assertTrue(seen().none { it.startsWith("sources") })
        MediaController.sources = had
        // ---- 播报降音：开关就是车机的「导航混音」
        var redrawn = 0
        for (on in intArrayOf(0, 1)) {
            Prefs[Prefs.DUCK] = on
            Car.writeDuck { redrawn++ }
            settle("改导航混音") { SettingServerController.mixATT == on }
        }
        SettingServerController.mixATT = 0                 // 在原厂的设置里改了
        Car.readDuck { redrawn++ }
        settle("开关跟着变") { redrawn == 1 }
        assertEquals(0, Prefs[Prefs.DUCK])
        SettingServerController.mixATT = -1                // 读不到：开关不动
        Car.readDuck { redrawn++ }
        assertNull(result { Car.clearTurn(it) })
        assertEquals(0, Prefs[Prefs.DUCK])
        SettingServerController.mixATT = 0
        SettingServerController.takes = false              // 车机不收：拨回去
        Prefs[Prefs.DUCK] = 1
        Car.writeDuck { redrawn++ }
        settle("拨回去") { redrawn == 2 }
        assertEquals(0, Prefs[Prefs.DUCK])
        SettingServerController.takes = true
        SettingServerController.mixATT = 1
        Prefs[Prefs.DUCK] = Prefs.DUCK.def
        assertNull(result { Car.clearTurn(it) })
        seen()
        // 仪表要求重发导航信息：记一行核心日志
        settle("仪表回调") { MeterServiceController.listener != null }
        val lines = Logs.core.seq
        MeterServiceController.listener!!.get()!!.OnNotifySetNaviInfo()
        assertTrue(Logs.core.seq > lines)
        // HUD 上有箭头时把它补发一遍；收回以后就不补了
        Car.turn(1, 350, "人民路")
        settle("箭头") { seen().any { it.contains("dir=1002 exit=0 dist=350") } }
        MeterServiceController.listener!!.get()!!.OnNotifySetNaviInfo()
        tick(600)                                 // 测试里的时钟要人推
        settle("补发") { seen().any { it.contains("dir=1002 exit=0 dist=350") } }
        Car.clear("测试")
        settle("收回") { seen().any { it.contains("navi state=2") } }
        MeterServiceController.listener!!.get()!!.OnNotifySetNaviInfo()
        tick(600)
        Thread.sleep(50)
        assertEquals(emptyList<String>(), seen())
        assertNull(result { Car.sendTurn(1, 350, "人民路", it) })
        assertEquals(listOf("navi state=1 guide=2 dir=1002 exit=0 dist=350 type=1 road=人民路 arrive=-1 draw=2 head=0.0"), seen())
        // 高德的环岛：进、出、第几个出口一律 1012，出口序号不填
        assertNull(result { Car.sendTurn(30, 200, "环岛路", it) })
        assertNull(result { Car.sendTurn(7, 90, "环岛路", it) })
        assertEquals(listOf("navi state=1 guide=2 dir=1012 exit=0 dist=200 type=1 road=环岛路 arrive=-1 draw=2 head=0.0",
            "navi state=1 guide=2 dir=1012 exit=0 dist=90 type=1 road=环岛路 arrive=-1 draw=2 head=0.0"), seen())
        // 车机选的是腾讯地图：换成腾讯的编号和类型。环岛一律 51
        SettingServerController.mapType = 0
        assertNull(result { Car.sendTurn(6, 120, "环岛路", it) })
        assertNull(result { Car.sendTurn(7, 80, "环岛路", it) })
        assertNull(result { Car.clearTurn(it) })
        assertEquals(listOf("navi state=1 guide=2 dir=51 exit=0 dist=120 type=2 road=环岛路 arrive=-1 draw=2 head=0.0",
            "navi state=1 guide=2 dir=51 exit=0 dist=80 type=2 road=环岛路 arrive=-1 draw=2 head=0.0",
            "navi state=2 guide=0 dir=0 exit=0 dist=0 type=2 road= arrive=-1 draw=0 head=0.0"), seen())
        SettingServerController.mapType = 1
        assertNull(result { Car.clearTurn(it) })
        assertEquals(listOf("navi state=2 guide=0 dir=0 exit=0 dist=0 type=1 road= arrive=-1 draw=0 head=0.0"), seen())
        // 仪表不收：把原因带回来
        MeterServiceController.accept = false
        assertEquals("仪表没有接收", result { Car.sendTurn(2, 100, "", it) })
        MeterServiceController.accept = true
        seen()
        // 曲目：只写爱趣听那一条的文字，不切车机的音源
        assertNull(result { Car.sendTrack("海边的周末", "木吉他合集", "夏日公路", it) })
        assertEquals(listOf("track 海边的周末|木吉他合集|夏日公路"), seen())

        // 仪表来要曲目、要音源：没写过曲目就不碰；写过的等原厂应答完再发一遍，两个挨着来只发一次
        val asks = MeterServiceController.listener!!.get()!!
        asks.OnNotifySetAudioData()
        tick(600)
        Thread.sleep(50)
        assertEquals(emptyList<String>(), seen())
        fun cast(name: String, v: Any) = Cast::class.java.getDeclaredField(name).run { isAccessible = true; set(Cast, v) }
        cast("sentTitle", "海边的周末")
        cast("sentArtist", "木吉他合集")
        asks.OnNotifySetAudioData()
        asks.OnNotifySetAudioSource()
        tick(400)
        Thread.sleep(50)
        assertEquals("要排在原厂后面", emptyList<String>(), seen())
        tick(200)
        val again = ArrayList<String>()
        settle("曲目补发") { again.addAll(seen()); again.isNotEmpty() }
        Thread.sleep(50)
        again.addAll(seen())
        assertEquals(listOf("track 海边的周末|木吉他合集|"), again)
        cast("sentTitle", "")
        cast("sentArtist", "")

        // ---- 方向盘电话键：没在投屏，按下和松开都还给车机
        settle("按键监听") { KeyManagerController.listener != null }
        val keys = KeyManagerController.listener!!.get()!!
        for (call in 0..2) {
            cast("call", call)
            assertFalse(keys.onKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, 561)))
            assertFalse(keys.onKeyEvent(KeyEvent(KeyEvent.ACTION_UP, 561)))
        }
        // MODE 键：开关打开后，在前台或投屏时整个拦下；否则和开关关着时（默认）都还给车机
        fun mode(): List<Boolean> = listOf(
            KeyEvent(KeyEvent.ACTION_DOWN, 567), KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, 567, 1), KeyEvent(KeyEvent.ACTION_UP, 567),
        ).map { keys.onKeyEvent(it) }
        val passed = listOf(false, false, false)
        val blocked = listOf(true, true, true)
        assertEquals(passed, mode())
        Video.front = true
        assertEquals("默认不拦", passed, mode())
        Prefs[Prefs.BLOCK_MODE] = 1
        assertEquals(blocked, mode())
        Prefs[Prefs.BLOCK_MODE] = 0
        assertEquals(passed, mode())
        Prefs[Prefs.BLOCK_MODE] = 1
        // 按下时拦了，松开时哪怕已经不在前台也要拦完
        assertTrue(keys.onKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, 567)))
        Video.front = false
        assertTrue(keys.onKeyEvent(KeyEvent(KeyEvent.ACTION_UP, 567)))
        assertEquals(passed, mode())
        cast("iap", android.os.Handler(Looper.getMainLooper()))
        assertEquals("投屏中切到了别的界面", blocked, mode())
        Cast::class.java.getDeclaredField("iap").run { isAccessible = true; set(Cast, null) }

        // 切到爱趣听：仪表上选的、MODE 键换的算；别的音源、换好后的第二次通知、我们自己切的不算
        var flows = 0
        Car::class.java.getDeclaredField("flow").run { isAccessible = true; set(Car, Runnable { flows++ }) }
        asks.OnNotifyChangeAudioSource(201)
        assertEquals(0, flows)
        asks.OnNotifyChangeAudioSource(300)
        assertEquals(1, flows)
        val media = jp.pioneer.ceam.MediaManager.MediaController.listener!!.get()!!
        media.onCurSourceChanged(1, 300, 1, 2)
        media.onCurSourceChanged(1, 300, 2, 3)
        media.onCurSourceChanged(1, 201, 1, 3)
        assertEquals(1, flows)
        media.onCurSourceChanged(1, 300, 1, 3)
        assertEquals(2, flows)

        // 投屏中没有电话：有活跃 AirPlay 会话时按下、长按重复、松开都由 CarPlay 接管唤出拨号页，不让原厂打开蓝牙电话页；投屏结束又还给车机
        cast("call", 0)
        val mockCfg = com.camry.play.carplay.Info.Config("Toyota", "Camry", "Toyota", "AA:BB:CC:DD:EE:FF", 1280, 720, 200, 30, null, "Toyota")
        val mockAir = com.camry.play.carplay.AirPlay(mockCfg, com.camry.play.carplay.Identity(ByteArray(32), ByteArray(64), "x"), Cast, Chip.mfi, { ByteArray(it) }, Cast)
        val sessCls = Class.forName("com.camry.play.carplay.AirPlay\$Session")
        val mockSock = object : java.net.Socket() {
            override fun getInetAddress(): java.net.InetAddress = java.net.InetAddress.getLoopbackAddress()
            override fun getOutputStream() = java.io.ByteArrayOutputStream()
        }
        val mockSess = sessCls.getDeclaredConstructor(com.camry.play.carplay.AirPlay::class.java, java.net.Socket::class.java)
            .apply { isAccessible = true }.newInstance(mockAir, mockSock)
        sessCls.getDeclaredField("outbox").apply { isAccessible = true }.set(mockSess, com.camry.play.carplay.Outbox())
        com.camry.play.carplay.AirPlay::class.java.getDeclaredField("session").apply { isAccessible = true }.set(mockAir, mockSess)
        cast("air", mockAir)
        Cast::class.java.getDeclaredField("iap").run { isAccessible = true; set(Cast, android.os.Handler(Looper.getMainLooper())) }
        assertTrue(keys.onKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, 561)))
        assertTrue(keys.onKeyEvent(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, 561, 1)))
        assertTrue(keys.onKeyEvent(KeyEvent(KeyEvent.ACTION_UP, 561)))
        Cast::class.java.getDeclaredField("air").run { isAccessible = true; set(Cast, null) }
        Cast::class.java.getDeclaredField("iap").run { isAccessible = true; set(Cast, null) }
        assertFalse(keys.onKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, 561)))
        assertFalse(keys.onKeyEvent(KeyEvent(KeyEvent.ACTION_UP, 561)))
        cast("call", 1)
        // 有电话时按了别的键：记下编号，键还是归车机
        val before = Logs.core.seq
        assertFalse(keys.onKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, 304)))
        assertEquals(before + 1, Logs.core.seq)
        cast("call", 0)

        // ---- 昼夜：跟车灯。回调带的值不用（故意给反的），以重新读到的为准
        assertEquals("+跟车灯", Car.nightState)
        assertEquals("+跟车灯", Car.nightText())
        assertFalse(Car.night)
        var turned = 0
        Car.onNight = Runnable { turned++ }
        MiscController.now = 1
        MiscController.listener.get()!!.onDayNightChanged(0)
        settle("变成黑夜") { Car.night }
        MiscController.now = 0
        MiscController.listener.get()!!.onDayNightChanged(1)
        settle("变回白天") { !Car.night }
        assertEquals(2, turned)
        Car.onNight = null
        assertFalse("取昼夜时传的必须是新建的对象", MiscController.sharedObject)

        // ---- 适配层服务。先来一个不给车速的：按键注册上，车速改收脉冲
        val conn = shadowOf(app).boundServiceConnections.filterIsInstance<Pal>().single()
        assertEquals("?没连上", Car.keyState)
        val plain = Server("{\"cabinKey_supported\":true,\"vehicleBasicInfo_getDayNightMode_supported\":true}")
        conn.onServiceConnected(null, plain)
        settle("握手") { Car.keyState == "+已注册" && Car.speedText() == "+车速脉冲" }
        assertTrue(plain.version!!.contains("\"mVersionName\":\"3.8.5.38\""))
        assertNull("昼夜已经有了，不再向它要", plain.vehicleListener)
        assertEquals("+车速脉冲", Car.speedText())
        val pulse = GpsChipsController.GC_Speed()
        pulse.speed = -10f                                   // 倒车是负的，米每秒
        GpsChipsController.listener.get()!!.OnSpeedChanged(pulse)
        assertEquals(36, Car.speed)
        assertEquals("+车速脉冲，现在 36 km/h", Car.speedText())

        // 服务问我们要哪些键
        val d = Parcel.obtain()
        val r = Parcel.obtain()
        d.writeInterfaceToken("com.tencent.tai.pal.input.ICabinKeyEventHandlerAidl")
        assertTrue(plain.keyHandler!!.transact(1, d, r, 0))
        r.readException()
        assertEquals(1, r.readInt())
        assertEquals(listOf(5, 8, 9), r.readArrayList(null))
        d.recycle(); r.recycle()

        // 按键：上一首、下一首按下就算（实车只发按下），之后来的松开、点击、长按不再算；播放暂停松开才算，只算一次
        var pressed = 0
        Car.onKey = Runnable { pressed++ }
        plain.key(1, 9, 1000)
        settle("下一首") { Car.key == 1 && pressed == 1 }
        plain.key(1, 9, 1000)
        settle("连着按，时间一样也各算一次") { pressed == 2 }
        plain.key(2, 9, 1000)
        plain.key(4, 9, 1000)
        plain.key(2, 9, 1000, long = true)
        plain.key(2, 3, 1500)
        plain.key(1, 8, 2000)
        settle("上一首") { Car.key == 0 }
        plain.key(1, 5, 3000)
        plain.key(2, 5, 3000)
        plain.key(4, 5, 3000)
        settle("播放暂停") { Car.key == 2 }
        assertEquals(4, pressed)
        assertTrue(Car.keyAt > 0)
        Car.onKey = null

        // 服务重启后换了一个给车速的：读一次当前车速，之后它变了通知我们
        val full = Server("{\"cabinKey_supported\":true,\"vehicleBasicInfo_getSpeed_supported\":true,\"vehicleBasicInfo_registerOnVehicleSpeedListener_unregisterOnVehicleSpeedListener_supported\":true}")
        conn.onServiceDisconnected(null)
        assertEquals("?服务断了", Car.keyState)
        conn.onServiceConnected(null, full)
        settle("重新握手") { full.speedListener != null && Car.keyState == "+已注册" }
        settle("当前车速") { Car.speed == 62 }
        assertEquals("+适配层服务，现在 62 km/h", Car.speedText())
        full.one(full.speedListener!!, "com.tencent.tai.pal.vehiclebasicinfo.ISpeedListenerAidl", 1) { it.writeFloat(24.4f) }
        assertEquals(88, Car.speed)
        // 倒车是负的
        full.one(full.speedListener!!, "com.tencent.tai.pal.vehiclebasicinfo.ISpeedListenerAidl", 1) { it.writeFloat(-1f) }
        assertEquals(4, Car.speed)
    }

    @Test
    fun undoRemembersWhatWasChanged() {
        val store = RuntimeEnvironment.getApplication().getSharedPreferences("undo", 0)
        val undo = Undo(store, "boot-a")
        assertTrue(undo.pending().isEmpty())
        assertTrue(undo.note(Undo.I2C, 0b110_110_000))       // 原来是 660
        // 进程被杀后重新起来：这次开机改的都还在，命令是按那个数填出来的
        assertEquals(listOf("i2c" to "chmod 660 /dev/i2c-1"), Undo(store, "boot-a").pending().map { it.what to it.command })
        undo.done(Undo.I2C)
        assertTrue(undo.pending().isEmpty())
        // 重启过了：设备节点是新建的，不用管，记录擦掉
        undo.note(Undo.I2C, 0b110_110_000)
        assertTrue(Undo(store, "boot-b").pending().isEmpty())
        assertFalse(store.contains("i2c"))
        // 记录里的数不像一个权限：不拿它去拼命令
        store.edit().putInt("i2c", 99999).putString("i2c_boot", "boot-a").commit()
        assertTrue(undo.pending().isEmpty())
        assertFalse(store.contains("i2c"))
    }
}
