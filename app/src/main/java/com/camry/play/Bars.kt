package com.camry.play

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException

/**
 * 车机底部那条悬浮快捷条（屏幕底部中间的拉手）。它不是系统导航栏，标准的全屏标志管不了它。
 *
 * 车机的「画面管理」服务（任何应用都能绑）给每个画面记着一份属性，其中一项是「底栏的状态」，
 * 系统界面照最上面那个画面的这一项来显示或隐藏快捷条。我们只改自己这个画面的这一项：
 * 改的是那个服务内存里的记录，重启即还原；别的画面不受影响，切到别的画面时快捷条照旧。
 *
 * 只在设置变了、或者界面回到前台时做一次；调用都在临时起的一条线程上，不在主线程。
 */
internal object Bars : ServiceConnection {
    private const val PACKAGE = "jp.pioneer.ceam.carmodeservice"
    private const val ACTION = "jp.pioneer.ceam.carmodeservice.ICarModeService"
    private const val NAME = "jp.pioneer.ceam.carmodeservice.ICarModeStub"

    // 那个服务的几个调用编号
    private const val GET_VIEW = 6
    private const val SET_VIEW = 8
    private const val REFRESH = 29
    private const val TOP_VIEWS = 30

    /**
     * 一个画面的属性在包里依次是字符串（s）还是整数（i）。
     * 第 2 个（从 0 数）是包名，第 13 个是底栏状态：0 隐藏，1 显示，-1 跟着下面的画面。
     */
    internal const val SHAPE = "sssssiiiisisiisiii"
    internal const val AT_PACKAGE = 2
    internal const val AT_BOTTOM = 13
    internal const val NOT_ON_TOP = "最上面的画面里没有我们的"

    @Volatile private var service: IBinder? = null
    /** 我们的画面在车机那里叫什么。找到一次就记住。 */
    @Volatile internal var mine: String? = null
    @Volatile private var show = true
    @Volatile private var shown = -1
    private var bound = false
    @Volatile private var pkg = ""
    private val queueLock = Any()
    private var workerRunning = false
    private var dirty = false

    /** 底栏要不要显示。主线程调，要在我们的界面在最上面的时候调（那时才认得出哪个画面是我们的）。 */
    fun bottom(context: Context, on: Boolean) {
        show = on
        val app = context.applicationContext
        pkg = app.packageName
        if (service != null) {
            enqueue()
        } else if (!bound) {
            bound = try {
                app.bindService(Intent(ACTION).setPackage(PACKAGE), this, Context.BIND_AUTO_CREATE)
            } catch (e: SecurityException) {
                false
            }
            if (!bound) Logs.warn("车机上没有画面管理服务，底栏的开关不起作用")
        }
    }

    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
        service = binder ?: return
        enqueue()
    }

    override fun onServiceDisconnected(name: ComponentName?) {
        // 那个服务重启了：它记的东西都没了，下次再设一遍
        service = null
        mine = null
        shown = -1
    }

    /** 串行执行底栏更新，合并连续切换，杜绝多线程乱序覆盖 shown。 */
    private fun enqueue() {
        synchronized(queueLock) {
            if (workerRunning) {
                // 上一次写入可能还没返回，即使和 shown 相同也要重新核对。
                dirty = true
                return
            }
            if (shown == (if (show) 1 else 0)) return
            workerRunning = true
        }
        Thread({
            while (true) {
                push()
                synchronized(queueLock) {
                    if (!dirty) {
                        workerRunning = false
                        return@Thread
                    }
                    dirty = false
                }
            }
        }, "bars").apply { isDaemon = true }.start()
    }

    private fun push() {
        val s = service ?: return
        val want = if (show) 1 else 0
        if (shown == want) return
        try {
            // 界面刚到前台时，车机那边可能还没把我们的画面换到最上面：等一下再找，最多等一秒半
            var problem: String? = null
            for (i in 0 until 6) {
                if ((if (show) 1 else 0) != want) return
                problem = set(pkg, want) { code, fill, read -> call(s, code, fill, read) }
                if (problem != NOT_ON_TOP) break
                Thread.sleep(300)
            }
            if (problem == null) shown = want else Logs.warn("底栏的开关没生效：$problem")
        } catch (e: InterruptedException) {
            return
        } catch (e: RemoteException) {
            Logs.warn("底栏的开关没生效：画面管理服务没有应答")
        } catch (e: RuntimeException) {
            Logs.warn("底栏的开关没生效：${e.message}")
        }
    }

    /** 找到我们的画面，把它的底栏状态改成 [want]，让系统界面照新的刷一次。null 是成了，否则是原因。 */
    internal fun set(pkg: String, want: Int, call: (Int, ((Parcel) -> Unit)?, (Parcel) -> Unit) -> Unit): String? {
        val text = arrayOfNulls<String>(SHAPE.length)
        val number = IntArray(SHAPE.length)
        var id = mine
        if (id == null) {
            // 我们的画面叫什么是车机起的：在最上面的几个画面里找包名是我们的那个
            var tops: List<String> = emptyList()
            call(TOP_VIEWS, null) { tops = it.createStringArrayList() ?: emptyList() }
            for (t in tops) {
                if (!view(t, text, number, call) || text[AT_PACKAGE] != pkg) continue
                id = t
                break
            }
            id ?: return NOT_ON_TOP
            mine = id
        } else if (!view(id, text, number, call)) {
            mine = null
            return "画面的属性读不到"
        }
        if (number[AT_BOTTOM] != want) {
            number[AT_BOTTOM] = want
            call(SET_VIEW, { p ->
                p.writeString(id)
                p.writeInt(1)
                for (i in SHAPE.indices) if (SHAPE[i] == 's') p.writeString(text[i]) else p.writeInt(number[i])
            }) {}
        }
        call(REFRESH, null) {}
        return null
    }

    private fun view(id: String, text: Array<String?>, number: IntArray, call: (Int, ((Parcel) -> Unit)?, (Parcel) -> Unit) -> Unit): Boolean {
        var found = false
        call(GET_VIEW, { it.writeString(id) }) { r ->
            if (r.readInt() == 0) return@call
            for (i in SHAPE.indices) if (SHAPE[i] == 's') text[i] = r.readString() else number[i] = r.readInt()
            found = true
        }
        return found
    }

    private fun call(to: IBinder, code: Int, fill: ((Parcel) -> Unit)?, read: (Parcel) -> Unit) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(NAME)
            fill?.invoke(data)
            if (!to.transact(code, data, reply, 0)) throw RemoteException()
            reply.readException()
            read(reply)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }
}
