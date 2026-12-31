package com.camry.play

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Parcel
import org.json.JSONObject

/**
 * 车机上给第三方应用用的「平台适配层」服务（腾讯的那一套，由先锋的 ThirdPartyService 提供，任何应用都能绑）。
 * 爱趣听就是从这里收方向盘按键的。我们从它拿三样：
 * - 方向盘按键（上一首、下一首、播放暂停）：只有这一条路；
 * - 车速：有变化它才通知，比车速脉冲省；
 * - 昼夜：先锋类库用不了时的退路。
 *
 * 全部是事件驱动：绑上以后注册三个回调，之后没有事件就没有任何动作。服务断了系统会自己重连，重连后重新注册。
 * 调用都在 [car] 的线程上做，回调来自 binder 线程。
 */
internal class Pal(private val car: Handler, private val events: Events) : ServiceConnection {
    interface Events {
        /** 0 上一首、1 下一首、2 播放暂停。在 binder 线程上。 */
        fun key(key: Int)
        fun night(night: Boolean)
        fun speed(kmh: Int)

        /** 握手做完了（成不成都叫），在 [car] 的线程上。 */
        fun attached()
    }

    /** 要不要它的昼夜、车速。先锋类库已经给了就不要。在 [attach] 之前定好。 */
    @Volatile var wantNight = false
    @Volatile var wantSpeed = false

    /** 三样各自的状态，给调试页看：第一个字符 + 正常、- 异常、? 还没连上。 */
    @Volatile var keys = "?没连上"; private set
    @Volatile var night = "?没连上"; private set
    @Volatile var speed = "?没连上"; private set

    private var lastDown = -1L

