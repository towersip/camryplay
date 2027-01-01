package com.camry.play

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.camry.play.update.Updater
import java.io.File

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Startup.begin()
        // 抢在所有耗时初始化前先绑定 MCarModeService，尽量让 Boot.onReceive 到达时已完成连接、立刻拦下原厂桌面
        FlowPage.start(this)
        Prefs.init(this)
        Session.load()
        Logs.verbose = Prefs.on(Prefs.DEBUG)
        Logs.start(File(filesDir, "logs"))
        Logs.core("CamryPlay ${BuildConfig.VERSION_NAME} 启动")
        Car.night = Prefs.on(Prefs.NIGHT)   // 车机那头还没答复之前，先当作和上次一样
        // 鉴权芯片命中缓存时（0xAA00 已 0ms 就绪），把 chmod / I2C 探测错后，避免开机瞬间与热点/蓝牙争抢单通道 Root 服务
        Chip.start(this, deferIfCachedMs = 2_000L)
        // 串口拨号仍由 Cast.ready 和 Hotspot.started 把关，先让系统开 Wi-Fi、查找蓝牙服务。
        Wired.watch(this)       // 排在热点前面：插着 iPhone 的话热点要让它，见 [Wired.connecting]
        Hotspot.start(this)
        Bluetooth.start(this)
        // 车辆侧先锋类库（5 套 .so + 10 次同步 commit 写盘）与仪表/Wi-Fi检测/更新检查不挡首帧，
        // 延后到首页首帧绘制完成后立刻拉起（若未打开界面则 1.5~2.5 秒后兜底执行）
        Car.start(this, connectDelayMs = 1_500L)
        Meter.start(this, deferSync = true)
        Cast.start(this)
        Startup.onUiReady(fallbackDelayMs = 2_500L) {
            Chip.wake()
            Car.connectNow()
            Meter.settleStartup()
            WifiMode.start()
            Updater.start(this)
        }
        // 原厂 4G 激活页上电约 25 秒才弹：延后 12 秒再加防火墙规则，避免开机瞬间与热点抢 iptables -w 与 root 通道
        SimPage.start(12_000L)
        Startup.mark("应用初始化完成")
    }
}

/** 各线程共用同一个单调时钟。上电恢复快照后系统运行时间不等于这次启动用时。 */
internal object Startup {
    @Volatile private var began = -1L
    @Volatile private var uiReady = false
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val afterUi = ArrayList<Deferred>()
    private val marked = HashSet<String>()

    /** 每次登记独立计时。超时只放行自己，不能替首页发出绘制完成信号。 */
    private class Deferred(val task: Runnable) : Runnable {
        override fun run() {
            if (synchronized(lock) { afterUi.remove(this) }) task.run()
        }
    }

    val isUiReady: Boolean get() = uiReady

    fun begin() {
        began = SystemClock.elapsedRealtime()
        synchronized(lock) {
            uiReady = false
            afterUi.clear()
            marked.clear()
        }
    }

    fun mark(event: String) {
        val start = began
        if (start < 0) return
        val elapsed = SystemClock.elapsedRealtime() - start
        if (elapsed in 0..90_000L) Logs.core("应用启动后 $elapsed 毫秒，$event")
    }

    /** 本次启动仅记录一次的里程碑，避免切页或重建界面重复刷日志。 */
    fun markOnce(event: String) {
        val first = synchronized(lock) { marked.add(event) }
        if (first) mark(event)
    }

    /**
     * 登记在首页首帧绘制完成后执行的非关键初始化；若进程仅后台运行未打开界面，
     * 在 [fallbackDelayMs] 毫秒后兜底放行，保证所有模块都能启动。
     */
    fun onUiReady(fallbackDelayMs: Long, task: Runnable) {
        synchronized(lock) {
            if (uiReady) {
                main.post(task)
            } else {
                val pending = Deferred(task)
                afterUi.add(pending)
                if (fallbackDelayMs > 0L) main.postDelayed(pending, fallbackDelayMs)
            }
        }
    }

    /** 首页首帧已经完成绘制：立刻放行延后的初始化任务。 */
    fun signalUiReady() {
        markOnce("首页首帧绘制完成")
        val pending = synchronized(lock) {
            if (uiReady) return
            uiReady = true
            ArrayList(afterUi).also { afterUi.clear() }
        }
        for (entry in pending) {
            main.removeCallbacks(entry)
            entry.task.run()
        }
    }

    @Synchronized fun firstFrame() {
        mark("首帧已送显示")
        began = -1L
    }
}
