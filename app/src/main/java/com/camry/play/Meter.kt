package com.camry.play

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.IOException
import java.util.ArrayDeque

/**
 * 投屏时改原厂程序的内存，让仪表照我们的显示。两件事各有开关，互不相干，下面先说媒体页，再说导航。
 *
 * 仪表服务把名字和图标写死成爱趣听的，也不显示专辑，类库改不了，只能改它的内存（`meter.c`）。
 * 设置里默认关，关着就什么都不动。打开后投屏开始时改，结束时改回去。改之前在 [Undo] 里记一笔：app 半路没了，下次启动先改回去。
 * 只动内存，仪表服务或车机重启就回到原样。
 *
 * 导航：高德和腾讯地图都经过原厂的 ThirdPartyService 写仪表和 HUD，会盖掉手机的。「屏蔽车机导航」打开后，
 * 投屏时在它的进程里拦下，规矩和上面一样。我们自己直接发给仪表服务，不经过它。原厂的指南针走同一条路，也会停。
 *
 * 命令在自己的短线程上跑，一条一条来，每次都看现在要不要，所以连着断开又连上也不会乱。
 */
@SuppressLint("StaticFieldLeak")   // 存的是 Application
internal object Meter {
    /** 图标编号的上限。原厂用的：1 AM、2 FM、9 USB 和 iPod、11 蓝牙、15 AUX、16 爱趣听。 */
    const val ICONS = 20

    private const val RUN = "/data/data/" + BuildConfig.APPLICATION_ID + "/files/run"
    private const val BIN = "/data/data/" + BuildConfig.APPLICATION_ID + "/lib/libmeter.so"

    /** 测试里换成假的。 */
    internal var root: (String) -> String? = Root::run

    /** 给调试页看：第一个字符 + 正常、- 异常、? 还没做。 */
    @Volatile var state = "?没有改"; private set

    private val main = Handler(Looper.getMainLooper())
    private val queue = ArrayDeque<(String?) -> Unit>()
    private var running = false
    private var synced = false
    private lateinit var app: Context
    @Volatile private var casting = false
    @Volatile private var testing = false

    /** 调试页轮播时临时用的图标，-1 是用设置里的。 */
    @Volatile var trial = -1

    /** 投屏中途拨了开关：马上生效。 */
    private val changed: (Pref) -> Unit = {
        if (casting && (it === Prefs.METER_NAME || it === Prefs.METER_ICON || it === Prefs.METER_TRACK)) sync { Cast.trackAgain() }
        if (casting && it === Prefs.PHONE_NAVI) sync {}
    }

    /** app 启动时在主线程调一次。[deferSync] 为真时延后清理上次残留，避免开机瞬间与首帧争抢 I/O。 */
    fun start(context: Context, deferSync: Boolean = false) {
        app = context.applicationContext
        synchronized(queue) { synced = false }
        Prefs.unlisten(changed)
        Prefs.listen(changed)
        if (!deferSync) sync {}                               // 上次没改回去的
    }

    /** 首页首帧画完后补跑开机残留检查；若投屏或调试此前已触发同步则跳过，避免重复执行。 */
    fun settleStartup() {
        if (!::app.isInitialized) return
        val skip = synchronized(queue) { synced }
        if (!skip) sync {}
    }

    /** 投屏开始、结束。[done] 在主线程上：改完了，曲目该重发或者清掉了。 */
    fun cast(on: Boolean, done: () -> Unit) {
        casting = on
        sync { done() }
    }

    /** 调试页在不投屏时试。[done] 在主线程上，没改成给原因。 */
    fun test(on: Boolean, done: (String?) -> Unit) {
        testing = on
        if (!on) trial = -1
        sync(done)
    }

    private fun sync(done: (String?) -> Unit) {
        val start = synchronized(queue) {
            synced = true
            queue.addLast(done)
            if (running) false else {
                running = true
                true
            }
        }
        if (!start) return
        Thread({
            var finished = false
            try {
                while (true) {
                    val cb = synchronized(queue) {
                        if (queue.isEmpty()) {
                            running = false
                            finished = true
                            return@Thread
                        }
                        queue.removeFirst()
                    }
                    navi()
                    val problem = settle()
                    main.post { cb(problem) }
                }
            } finally {
                if (!finished) synchronized(queue) { running = false }
            }
        }, "meter").apply { isDaemon = true }.start()
    }

    /** 让仪表服务变成现在该有的样子。null 是成了或者不用动，否则是原因。 */
    @Synchronized
    internal fun settle(): String? {
        val undo = Undo.of(app)
        val want = Prefs.on(Prefs.METER_NAME) && (testing || casting && Prefs.on(Prefs.METER_TRACK))
        val noted = undo.noted(Undo.METER) >= 0
        if (!want && !noted) return null
        if (want && !noted && !undo.note(Undo.METER, 1)) return "记不下要还原的东西"
        val line = run(if (want) "apply ${(if (trial >= 0) trial else Prefs[Prefs.METER_ICON]).coerceIn(0, ICONS)} 1" else "revert")
        val ok = line.startsWith("ok ")
        // 不认识的仪表服务：什么都没动过，不用还原
        if (ok && !want || line.startsWith("none ")) undo.done(Undo.METER)
        val why = if (ok) null else line.substringAfter(' ')
        state = if (why != null) "-$why" else if (want) "+已改成 CarPlay" else "?没有改"
        if (ok) Car.sendSources()
        // 内存改回去了，仪表上画着的还是旧的，要再发一次才会重画
        if (ok && !want) main.post { Cast.redraw() }
        if (why == null) Logs.core(if (want) "仪表媒体页改成了 CarPlay" else "仪表媒体页改回了原样")
        else Logs.warn("仪表媒体页没${if (want) "改成" else "改回去"}：$why")
        return why
    }

    /** 让车机地图的导航该拦就拦、该放就放。 */
    @Synchronized
    private fun navi() {
        val undo = Undo.of(app)
        val want = casting && Prefs.on(Prefs.PHONE_NAVI)
        val noted = undo.noted(Undo.NAVI) >= 0
        if (!want && !noted) return
        if (!noted && !undo.note(Undo.NAVI, 1)) return Logs.warn("车机导航没拦：记不下要还原的东西")
        val line = run(if (want) "navi on" else "navi off")
        val ok = line.startsWith("ok ")
        if (ok && !want || line.startsWith("none ")) undo.done(Undo.NAVI)
        if (!ok) return Logs.warn("车机导航没${if (want) "拦下" else "放开"}：${line.substringAfter(' ')}")
        Logs.core(if (want) "车机导航已屏蔽" else "车机导航已恢复")
        // 拦之前车机地图写上去的还留在仪表上
        if (want) Car.sendNavi()
    }

    /** 跑一次小程序，返回它的最后一行。root 通道只带得回成没成功，所以那一行写在运行目录里。 */
    private fun run(args: String): String {
        val out = File(File(app.filesDir, "run"), "meter.txt")
        out.parentFile?.mkdirs()
        out.delete()
        val problem = root("cd $RUN || exit 1; $BIN $args > meter.txt 2> /dev/null; r=\$?; chmod 644 meter.txt; exit \$r")
        val line = try {
            out.readLines().lastOrNull().orEmpty()
        } catch (e: IOException) {
            ""
        }
        return line.ifEmpty { "no 程序没有跑起来" + if (problem != null) "（$problem）" else "" }
    }
}
