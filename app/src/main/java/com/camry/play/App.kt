package com.camry.play

import android.app.Application
import android.os.SystemClock
import com.camry.play.update.Updater
import java.io.File

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Startup.begin()
        Prefs.init(this)
        Session.load()
        Logs.verbose = Prefs.on(Prefs.DEBUG)
        Logs.start(File(filesDir, "logs"))
        Logs.core("CamryPlay ${BuildConfig.VERSION_NAME} 启动")
        Car.night = Prefs.on(Prefs.NIGHT)   // 车机那头还没答复之前，先当作和上次一样
        Chip.start(this)
        // 串口拨号仍由 Cast.ready 和 Hotspot.started 把关，先让系统开 Wi-Fi、查找蓝牙服务。
        Wired.watch(this)       // 排在热点前面：插着 iPhone 的话热点要让它，见 [Wired.connecting]
        Hotspot.start(this)
        Bluetooth.start(this)
        Car.start(this)
        Cast.start(this)
        FlowPage.start(this)
        Meter.start(this)
        // 原厂 4G 激活页上电约 25 秒才弹：延后 12 秒再加防火墙规则，避免开机瞬间与热点抢 iptables -w 与 root 通道
        SimPage.start(12_000L)
        WifiMode.start()
        Updater.start(this)
        Startup.mark("应用初始化完成")
    }
}

/** 各线程共用同一个单调时钟。上电恢复快照后系统运行时间不等于这次启动用时。 */
internal object Startup {
    @Volatile private var began = -1L

    fun begin() {
        began = SystemClock.elapsedRealtime()
    }

    fun mark(event: String) {
        val start = began
        if (start < 0) return
        val elapsed = SystemClock.elapsedRealtime() - start
        if (elapsed in 0..90_000L) Logs.core("应用启动后 $elapsed 毫秒，$event")
    }

    @Synchronized fun firstFrame() {
        mark("首帧已送显示")
        began = -1L
    }
}
