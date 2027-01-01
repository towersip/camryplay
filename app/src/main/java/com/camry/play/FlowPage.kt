package com.camry.play

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException

/**
 * 切到爱趣听的音源（投屏时仪表上叫 CarPlay），只出来我们的界面，不管在不在投屏：原厂的音频应用这时会去打开爱趣听，
 * 不拦的话它先盖上来，[Boot.flow] 再跳回去，看着就是闪几下。跟着「仪表音源名」走：关着就不拦。
 *
 * 原厂打开哪个应用，都问页面管理（CarModeService）的一张表，它有接口能给某一页另写一条。我们把「爱趣听」那条写成：
 * - 我们不在前面：打开我们。原厂桌面上的爱趣听，点开也是我们。
 * - 我们在前面：包名空着，它打不开，什么都不出来。写成打开我们的话，它等不到页面变化，要卡满 5 秒，这期间别的页面切不过去。
 * - 开关关着：擦掉，爱趣听照原样打开。
 *
 * 爱趣听被禁用、卸载了也一样用。表在它的内存里，断电就没了；我们中途没了，下次启动时重新写。
 * 对它的调用都在车机线程上，只在上面三种情况互相变的时候调一次。
 *
 * 同一张表也用来在上电时挡住原厂桌面，见 [hold]。
 */
internal object FlowPage : ServiceConnection {
    private const val PACKAGE = "jp.pioneer.ceam.carmodeservice"
    private const val API = "$PACKAGE.ICarModeStub"
    private const val GO = 3
    private const val GET = 6
    private const val SET = 8

    /** 表里的两页：爱趣听，和「丰云悦享」（就是我们的包名）。桌面启动时登记的。 */
    internal const val FLOW = "COM_TENCENT_WECARFLOW"
    internal const val OURS = "COM_GTMC_APP_FENGYUNYX_B819"

    /** 原厂桌面，混动的是另一页。 */
    internal val HOMES = arrayOf("MM_07_02_01", "MM_07_02_01_813")

    /** 原厂设置里的「蓝牙」页，配对手机在那里做。原厂的电话页也是这样跳过去的。 */
    internal const val BLUETOOTH = "MM_09_04_01"

    internal const val STOCK = 0
    internal const val NOTHING = 1
    internal const val US = 2

    @Volatile private var manager: IBinder? = null
    // 主线程只拿状态锁。writeHomes 在另一把锁下串行调用 Binder。
    private val holdLock = Any()
    @Volatile private var holding = false
    private var held: (() -> Unit)? = null      // 挡好了告诉谁。在锁里动
    private var now = -1        // 现在写着哪一种，-1 是不知道。只在车机线程上动

    private val changed: (Pref) -> Unit = { if (it === Prefs.METER_NAME) sync() }

    /** app 启动时在主线程调一次。 */
    fun start(context: Context) {
        Prefs.unlisten(changed)
        Prefs.listen(changed)
        val intent = Intent().setClassName(PACKAGE, "$PACKAGE.carmodeservice.MCarModeService")
        val ok = try {
            context.applicationContext.bindService(intent, this, Context.BIND_AUTO_CREATE)
        } catch (e: SecurityException) {
            false
        }
        if (!ok) Logs.warn("连不上原厂的页面管理，切到爱趣听时它会先出来")
    }

    /** 我们到了前面，或者离开了。 */
    fun moved() = sync()

