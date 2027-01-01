package com.camry.play

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper

/**
 * 车机自带的三个应用，用户可以选择禁用，给投屏让出处理器和内存。默认不动它们。
 *
 * 改别的应用的只有这里和下面的 [SimPage]、[WifiMode]，都是用户要求的。禁用由系统记着，断电以后还在，不然上电时它们照样启动；
 * 我们被卸载时也还在，所以要先取消禁用再卸载。忘了的话重新装上，开关会照系统里的实际情况显示，再关掉就行。
 * 恢复用 default-state：回到出厂时的「没人动过」，不是「被人启用」。
 */
internal enum class Stock(val pref: Pref, private val label: String, private val pkg: String) {
    SPEECH(Prefs.NO_SPEECH, "腾讯语音", "com.tencent.wecarspeech"),
    FLOW(Prefs.NO_FLOW, "爱趣听", "com.tencent.wecarflow"),
    WECHAT(Prefs.NO_WECHAT, "车机微信", "com.tencent.mm");

    /** 让设置跟系统里的实际情况一致。 */
    fun read(context: Context) {
        Prefs[pref] = if (disabled(context)) 1 else 0
    }

    /** 后台线程安全查询当前系统是否已禁用，不触发 Prefs 回调。 */
    internal fun isDisabled(context: Context): Boolean = disabled(context)

    /** 开关动了。[failed] 在主线程上告诉界面：没弄成，开关已经拨回去了，要重画。 */
    fun sync(context: Context, failed: () -> Unit) {
        val app = context.applicationContext
        Thread({ if (!apply(app)) Handler(Looper.getMainLooper()).post { read(app); failed() } }, "stock").start()
    }

    /** 命令要一两秒，连着拨几下也一条一条来，每次都看开关最后停在哪。没弄成回 false。 */
    @Synchronized
    internal fun apply(context: Context): Boolean {
        val want = Prefs.on(pref)
        if (disabled(context) == want) return true
        val why = root(if (want) "pm disable-user --user 0 $pkg" else "pm default-state --user 0 $pkg")
        val ok = disabled(context) == want
        val what = if (want) "禁用" else "恢复"
        if (ok) Logs.core("${label}已$what") else Logs.warn("${label}没能$what：${why ?: "系统没有改过来"}")
        return ok
    }

    private fun disabled(context: Context) = try {
        !context.packageManager.getApplicationInfo(pkg, 0).enabled
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    companion object {
        /** 测试里换成假的。 */
        internal var root: (String) -> String? = Root::run
    }
}

/**
 * 上电约 25 秒后原厂弹的「网络异常！请激活4G流量」，过 3 秒它自己再转到微信扫码实名认证。用户可以选择不要它弹。
 *
 * 弹不弹由系统界面 sysview 看流量卡的状态：先联网问，问不到就用自己上次存的，没存过当成 2（没激活）；3 是已激活，不弹。
 * 没激活的卡也能连上那台服务器（台架实测，上电 27 秒问到 2），所以要两样一起做：
 *
 * - 替它存成 3。它已经存着 3 或 6（也不弹）就不动。我们存的写成一行，它自己存的分好几行，关开关时靠这个认出是我们的，
 *   删掉就等于没存过。和上面一样断电、卸载以后还在，要先关掉再卸载。
 * - 不让车机查到 ctms5g.com 的地址，它问不到就用存的。防火墙规则在内存里，断电就没了，所以每次启动都要加，
 *   要开着「开机自启」才赶得上。开关开着时，微信实名页也查不到状态，要激活流量得先关掉。
 */
internal object SimPage {
    private const val FILE = "/data/data/jp.pioneer.ceam.sysview/shared_prefs/KingCardStatus.xml"
    private const val OURS = "<map><int name=\"status\" value=\"3\" /></map>"
    private const val RULE = "OUTPUT -p udp --dport 53 -m string --algo bm --string ctms5g -j REJECT"
    internal const val HIDE = "{ grep -q 'value=\"[36]\"' $FILE || { echo '$OURS' >$FILE && chown system:system $FILE && chmod 660 $FILE; }; } && " +
        "for t in iptables ip6tables; do \$t -w -C $RULE || \$t -w -I $RULE || exit 1; done"
    internal const val SHOW = "for t in iptables ip6tables; do \$t -w -D $RULE; done; ! grep -q '^<map><int' $FILE || rm $FILE"