    /** 去绑服务。绑不上返回 false（车机上没有这个服务）。 */
    fun bind(context: Context): Boolean = try {
        context.bindService(Intent(ACTION).setClassName(PACKAGE, SERVICE), this, Context.BIND_AUTO_CREATE)
    } catch (e: Exception) {
        false
    }

    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
        binder ?: return
        car.post { attach(binder) }
    }

    override fun onServiceDisconnected(name: ComponentName?) {
        keys = "?服务断了"
        night = keys
        speed = keys
        if (wantSpeed) events.speed(-1)
        Logs.warn("适配层服务断了，等系统重连")
    }

    /** 握手，然后把要的回调注册上。 */
    fun attach(root: IBinder) {
        try {
            val theirs = ask(root, ROOT, 1, { it.writeString(VERSION) }) { it.readString() }
            val support = JSONObject(ask(root, ROOT, 2, null) { it.readString() } ?: "{}")
            Logs.v { "适配层服务版本 $theirs，支持的功能 $support" }

            keys = if (!support.optBoolean("cabinKey_supported")) {
                "-车机不支持"
            } else {
                val input = service(root, "com.tencent.tai.pal.INPUT")
                if (input == null) "-没有按键服务" else {
                    send(input, KEY_API, 1, keyHandler)
                    "+已注册"
                }
            }

            val vehicle = service(root, "com.tencent.tai.pal.VEHICLE_BASIC_INFO")
            speed = if (!wantSpeed) "?没用它" else if (vehicle == null || !support.optBoolean(SPEED_EVENTS)) "-车机不支持" else {
                if (support.optBoolean("vehicleBasicInfo_getSpeed_supported")) {
                    events.speed(kmh(ask(vehicle, VEHICLE, 6, null) { it.readFloat() }))
                }
                ask(vehicle, VEHICLE, 11, { it.writeStrongBinder(speedListener) }) { }
                "+已注册"
            }
            night = if (!wantNight) "?没用它" else if (vehicle == null || !support.optBoolean("vehicleBasicInfo_getDayNightMode_supported")) "-车机不支持" else {
                events.night(ask(vehicle, VEHICLE, 7, null) { it.readInt() } != DAY)
                if (support.optBoolean(NIGHT_EVENTS)) ask(vehicle, VEHICLE, 1, { it.writeStrongBinder(vehicleListener) }) { }
                "+已注册"
            }
        } catch (e: Exception) {
            // 服务在握手中途死了，或者回的东西不是我们以为的格式
            val why = "-" + (e.message ?: e.javaClass.simpleName)
            if (keys[0] == '?') keys = why
            if (wantSpeed && speed[0] == '?') speed = why
            if (wantNight && night[0] == '?') night = why
            Logs.warn("适配层服务握手失败：${e.message ?: e.javaClass.simpleName}")
        }
        events.attached()
    }

    private fun service(root: IBinder, name: String): IBinder? = ask(root, ROOT, 3, { it.writeString(name); it.writeString(null) }) { it.readStrongBinder() }

    /** 一次有应答的调用。 */
    private inline fun <T> ask(to: IBinder, token: String, code: Int, noinline fill: ((Parcel) -> Unit)?, read: (Parcel) -> T): T {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(token)
            fill?.invoke(data)
            if (!to.transact(code, data, reply, 0)) throw IllegalStateException("服务不认识第 $code 号调用")
            reply.readException()
            return read(reply)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    /** 一次不等应答的调用，参数是我们的一个回调对象。 */
    private fun send(to: IBinder, token: String, code: Int, callback: IBinder) {
        val data = Parcel.obtain()
        try {
            data.writeInterfaceToken(token)
            data.writeStrongBinder(callback)
            to.transact(code, data, null, IBinder.FLAG_ONEWAY)
        } finally {
            data.recycle()
        }
    }

    // ---------------------------------------------------------------- 服务回调我们

    private val keyHandler = object : Binder() {
        init {
            attachInterface(null, KEY_HANDLER)
        }

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            when (code) {
                // 服务问我们要哪些键
                1 -> {
                    data.enforceInterface(KEY_HANDLER)
                    reply ?: return true
                    reply.writeNoException()
                    reply.writeInt(1)
                    reply.writeList(WANTED)
                    return true
                }
                // 2 是按键事件，3 是长按（不用）
                2, 3 -> {
                    data.enforceInterface(KEY_HANDLER)
                    if (data.readInt() == 0) return true
                    val source = data.readInt()
                    val action = data.readInt()
                    val key = data.readInt()
                    val down = data.readLong()
                    Logs.v { "方控：来源 $source 动作 $action 键 $key${if (code == 3) " 长按" else ""}" }
                    if (code == 2) onKey(action, key, down)
                    return true
                }
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    /**
     * 上一首、下一首按下（1）就算：实车上这两个键只发按下，没有松开和点击（2026-12-22 的日志，46 次都是）。
     * 播放暂停没见过实车的事件，还是松开（2）或者点击（4）时算；两种都发的话按下的时间是同一个，只算第一个。
     */
    private fun onKey(action: Int, key: Int, down: Long) {
        if (key == 8 || key == 9) {
            if (action == 1) events.key(key - 8)
            return
        }
        if (key != 5 || action != 2 && action != 4) return
        synchronized(this) {
            if (down == lastDown) return
            lastDown = down
        }
        events.key(2)
    }

    /** 它给的是米每秒，倒车是负的（原厂服务直接转芯片的值，车机上的腾讯地图也是乘 3.6 用）。 */
    private fun kmh(speed: Float) = (Math.abs(speed) * 3.6f + 0.5f).toInt()

    private val speedListener = object : Binder() {
        init {
            attachInterface(null, SPEED_LISTENER)
        }

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != 1) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(SPEED_LISTENER)
            events.speed(kmh(data.readFloat()))
            return true
        }
    }

    private val vehicleListener = object : Binder() {
        init {
            attachInterface(null, VEHICLE_LISTENER)
        }

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            // 1 到 5 都是它的通知，我们只要 2（昼夜变了）；别的收下不管
            if (code !in 1..5) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(VEHICLE_LISTENER)
            if (code == 2) events.night(data.readInt() != DAY)
            return true
        }
    }

    private companion object {
        const val ACTION = "com.tencent.tai.pal.PALCore"
        const val PACKAGE = "jp.pioneer.ceam.thirdpartyservice"
        const val SERVICE = "com.tencent.tai.pal.service.PALCoreService"
        const val ROOT = "com.tencent.tai.pal.IPALServiceAidl"
        const val KEY_API = "com.tencent.tai.pal.input.ICabinKeyInputApiAidl"
        const val KEY_HANDLER = "com.tencent.tai.pal.input.ICabinKeyEventHandlerAidl"
        const val VEHICLE = "com.tencent.tai.pal.vehiclebasicinfo.IVehicleBasicInfoApiAidl"
        const val VEHICLE_LISTENER = "com.tencent.tai.pal.vehiclebasicinfo.IVehicleBasicInfoListenerAidl"
        const val SPEED_LISTENER = "com.tencent.tai.pal.vehiclebasicinfo.ISpeedListenerAidl"
        const val SPEED_EVENTS = "vehicleBasicInfo_registerOnVehicleSpeedListener_unregisterOnVehicleSpeedListener_supported"
        const val NIGHT_EVENTS = "vehicleBasicInfo_registerOnVehicleBasicInfoListener_unregisterOnVehicleBasicInfoListener_supported"

        /** 握手时报的版本：和车机上别的应用用的那一版一样。 */
        const val VERSION = "{\"mBuildNumber\":38,\"mDebugVersion\":false,\"mFeatureVersion\":8,\"mFixVersion\":5,\"mMajorVersion\":3,\"mVersionCode\":202006101105,\"mVersionName\":\"3.8.5.38\"}"

        /** 这套接口里 1 是白天，别的都算黑夜。 */
        const val DAY = 1

        /** 要的键：5 播放暂停、8 上一首、9 下一首。 */
        val WANTED: List<Int> = listOf(5, 8, 9)
    }
}
