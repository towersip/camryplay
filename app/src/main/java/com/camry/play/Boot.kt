package com.camry.play

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 自己打开我们的界面：车机上电后（设置里的「开机自启」），用户切到爱趣听时（「仪表音源名」，见 [flow]）。
 *
 * 上电：只靠收系统的通知，不往系统里放任何东西。
 *
 * 车机平时上电是恢复内存快照，不是重新开机。实测（2026-12-23）上电 1 秒后系统会专门给我们这个包名发一条
 * 「开机完成」；先锋上电时发的 [RESUME] 留作后备，它要排队，晚得多。
 * 开关关着时这个接收器是停用的，系统不会为它起我们的进程。
 *
 * 原厂桌面在上电 1 秒时也请求到前面来，要等警告画面摆好才轮到它，实测是我们收到通知后 1.1 秒多一点。
 * 所以先让它这一次叫不出来（[FlowPage.hold]），再打开我们的界面，几秒后还原；桌面本来就在我们下面，按桌面键照常回去。
 * 没挡成就等它出来以后再打开，不然会被它盖住。连接不等这个：热点、蓝牙、有线在进程起来时就开始了，见 [App]。
 */
class Boot : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != RESUME && action != Intent.ACTION_BOOT_COMPLETED) return
        if (!Prefs.on(Prefs.AUTO_START)) return
        // 同一次上电的另一条配对通知（BOOT_COMPLETED + RESUME）在 60 秒内去重；
        // 若是短时熄火再上电收到同一种通知（且超过 5 秒防抖），按新一次上电放行
        val elapsed = since()
        if (elapsed in 0 until (if (action == openedAction) REPEAT_MS else SAME_MS)) return
        val cycle = synchronized(cycleLock) {
            openedAt = SystemClock.elapsedRealtime()
            openedAction = action
            home = false
            ++generation
        }
        Startup.mark("收到上电通知")
        val app = context.applicationContext
        Wired.check(app)
        val main = Handler(Looper.getMainLooper())
        // 等待期间用户可能关闭调试模式、开机 adb 或自启，切换 USB 前再确认一次。
        if (bootAdbEnabled()) main.postDelayed({
            if (generation == cycle && bootAdbEnabled()) openAdb()
        }, ADB_MS)
        var done = false        // 只在主线程上动
        fun go(how: String) {
            if (done || generation != cycle) return
            done = true
            if (!Video.front && Prefs.on(Prefs.AUTO_START)) open(app, "车机上电，自动打开（${intent.action?.substringAfterLast('.')}，$how）")
        }
        FlowPage.hold { main.post { go("挡住了原厂桌面") } }
        main.postDelayed({ go("没挡住原厂桌面") }, AFTER_HOME_MS)
        main.postDelayed({ if (generation == cycle) FlowPage.release() }, HOLD_MS)
    }

    companion object {
        const val RESUME = "jp.pioneer.ceam.EXTEND_ACTION_RESUME"

        /** 怎么打开 adb，测试里换成假的。 */
        internal var adb: () -> String? = Root::adb

        /** 刚上电时车机最忙，热点约 7 秒才起来，出画面约 11 秒（真断电实测）：等这么久再把口子切到 adb，只切一次。 */
        internal const val ADB_MS = 15_000L

        private fun bootAdbEnabled() = Prefs.debugPageEnabled && Prefs.on(Prefs.BOOT_ADB) && Prefs.on(Prefs.AUTO_START)

        /** 重启后 USB 口会回到接 U 盘、手机，电脑连不上，所以替用户切过去。有线正用着就不切：切过去手机就断了。 */
        private fun openAdb() {
            if (Wired.busy) return Logs.core("正在用有线，上电后不切 adb")
            Thread({
                val why = adb()
                if (why == null) Logs.core("上电后已把 USB 口切到 adb") else Logs.warn("上电后没能打开 adb：$why")
            }, "adb").start()
        }

        /** 两条配对通知隔这么久以内算同一次上电。 */
        private const val SAME_MS = 60_000L

        /** 同一种通知的短时防抖窗口：超过后视为短时熄火再上电，照常自启。 */
        private const val REPEAT_MS = 5_000L

        /** 没挡住原厂桌面的话，收到上电通知后等这么久再打开界面，让它先出来。 */
        internal const val AFTER_HOME_MS = 1_300L

        /** 挡这么久就还原，这期间按桌面键没有反应。覆盖开机警告画面自动消失的窗口。 */
        internal const val HOLD_MS = 6_500L

        /** 桌面万一来得比我们晚，还是会盖上来。过了这段时间桌面再出来，就是用户按的。 */
        internal const val HOME_MS = 15_000L

        /** 开机后这段时间内若在后台连上了 CarPlay，允许主动切回前台投屏。 */
        private const val BOOT_CAST_MS = 30_000L
        /** 去掉末尾空格，同时匹配燃油 819B（MM_07_02_01）和混动 813B（MM_07_02_01_813）。 */
        private const val HOME = "ceam.home/.screens.screen.MM_07_02_01"

        /**
         * 收到上电通知的时刻。用开机计时，不用钟表：上电后几秒到几十秒钟表才对准，一跳十几个小时（2026-12-27 实车，被盖住后没回来）。
         * 恢复快照后开机计时会回到过去，但每次上电我们都是新起的进程，这里是 0。
         */
        @Volatile
        private var openedAt = 0L

        /** 上一次触发自启的广播动作，用于区分同一次上电的配对广播与短时熄火再上电。 */
        @Volatile
        private var openedAction = ""

        /** 同一进程短时再次上电，上一轮排队的任务随即失效。只在主线程递增。 */
        @Volatile private var generation = 0L
        private val cycleLock = Any()

        /** 每次上电只回来一次。 */
        @Volatile
        private var home = false

        /** 现在最上面是不是这个页面。应用自己查不到别人的页面，要 root。测试里换成假的。 */
        internal var showing: (String) -> Boolean = { Root.run("dumpsys activity activities | grep mResumedActivity | grep -qF '$it'") == null }

        private fun since() = if (openedAt == 0L) -1 else SystemClock.elapsedRealtime() - openedAt

        /** 是否仍处于开机自启后的首连窗口期。 */
        internal fun booting(): Boolean = since() in 0 until BOOT_CAST_MS

        /** 界面被盖住了。刚上电时看一眼是谁盖的；平时什么都不做。在主线程调。 */
        fun left(context: Context) {
            if (since() !in 0 until HOME_MS || home) return
            val app = context.applicationContext
            val cycle = generation
            Thread({ look(app, 600, cycle) }, "boot").start()
        }

        /** 只有原厂桌面自己启动才回来。马上看一次，页面切换要一点时间，一共看三次。上电后弹的 4G 激活页归 [SimPage] 管。 */
        internal fun look(app: Context, wait: Long, cycle: Long = generation) {
            for (i in 0 until 3) {
                if (i > 0) Thread.sleep(wait)
                if (cycle != generation || Video.front || home || !Prefs.on(Prefs.AUTO_START)) return
                if (showing(HOME)) {
                    // 原厂查询可能阻塞。恢复前台、再次上电和多次 onPause 都可能发生在等待期间。
                    synchronized(cycleLock) {
                        if (cycle != generation || Video.front || home || since() !in 0 until HOME_MS ||
                            !Prefs.on(Prefs.AUTO_START)) return
                        home = true
                    }
                    return open(app, "原厂桌面启动时盖住了我们，回到前台")
                }
            }
        }

        /**
         * 切到爱趣听后可能盖住我们的。爱趣听自己：[FlowPage] 已经不让它出来，那张表没写成时还会。
         * 原厂桌面（819B 和 813B 的页名开头一样）：音源掉到「关」时，前面要是原厂的收音机、蓝牙音乐页，它就把桌面叫出来。
         */
        private val COVERS = arrayOf("com.tencent.wecarflow/" to "爱趣听", "ceam.home/.screens.screen.MM_07_02_01" to "原厂桌面")
        private val MAPS = arrayOf("com.tencent.wecarnavi/", "com.autonavi.amapauto/")

        /** 正在处理一次「切到爱趣听」。仪表和音源的两个通知可能挨着来，只算一次。 */
        private val picked = AtomicBoolean()

        /** 用户切到了爱趣听：「仪表音源名」开着、我们不在前台，就打开，不管在不在投屏。哪个线程都能调。 */
        fun flow(context: Context) {
            if (!Prefs.on(Prefs.METER_NAME) || Video.front || !picked.compareAndSet(false, true)) return
            val app = context.applicationContext
            Thread({
                try {
                    follow(app, 600)
                } finally {
                    picked.set(false)
                }
            }, "flow").start()
        }

        /**
         * 车机自带地图在前台时不动，和原厂一样。随后不到两秒里被 [COVERS] 盖住就回来，每种只回来一次。
         * 用户正好在这时候自己按桌面，也会被拉回来一次。
         */
        internal fun follow(app: Context, wait: Long) {
            if (MAPS.any { showing(it) }) return
            open(app, "切到了爱趣听，自动打开")
            val left = COVERS.toMutableList()
            for (i in 0 until 3) {
                Thread.sleep(wait)
                if (Video.front) continue
                val by = left.find { showing(it.first) } ?: continue
                left.remove(by)
                open(app, "${by.second}盖住了我们，回到前台")
            }
        }

        private fun open(context: Context, why: String) {
            Logs.core(why)
            try {
                context.startActivity(
                    Intent(context, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
                )
            } catch (e: RuntimeException) {
                Logs.warn("系统未能打开界面：${e.message}")
            }
        }

        /** 让接收器跟着「开机自启」开关走。系统记着这个状态，卸载时一起清掉。 */
        fun sync(context: Context) {
            val pm = context.packageManager
            val me = ComponentName(context, Boot::class.java)
            val want = if (Prefs.on(Prefs.AUTO_START)) PackageManager.COMPONENT_ENABLED_STATE_DEFAULT else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            if (pm.getComponentEnabledSetting(me) != want) pm.setComponentEnabledSetting(me, want, PackageManager.DONT_KILL_APP)
        }
    }
}