    fun start(delayMs: Long = 0L) {
        if (!Prefs.on(Prefs.NO_SIM_PAGE)) return
        val go = Runnable {
            if (Prefs.on(Prefs.NO_SIM_PAGE)) Thread({ apply() }, "simpage").apply { isDaemon = true }.start()
        }
        if (delayMs > 0L) Handler(Looper.getMainLooper()).postDelayed(go, delayMs) else go.run()
    }

    /** 这一次是我们自己把开关拨回去的，不用再执行。只在主线程上用。 */
    private var undoing = false

    /** 开关动了，在主线程调。[failed] 告诉界面：没弄成，开关已经拨回去了，要重画。 */
    fun sync(failed: () -> Unit) {
        if (undoing) return
        val want = Prefs[Prefs.NO_SIM_PAGE]
        Thread({
            if (!apply()) Handler(Looper.getMainLooper()).post {
                if (Prefs[Prefs.NO_SIM_PAGE] == want) {
                    undoing = true
                    Prefs[Prefs.NO_SIM_PAGE] = 1 - want
                    undoing = false
                    failed()
                }
            }
        }, "simpage").start()
    }

    /** 连着拨几下也一条一条来，每次都看开关最后停在哪。没弄成回 false。 */
    @Synchronized
    internal fun apply(): Boolean {
        val hide = Prefs.on(Prefs.NO_SIM_PAGE)
        val why = Stock.root(if (hide) HIDE else SHOW)
        val what = if (hide) "屏蔽" else "恢复"
        if (why == null) Logs.core("4G 激活页已$what") else Logs.warn("4G 激活页没能$what：$why")
        return why == null
    }
}

/**
 * 车机自己记着上电后联网方式是什么：0 关，1 Wi-Fi，2 热点。只有 1 我们能用（台架实测）：
 * 记的是 0，原厂上电十几秒后把 Wi-Fi 关掉；记的是 2，原厂开它自己的热点，Wi-Fi 也跟着被关。我们的热点就没了。
 * 在原厂设置里关过 Wi-Fi、开过热点，装过别的投屏软件，都可能留下 0 或 2。
 *
 * 启动时只读不改。不是 1 的话连接页说明原因，用户点了才改成 1：和在原厂设置里打开 Wi-Fi 一样，
 * 是用户自己的选择，以后不用还原。原厂每次上电只看一次，所以改完把 Wi-Fi 再打开，这一次上电也能用。
 */
internal object WifiMode {
    private const val WIFI = 1

    /** 测试里换成假的。读不出回 -1；车机上没有这套类库会抛错。 */
    internal var read: () -> Int = { Pioneer.wifiMode() }
    internal var write: (Int) -> Boolean = { Pioneer.wifiMode(it) }

    /** 车机记的不是 Wi-Fi 时是它的叫法（关、热点），否则是空的。 */
    @Volatile
    var wrong = ""
        private set

    /** [wrong] 变了，在主线程上叫。连接页用。 */
    var onChange: Runnable? = null

    fun start() {
        Thread({ check() }, "wifimode").start()
    }

    internal fun check() {
        val now = try {
            read()
        } catch (e: Throwable) {
            -1
        }
        wrong = if (now == 0) "关" else if (now == 2) "热点" else ""
        if (wrong.isEmpty()) return             // 读不出也当没事：不拿猜的去提示用户
        Logs.warn("车机的 Wi-Fi 设成了「$wrong」，上电后原厂会把 Wi-Fi 关掉")
        Handler(Looper.getMainLooper()).post { onChange?.run() }
    }

    /** 用户点了「改成 Wi-Fi」。 */
    fun fix() {
        Thread({
            val ok = try {
                write(WIFI)
            } catch (e: Throwable) {
                false
            }
            if (ok) {
                wrong = ""
                Logs.core("车机的 Wi-Fi 设置已改成 Wi-Fi")
                Hotspot.retry(false)
            } else Logs.warn("车机的 Wi-Fi 设置没改成")
            Handler(Looper.getMainLooper()).post { onChange?.run() }
        }, "wifimode").start()
    }
}