    /** 连上了，或者它重启过：表里是什么不知道，重新写。 */
    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
        manager = binder
        homes()
        Car.onSource {
            now = -1
            push()
        }
    }

    override fun onServiceDisconnected(name: ComponentName?) {
        manager = null
    }

    private fun sync() = Car.onSource { push() }

    /**
     * 上电时原厂会把桌面叫到前面一次。把桌面那条的包名写空，这一次就叫不出来；桌面还在后面待着，[release] 以后按桌面键照旧。
     * 要抢在它前面写好（大约有 1 秒），所以不排车机线程的队，那边刚上电时要加载先锋的库。写好了调 [then]，在别的线程上；没写成不调。
     */
    fun hold(then: () -> Unit) {
        synchronized(holdLock) {
            holding = true
            held = then
        }
        if (manager != null) homes()
    }

    /** 还原桌面那条。 */
    fun release() {
        synchronized(holdLock) {
            if (!holding) return
            holding = false
            held = null
        }
        homes()
    }

    /** 连上时也写一次：上次没来得及还原就没了的话，在这里还原。开机早期 OURS 还没登记时短暂重试，尽量抢在原厂桌面之前挡住。 */
    private fun homes() = Thread({
        for (i in 0 until HOLD_TRIES) {
            val last = i == HOLD_TRIES - 1
            if (writeHomes(warn = last) || !holding || manager == null) return@Thread
            try {
                Thread.sleep(HOLD_RETRY_MS)
            } catch (_: InterruptedException) {
                return@Thread
            }
        }
    }, "home").apply { isDaemon = true }.start()

    @Synchronized
    internal fun writeHomes(warn: Boolean = true): Boolean {
        val to = manager ?: return true
        val hold: Boolean
        val callback: (() -> Unit)?
        synchronized(holdLock) {
            hold = holding
            callback = held
        }
        try {
            for (h in HOMES) if (!write(to, h, if (hold) NOTHING else STOCK)) {
                if (warn) Logs.warn("原厂的页面表里没有我们那一页，挡不住桌面")
                return false
            }
            if (!hold || callback == null) return true
            synchronized(holdLock) {
                if (held !== callback || manager !== to) return true
                held = null
            }
            callback()
            return true
        } catch (e: RemoteException) {
            Logs.warn("改不了原厂桌面那一条：$e")
            return true
        } catch (e: RuntimeException) {
            Logs.warn("改不了原厂桌面那一条：$e")
            return true
        }
    }

    private const val HOLD_TRIES = 8
    private const val HOLD_RETRY_MS = 120L

    /** 打开原厂的蓝牙设置。 */
    fun bluetooth() = Car.onSource {
        val problem = try {
            if (go(BLUETOOTH)) null else "没连上页面管理"
        } catch (e: RemoteException) {
            "$e"
        } catch (e: RuntimeException) {
            "$e"
        }
        if (problem == null) Logs.core("打开原厂的蓝牙设置") else Logs.warn("打不开原厂的蓝牙设置：$problem")
    }

    /** 请页面管理跳到原厂的这一页。内容照原厂自己跳页时写的。 */
    internal fun go(view: String): Boolean {
        val to = manager ?: return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(API)
            data.writeInt(1)
            data.writeString(view)
            data.writeInt(1)                    // 往前跳
            data.writeInt(0)
            data.writeStringList(emptyList())   // 中间插的页
            data.writeInt(0)
            data.writeByte(0)
            data.writeInt(-1)                   // 哪一层，由它定
            data.writeString("")                // 从哪一页来
            data.writeString("")
            to.transact(GO, data, reply, 0)
            reply.readException()
            return true
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    /** 表里不是现在该有的样子就改。 */
    internal fun push() {
        val to = manager ?: return
        val want = if (!Prefs.on(Prefs.METER_NAME)) STOCK else if (Video.front) NOTHING else US
        if (want == now) return
        try {
            if (write(to, FLOW, want)) now = want else Logs.warn("原厂的页面表里没有我们那一页")
        } catch (e: RemoteException) {
            Logs.warn("改不了原厂的页面表：$e")
        } catch (e: RuntimeException) {
            Logs.warn("改不了原厂的页面表：$e")
        }
    }

    /** 把 [page] 那条写成照抄我们那一条，只有包名可能换成空的。没有我们那一条返回 false。 */
    private fun write(to: IBinder, page: String, want: Int): Boolean {
        val ask = Parcel.obtain()
        val ours = Parcel.obtain()
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(API)
            data.writeString(page)
            if (want == STOCK) data.writeInt(0) else {
                ask.writeInterfaceToken(API)
                ask.writeString(OURS)
                to.transact(GET, ask, ours, 0)
                ours.readException()
                if (ours.readInt() == 0) return false
                data.writeInt(1)
                data.writeString(ours.readString())     // 页名
                data.writeString(ours.readString())     // 屏幕
                val us = ours.readString()
                data.writeString(if (want == US) us else "")
                data.appendFrom(ours, ours.dataPosition(), ours.dataAvail())
            }
            to.transact(SET, data, reply, 0)
            reply.readException()
            return true
        } finally {
            ask.recycle()
            ours.recycle()
            data.recycle()
            reply.recycle()
        }
    }
}
