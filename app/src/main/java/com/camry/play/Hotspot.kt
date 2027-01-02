package com.camry.play

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** DHCP 发出的一条租约：手机拿到了哪个地址。 */
class Lease(val ip: String, val mac: String, val host: String)

/**
 * CarPlay 用的 Wi-Fi 热点：不走系统热点，用车机自带的 hostapd 加自己的 DHCP。
 *
 * 系统 Wi-Fi 开着不动，网卡驱动和 wlan0 都不碰：在同一块 Wi-Fi 芯片上另建一块虚拟网卡（bcm1），热点跑在它上面。
 * （试过关掉系统 Wi-Fi、自己装驱动拿 wlan0：和系统抢同一个驱动，车机整机重启过两次。）
 *
 * 起来的顺序：防火墙放行、登记成本地网络 → 建网卡 → hostapd → 切到 40 MHz，同时配地址和路由 → DHCP。
 * 退出不用我们管：DHCP 程序握着一条连到 app 的连接，app 一没（退出、崩溃、被杀）它就退出；
 * 起它的那一小段 root 脚本接着把 hostapd 停掉、防火墙规则和路由撤掉、网卡停用，然后自己结束。
 *
 * 那块虚拟网卡建了就不删，停用后留着下次接着用，重启或系统重开 Wi-Fi 时它自己消失。这块芯片的固件有两件事
 * 一做就死（之后约 100 秒系统才发现并重开 Wi-Fi）：删虚拟网卡；已经有一块时再建一块。所以这两件都不做。
 *
 * 要 root 的命令都是下面写死的常量。热点名和密码只进 app 自己目录里的配置文件，不进命令。
 */
object Hotspot {
    /** 车机在热点上的地址。 */
    const val ADDRESS = "192.168.50.1"
    const val FIRST = "192.168.50.2"
    const val POOL = 200
    const val LEASE_SECONDS = 43200

    /** 热点用的虚拟网卡。系统里本来没有，是我们建出来的。 */
    private const val IFACE = "bcm1"
    private const val NET = "/sys/class/net"

    // 运行时的文件都在 app 自己的目录里；DHCP 程序随安装包解在 lib 下
    private const val RUN = "/data/data/" + BuildConfig.APPLICATION_ID + "/files/run"
    private const val DHCP = "/data/data/" + BuildConfig.APPLICATION_ID + "/lib/libdhcp.so"

    /**
     * 让 Wi-Fi 芯片不做扫描、还原。起热点、连手机、投屏时停（[settle]），断开或没连上就还原：一扫描整块芯片就离开热点的信道，声音就断（实测 17 次断音里 16 次紧跟着扫描）。
     * 扫描不只是系统找网，腾讯地图在后台每 16 秒也叫系统扫一次来定位，所以在芯片这一层停。
     * 这时设置里搜不到 Wi-Fi。只改芯片固件的运行状态，系统重开 Wi-Fi、重启就没了。
     */
    internal const val QUIET = "/system/bin/wl -i wlan0 scansuppress 1 > /dev/null 2>&1"
    internal const val RESUME = "/system/bin/wl -i wlan0 scansuppress 0 > /dev/null 2>&1"

    /**
     * 收拾。在 [RUN] 里跑。hostapd 按命令行找（带着我们的配置文件的就是），不靠进程号文件：起不来的那次会把文件删掉，
     * 之前留下的就再也找不到、一直占着网卡。方括号是为了不找到这段脚本自己。停了以后等它真的退出（最多 2 秒；
     * 车机的 pgrep 找不到也返回成功，要看有没有输出，不然每次都等满，刚上电时要 10 秒）；
     * 然后撤掉防火墙放行、路由、地址，把网卡停用（不删，见上）。
     */
    private const val DOWN = "H='[h]ostapd .*$RUN/ap/'; kill $(pgrep -f \"\$H\"); i=0; while [ -n \"$(pgrep -f \"\$H\")\" ] && [ \$i -lt 20 ]; do sleep 0.1; i=$((i+1)); done; " +
        "iptables -w -D INPUT -i $IFACE -j ACCEPT; iptables -w -D OUTPUT -o $IFACE -j ACCEPT; " +
        "ip6tables -w -D INPUT -i $IFACE -j ACCEPT; ip6tables -w -D OUTPUT -o $IFACE -j ACCEPT; " +
        "ndc network route remove local $IFACE 192.168.50.0/24; ndc network route remove local $IFACE fe80::/64; " +
        "ndc network interface remove local $IFACE; ifconfig $IFACE 0.0.0.0; ifconfig $IFACE down; $RESUME"

    /** 这次开机的编号。 */
    private const val BOOT = "/proc/sys/kernel/random/boot_id"

    /**
     * 启动时先跑：上一个进程留下的那段脚本要是还在收拾，等它做完（最多 8 秒）。session 这个文件在、里面又是这次开机的编号，
     * 就是还没做完。是上次开机留下的（车机断电、重启，脚本没来得及删）就不等：那段脚本早没了，实测白等过 8 秒。
     * 也不用收拾：断电后热点、网卡、防火墙的规则都没了，删掉记号就行（刚上电时收拾一遍要 2.3 秒）。
     * 记号里不是编号的（起到一半）留着，照常收拾。
     */
    internal const val WAIT = "cd $RUN || exit 0; B=$(cat $BOOT); i=0; " +
        "while [ \"$(cat session 2>/dev/null)\" = \"\$B\" ] && [ \$i -lt 40 ]; do sleep 0.2; i=$((i+1)); done; " +
        "case \"$(cat session 2>/dev/null)\" in \"\$B\") ;; *-*-*-*-*) rm -f session ;; esac; exit 0"

    /**
     * 当场收拾：起到一半不成；或者一开始等完了 session 还在，说明上次起到一半 app 就没了，或者收拾的脚本被杀了。
     * [PREPARE] 放在旁边的那段还没做完就先等它（最多 8 秒），不然刚收完它又加上。
     */
    internal const val STOP = "cd $RUN || exit 1; i=0; while [ \"$(cat laying 2>/dev/null)\" = \"$(cat $BOOT)\" ] && [ \$i -lt 40 ]; do sleep 0.2; i=$((i+1)); done; " +
        "{ $DOWN; } > /dev/null 2>&1; rm -f session addressed laid laying"

    /**
     * 建热点用的网卡：用博通的 wl 在 wlan0 那块芯片上建一个 AP 网卡（出来叫 wl0.几），改名 bcm1。
     * 已经有了（上次留下的 bcm1，或者建了还没改名的）就接着用，绝不再建第二块。
     * 地址用 wlan0 的地址改掉第一段（02 开头是「本地自定」的地址），每台车机不一样，也不会和 wlan0 撞。
     * 要系统 Wi-Fi 开着（wlan0 在）才建得出来。
     *
     * 从这一步起不让芯片开始新的扫描，手机这时就在连了。正在扫描的话，停扫描这条命令会等它扫完才返回（实测），不用另外等。
     */
    internal const val IFACE_UP = "[ -e $NET/wlan0 ] || exit 1; $QUIET; if [ ! -e $NET/$IFACE ]; then N=; for f in $NET/wl0.*; do [ -e \$f ] && N=\${f##*/}; done; " +
        "if [ -z \"\$N\" ]; then /system/bin/wl -i wlan0 interface_create ap > /dev/null 2>&1; " +
        "i=0; while [ -z \"\$N\" ] && [ \$i -lt 20 ]; do sleep 0.1; i=$((i+1)); for f in $NET/wl0.*; do [ -e \$f ] && N=\${f##*/}; done; done; fi; " +
        "[ -n \"\$N\" ] || exit 1; ip link set \$N down; ip link set \$N name $IFACE || exit 1; fi; " +
        "ifconfig $IFACE down; M=$(cat $NET/wlan0/address); ip link set $IFACE address 02:\${M#*:}; [ -e $NET/$IFACE ]"

    /**
     * 不用等系统 Wi-Fi 的准备：上电时它要开三四秒，趁这时候先做。
     * hostapd 一启动就把自己降成 wifi 用户，读不了 app 的私有文件，所以先把配置抄进一个只有 wifi 用户能进的子目录
     * （还在 app 自己的目录里，别的应用读不到密码）。车机的防火墙默认全拦，在最外层放行我们的网卡（v4、v6 各一套）：
     * 不加在原厂的 CARNET_IN、CARNET_OUT 上，每次上电它会清空那两条链再重填，我们的就没了（2026-12-27 台架证实）。
     * 规则只认名字，网卡还没建也能加。在系统里把它登记成本地网络也一样（不登记的话，回给手机的包会被送去 4G）：
     * 这一条系统要连带改两套防火墙，是配地址那几条里最重的，也放在这里做。
     *
     * 放行和登记刚上电时要两到五秒，放到后台做，不挡着建网卡、起 hostapd；配地址以前再等它（[LAID]）。
     * laying 在（里面是这次开机的编号）是还在做，laid 在是做成了，里面是做完时开机多少秒，写日志用；两个都没有是没做成。
     */
    internal const val PREPARE = "cd $RUN || exit 1; rm -f addressed laid; mkdir -p ap && cp hostapd.conf ap/hostapd.conf && chown -R wifi:wifi ap && chmod 700 ap && " +
        "cat $BOOT > laying && { ( umask 022; iptables -w -I INPUT 1 -i $IFACE -j ACCEPT && iptables -w -I OUTPUT 1 -o $IFACE -j ACCEPT && " +
        "ip6tables -w -I INPUT 1 -i $IFACE -j ACCEPT && ip6tables -w -I OUTPUT 1 -o $IFACE -j ACCEPT && " +
        "ndc network interface add local $IFACE && read U X < /proc/uptime && echo \$U > laid; rm -f laying ) > /dev/null 2>&1 & }"

    /** 等后台的放行和登记做完（最多 10 秒），没做成就是失败。 */
    private const val LAID = "i=0; while [ ! -e laid ] && [ -e laying ] && [ \$i -lt 100 ]; do sleep 0.1; i=$((i+1)); done; [ -e laid ]"

    /**
     * 等系统的网卡出现（最多 6 秒），再等 0.2 秒。系统开 Wi-Fi 时，网卡出来以后还要固定睡 1 秒才报告开好，
     * 这段时间芯片已经能建热点的网卡了（2026-12-27 台架：0.2 秒比 0、0.5、0.6 都好）。
     */
    internal const val EARLY = "i=0; while [ ! -e $NET/wlan0 ]; do [ \$i -lt 60 ] || exit 1; sleep 0.1; i=$((i+1)); done; sleep 0.2"

    /**
     * hostapd 自己转到后台。它的输出进系统日志，不进文件。
     * 5 GHz 也按 20 MHz 起：按 40 MHz 起的话它开播前要自己先扫一遍邻居，芯片停着扫描就起不来（实测 5 次成 0 次），
     * 放开又会撞上车机的扫描，晚两三秒。开播以后再切（[WIDEN]）。
     */
    internal const val HOSTAPD = "/system/bin/hw/hostapd -B $RUN/ap/hostapd.conf > /dev/null 2>&1"

    /** 地址和路由。要登记过，还要 hostapd 起来以后才能配：它会把网卡停一下，路由跟着没了。 */
    private const val ROUTES = "$LAID && ifconfig $IFACE $ADDRESS netmask 255.255.255.0 up && " +
        "ndc network route add local $IFACE 192.168.50.0/24 && ndc network route add local $IFACE fe80::/64"

    /** 配地址和路由。切 40 MHz 的时候已经一起配好了的（留了 addressed 这个记号）就不再配。 */
    internal const val ADDRESS_UP = "cd $RUN || exit 1; if [ -e addressed ]; then rm -f addressed; else $ROUTES; fi"

    /** 等 hostapd 真的开始广播（最多 3 秒）：它转到后台时还没开始，这时就把名称和密码给手机，手机会找不到。 */
    internal const val ON_AIR = "i=0; while [ \"$(cat $NET/$IFACE/operstate)\" != up ]; do [ \$i -lt 30 ] || exit 1; sleep 0.1; i=$((i+1)); done"

    /**
     * 让芯片把 5 GHz 的热点从 20 MHz 换成 40 MHz（149 和 153 信道并着用）。要停一下广播，连着的手机会掉，所以只在起热点时做。
     * 实测从起 hostapd 到换完 0.5 秒，比直接按 40 MHz 起快 0.3 秒。没换成的话还是 20 MHz，照样能用。
     * 两件事不相干，地址和路由趁这时候在旁边一起配，配好了留个记号。
     */
    internal const val WIDEN = "cd $RUN || exit 1; ( $ROUTES && touch addressed ) > /dev/null 2>&1 & B=\$!; $ON_AIR; W=\"/system/bin/wl -i $IFACE\"; { \$W bss down; \$W chanspec 149l; \$W bss up; } > /dev/null 2>&1; \$W chanspec | grep -q 149l; R=$?; wait \$B || R=1; exit \$R"

    /**
     * 手机一直进不来时记下热点当时的样子：hostapd 说了什么、网卡通没通、在哪个信道、国家码、连着谁。
     * 只有出了问题才跑一次。里面没有密码。
     */
    internal const val EXAMINE = "cd $RUN || exit 1; { logcat -d -v time -s hostapd | tail -n 12; echo \"网卡 $(cat $NET/$IFACE/operstate)\"; " +
        "wl -i $IFACE chanspec; wl -i $IFACE country; wl -i $IFACE assoclist; } > hotspot.txt 2>&1; chmod 644 hotspot.txt"

    /**
     * 投屏中系统 Wi-Fi 被关掉时记下来由：有没有谁发过开关命令（what=155656）、系统什么时候停的和起的 Wi-Fi 程序、
     * 是不是那个程序自己断了、驱动报了什么错。只挑这几种行，里面没有 Wi-Fi 的名字和密码。
     * 要两秒，等恢复完了再跑。系统日志不用查：这台车机不记 Wi-Fi 开关。
     */
    internal const val WHY_OFF = "cd $RUN || exit 1; { dumpsys wifi | grep -E 'what=155656|CMD_START_SUPPLICANT|CMD_STOP_SUPPLICANT|SUP_DISCONNECTION' | tail -n 16; " +
        "dmesg | grep brcm | grep -v scan | tail -n 6; } > wifi.txt 2>&1; chmod 644 wifi.txt"

    /** 有没有设备正连着热点：有就成功。没有的话 assoclist 什么都不输出。 */
    internal const val OCCUPIED = "/system/bin/wl -i $IFACE assoclist | grep -q ."

    /** 有手机入网，或者热点起来、停了时调一次，哪条线程都可能。导出页开着时用。 */
    @Volatile
    var onChange: Runnable? = null

    /** 现在有没有手机连着热点。要等 root 通道，不在主线程调。 */
    fun occupied() = up && chip(OCCUPIED) == null

    /** 起 DHCP，它退出以后接着收拾。整段放到后台，root 通道马上返回。 */
    internal const val SERVE = "cd $RUN || exit 1; cat $BOOT > session; ( $DHCP $IFACE $ADDRESS $FIRST $POOL $LEASE_SECONDS dhcp.sock; $DOWN; " +
        "rm -f session ) > /dev/null 2>&1 &"

    /** 热点是否已经起来。 */
    @Volatile
    var up = false
        private set

    /** 已经起来了，或者正在起：系统 Wi-Fi 开着（或正在开），上次留下的也收拾完了，蓝牙可以先去连手机。 */
    @Volatile
    var started = false
        private set

    /** 起不来的原因，给用户看的。空的是没有失败（可能还没开始）。 */
    @Volatile
    var problem = ""
        private set

    /** 调试页那两行。第一个字符是状态，见 [Probe]。 */
    @Volatile
    var state = "?还没起"
        private set

    @Volatile
    var dhcpState = "?还没起"
        private set

    /** 和 DHCP 程序之间的那条连接。只在 hotspot 线程上动。 */
    private var link: DhcpLink? = null

    /** 起热点要碰的外面的东西。测试里换成假的。 */
    internal interface Outside {
        fun root(cmd: String): String?

        /** 开始等 DHCP 程序连上来。 */
        @Throws(IOException::class)
        fun listen(socket: File)

        /** DHCP 程序连上来了没有，最多等 3 秒。 */
        fun joined(): Boolean

        fun hangUp()
    }

    /**
     * app 启动时在主线程调一次。
     *
     * 热点跟着系统 Wi-Fi 走：它开好了就起热点。它被关掉、或者自己出故障重来一遍的时候，驱动会重装，我们的网卡跟着没掉
     * （hostapd 和 DHCP 程序还活着，但已经是空壳）：这时把热点收掉，等它再开好，热点也跟着再起。
     * 这些通知都在 hotspot 这条线程上收，一件做完再收下一件。
     * 系统 Wi-Fi 没开的话替它开一次：这台车机平时就是开着的（原厂在开机约 3 分钟时自己开），我们只是可能比它早一步。
     * 正在连有线的话热点先不起，等它连完（[go]）；系统 Wi-Fi 照样先开着。
     * 投屏中被关掉的话马上再打开，一分钟最多一次：真有谁要关着它，不和它抢。
     */
    fun start(context: Context) {
        val app = context.applicationContext
        val wifi = app.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val handler = Handler(HandlerThread("hotspot").apply { start() }.looper)
        // 系统开 Wi-Fi 期间并行握手、准备热点。手机要等 DHCP 就绪才会收到热点信息。
        fun prewarm() {
            if (up || started || Wired.connecting) return
            asked = true
            started = true
            starting = true
            Bluetooth.proceed()
            val there = try {
                val car = RealCar()
                val why = prepare(File(app.filesDir, "run"), conf(), car)
                val ok = why == null && car.root(EARLY) == null
                Logs.core("热点先准备着：${car.steps}${why ?: "好了"}")
                ok
            } finally {
                starting = false
            }
            // 等网卡的几秒内也可能插上线。保留准备结果，有线结束后复用。
            if (there && !Wired.connecting) bring(app, early = true)
        }
        val follow = Runnable {
            // 看现在的状态，不看通知里带的：排着队的通知可能已经过时
            val now = wifi.wifiState
            val gone = !File("$NET/$IFACE").exists()
            val casting = up && active      // 先记下：网卡可能已经没了，下面会把 up 清掉
            val tornDown = stale || up && gone
            if (tornDown) {
                if (!gone) examine(File(app.filesDir, "run"))
                up = false
                started = false
                state = "-已停"
                dhcpState = "-已停"
                Logs.warn(if (gone) "系统重开了 Wi-Fi，热点跟着重起" else "手机进不来，热点重起一遍")
                link?.close()   // DHCP 程序随之退出，那段 root 脚本把剩下的收掉
                Share.sync(app)
                onChange?.run()
            }
            stale = false
            if (now == WifiManager.WIFI_STATE_ENABLED) {
                if (!up) if (Wired.connecting) Logs.core("正在连有线，热点等它连完再起") else bring(app)
            } else if (now == WifiManager.WIFI_STATE_ENABLING && !asked && !tornDown) {
                prewarm()
            } else if (now == WifiManager.WIFI_STATE_DISABLED || now == WifiManager.WIFI_STATE_UNKNOWN) {
                val since = SystemClock.uptimeMillis() - reopened
                if (since < OPENING_MS) return@Runnable     // 刚发了打开的命令，还没轮到；到时候 [recheck] 再看
                if (casting && since >= REOPEN_MS) {
                    asked = true
                    reopened = SystemClock.uptimeMillis()
                    val sent = wifi.setWifiEnabled(true)
                    Logs.warn("投屏中车机的 Wi-Fi 被关掉了，开机 ${SystemClock.elapsedRealtime() / 1000} 秒，${if (sent) "马上再打开" else "打不开"}")
                    failed(if (sent) "车机的 Wi-Fi 被关掉了，正在重新打开" else "车机的 Wi-Fi 打不开")
                    handler.postDelayed(recheck, OPENING_MS)
                    handler.postDelayed(tellWhy, WHY_MS)
                } else if (!asked) {
                    asked = true
                    Logs.core("系统 Wi-Fi 没开，先把它打开")
                    if (!wifi.setWifiEnabled(true)) failed("车机的 Wi-Fi 打不开")
                    else prewarm()
                } else {
                    // 白准备了：放行的规则撤掉
                    if (ready != null) Root.run(STOP)
                    ready = null
                    failed("车机的 Wi-Fi 没有打开")
                }
            }
        }
        recheck = follow
        // 有线提前结束时也能利用开 Wi-Fi 的剩余时间。尚未开始打开时不判为失败。
        freed = Runnable {
            if (!up && !Wired.connecting) when (wifi.wifiState) {
                WifiManager.WIFI_STATE_ENABLED -> follow.run()
                WifiManager.WIFI_STATE_ENABLING -> prewarm()
            }
        }
        tellWhy = Runnable { record(WHY_OFF, File(app.filesDir, "run/wifi.txt"), "车机 Wi-Fi") }
        again = Runnable {
            asked = false
            if (!up) started = false
            follow.run()
        }
        this.handler = handler
        Startup.mark("开始检查 Wi-Fi")
        Session.listen(onSession)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) = follow.run()
        }
        // 这条通知系统会留一份最近的，注册时补发；一份都没有（还没发过）就自己先看一眼
        if (app.registerReceiver(receiver, IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION), null, handler) == null) handler.post(follow)
    }

    /** 替系统开过一次 Wi-Fi 了。只在 hotspot 线程上用。 */
    private var asked = false

    /** 发出打开的命令后，过这么久还关着才算没打开。系统要先装好驱动才改状态，平时三四秒。 */
    private const val OPENING_MS = 8000L

    /** 投屏中被关掉时，隔这么久才再替它打开一次。 */
    private const val REOPEN_MS = 60_000L

    /** 上次投屏中替它打开是什么时候。只在 hotspot 线程上用。 */
    private var reopened = -REOPEN_MS

    /** 打开的命令发出去一会儿以后，再看一眼开成了没有。 */
    private var recheck = Runnable {}

    /** 被关掉以后过这么久，记下是怎么被关的（[WHY_OFF]）。 */
    private const val WHY_MS = 30_000L
    private var tellWhy = Runnable {}
    private var handler: Handler? = null
    private var again = Runnable {}
    private var freed = Runnable {}

    /** 有线连完了，等着它的热点可以起了。哪条线程都能调。 */
    fun go() {
        handler?.post(freed)
    }

    /** 热点正在执行 prewarm / bring 流程中。 */
    @Volatile
    private var starting = false

    /** 手机一直进不来，要整个重起一遍。 */
    @Volatile
    private var stale = false

    /**
     * 用户点了重试：热点还没起来（且没正在起）就再起一次，系统 Wi-Fi 关着就再开一次；[rebuild] 是起来了也重起一遍。
     * 结果照样通知蓝牙那边（[Bluetooth.proceed]）。哪条线程都能调。
     */
    fun retry(rebuild: Boolean) {
        if (up && !rebuild) return
        if (!rebuild && problem.isEmpty() && starting) return
        problem = ""
        if (rebuild) {
            stale = true
            up = false
            started = false
        }
        handler?.post(again)
    }

    /** 正在连手机的蓝牙串口。 */
    @Volatile
    private var dialing = false

    /** 正在连接或者投着屏，见 [Session]。 */
    @Volatile
    private var active = false

    /** 芯片现在停着扫描。只在 hotspot 线程上用。 */
    private var quiet = false

    /** 停和放开扫描、看有没有手机的命令从这里发。测试里换成假的。 */
    internal var chip: (String) -> String? = Root::run

    private val onSession = Runnable {
        val now = Session.state == Session.CONNECTING || Session.state == Session.CONNECTED
        if (now != active) {
            active = now
            rethink()
        }
    }

    /** 开始连手机的蓝牙串口，或者有结果了。哪条线程都能调。 */
    fun dialing(on: Boolean) {
        if (on == dialing) return
        dialing = on
        rethink()
    }

    /** 要停马上停；要恢复的等一秒，免得串口刚连上、界面还没开始计时的那一下来回开关。 */
    private fun rethink() {
        val h = handler ?: return
        h.removeCallbacks(settle)
        h.postDelayed(settle, if (dialing || active) 0L else 1000L)
    }

    /** 从开始连手机到断开（或没连上）不让芯片扫描，其余时候放开。热点没起来时不管：起的时候会停，收的时候会放开。 */
    private val settle = Runnable {
        val on = dialing || active
        if (!up || on == quiet) return@Runnable
        val why = chip(if (on) QUIET else RESUME)
        if (why == null) quiet = on else Logs.warn("Wi-Fi 扫描没${if (on) "停下" else "恢复"}：$why")
        Logs.v { "Wi-Fi 扫描${if (quiet) "停着" else "开着"}" }
    }

    private fun examine(dir: File) = record(EXAMINE, File(dir, "hotspot.txt"), "热点")

    /** 跑一条把结果写进 [out] 的命令，抄进日志。 */
    private fun record(cmd: String, out: File, what: String) {
        Root.run(cmd)
        try {
            for (l in out.readLines()) if (l.isNotBlank()) Logs.core("$what：$l")
        } catch (e: IOException) {
            Logs.warn("${what}的样子没记下来")
        }
        out.delete()
    }

    private fun failed(why: String) {
        started = false
        problem = why
        Logs.warn("热点起不来：$why")
        Bluetooth.proceed()
    }

    private fun conf() = hostapdConf(IFACE, ssid(), passphrase(), Prefs[Prefs.BAND] == 0)

    /** 真的车机。[steps] 记着每条命令用了多久，刚上电时慢在哪一步靠它看。 */
    private class RealCar : Outside {
        val steps = StringBuilder()

        override fun root(cmd: String): String? {
            val t = SystemClock.uptimeMillis()
            val why = Root.run(cmd)
            val name = when (cmd) {
                WAIT -> "等上次收拾"
                STOP -> "收拾"
                PREPARE -> "准备"
                EARLY -> "等网卡出现"
                IFACE_UP -> "网卡"
                HOSTAPD -> "hostapd"
                WIDEN -> "切 40 MHz"
                ADDRESS_UP -> "地址"
                ON_AIR -> "确认广播"
                else -> "DHCP"
            }
            steps.append(name).append(' ').append(SystemClock.uptimeMillis() - t).append("，")
            return why
        }

        override fun listen(socket: File) {
            link = DhcpLink(socket, {
                Logs.core("手机已入网：${it.ip} ${it.host}")
                Startup.mark("手机已拿到地址")
                Bluetooth.entered()
                onChange?.run()
            }, ::dhcpGone).also { it.open() }
            // 从这里起一两秒就好：蓝牙那边不用等，先去连手机、过鉴权
            started = true
            Bluetooth.proceed()
        }

        override fun joined() = link?.ready?.await(3, TimeUnit.SECONDS) == true
        override fun hangUp() {
            link?.close()
        }
    }

    /** 后台的放行和登记是开机多少秒时做完的，对着现在看：刚做完就是热点在等它。 */
    private fun laid(app: Context) = try {
        val at = File(app.filesDir, "run/laid").readText().trim().toDouble() * 1000
        "${SystemClock.elapsedRealtime() - at.toLong()} 毫秒前就做完了"
    } catch (e: IOException) {
        "没做完"
    } catch (e: NumberFormatException) {
        "没做完"
    }

    private fun bring(app: Context, early: Boolean = false) {
        starting = true
        try {
            val t = SystemClock.uptimeMillis()
            val band5 = Prefs[Prefs.BAND] == 0
            problem = ""
            // 系统 Wi-Fi 已开时也立刻放行蓝牙，让蓝牙串口握手/鉴权与热点启动完全并行
            if (!started) {
                started = true
                Bluetooth.proceed()
            }
            val car = RealCar()
            val why = bring(File(app.filesDir, "run"), conf(), band5, car)
            Logs.core("热点各步用时：${car.steps}防火墙和登记 ${laid(app)}")
            if (why == null) {
                up = true
                quiet = true        // [IFACE_UP] 停的
                rethink()
                val where = "信道 ${channel(band5)}${if (!band5) "" else if (wide) "，40 MHz" else "，没换成 40 MHz，只有 20 MHz"}"
                state = "+${ssid()}，$where"
                dhcpState = "+已就绪"
                Startup.mark("热点就绪")
                Logs.core("热点已起来：${ssid()}，$where，用了 ${SystemClock.uptimeMillis() - t} 毫秒")
                Bluetooth.proceed()
                Share.sync(app)
                onChange?.run()
            } else if (early) {
                // 接着等系统开好：蓝牙那边照常走
                started = true
                Logs.core("热点提前起没成（$why），等系统开好 Wi-Fi 再起")
            } else {
                state = "-$why"
                dhcpState = "-热点没起来"
                failed(why)
            }
        } finally {
            starting = false
        }
    }

    /** 调试页用。起来以后也可能出故障，所以再看一眼网卡是不是还通着。 */
    fun check(): String = try {
        if (up && File("/sys/class/net/$IFACE/operstate").readText().trim() != "up") "-网卡没有在广播" else state
    } catch (e: IOException) {
        "-网卡没了"
    }

    /** DHCP 异常退出自动自愈的限频时间戳（每 30 秒最多自动拉起一次）。只在 hotspot 线程上用。 */
    private var dhcpRecoveredAt = -30_000L

    /** DHCP 程序退出了：统一转到 hotspot 线程处理，若系统 Wi-Fi 仍开启则自动尝试重建，避免行车中途热点永久失效。 */
    internal fun dhcpGone(source: DhcpLink) {
        val h = handler ?: return
        h.post {
            if (source !== link) return@post
            link = null
            source.close()
            if (!up) return@post
            up = false
            started = false
            state = "-已停"
            dhcpState = "-DHCP 程序退出了"
            Share.stop()
            failed("DHCP 程序退出了，热点已停")
            onChange?.run()
            val now = SystemClock.uptimeMillis()
            if (now - dhcpRecoveredAt >= 30_000L) {
                dhcpRecoveredAt = now
                Logs.core("DHCP 异常退出，2 秒后自动尝试重建热点")
                h.postDelayed(again, 2000L)
            }
        }
    }

    /** 这次起的热点换成 40 MHz 了没有。 */
    private var wide = false

    /** 已经按这份配置准备好了（[PREPARE]），还没开始起。只在 hotspot 线程上用。 */
    private var ready: String? = null

    /** 起热点以前的准备，不用等系统 Wi-Fi。null 是好了，否则是原因。 */
    internal fun prepare(dir: File, conf: String, o: Outside): String? {
        ready = null
        o.root(WAIT)?.let { return "root 通道用不了：$it" }
        if (File(dir, "session").exists()) o.root(STOP)
        try {
            dir.mkdirs()
            dir.setExecutable(true, false)   // hostapd（wifi 用户）要穿过这一层进它自己的子目录
            File(dir, "hostapd.conf").writeText(conf)
            // 从这里到 [SERVE] 之间 app 要是没了，没有人收拾：留个记号，下次一打开先收拾
            File(dir, "session").writeText("起到一半")
        } catch (e: IOException) {
            return "写不了运行目录：${e.message}"
        }
        if (o.root(PREPARE) != null) {
            o.root(STOP)
            return "配置没弄好"
        }
        ready = conf
        return null
    }

    /** 起热点的步骤。没准备过、或者准备好以后设置又改了，就先准备。null 是起来了，否则是原因。 */
    internal fun bring(dir: File, conf: String, band5: Boolean, o: Outside): String? {
        if (ready != conf) prepare(dir, conf, o)?.let { return it }
        ready = null
        try {
            o.listen(File(dir, "dhcp.sock"))
        } catch (e: IOException) {
            o.hangUp()
            o.root(STOP)
            return "写不了运行目录：${e.message}"
        }
        var problem = if (o.root(IFACE_UP) != null) "建不出热点用的网卡" else if (o.root(HOSTAPD) != null) "hostapd 起不来" else ""
        wide = problem.isEmpty() && band5 && o.root(WIDEN) == null
        // 换成 40 MHz 时地址和路由已经跟它一起配好了（WIDEN 里的 ROUTES），不用再单独跑一遍
        if (problem.isEmpty() && !wide && o.root(ADDRESS_UP) != null) problem = "防火墙没放行，或者网卡配不上地址"
        if (problem.isEmpty() && o.root(ON_AIR) != null) problem = "热点没有广播出来"
        if (problem.isEmpty() && o.root(SERVE) != null) problem = "DHCP 起不来"
        if (problem.isEmpty() && !o.joined()) problem = "DHCP 程序没有连上来"
        if (problem.isEmpty()) return null
        // 没起成：把已经做了的收掉。DHCP 那段脚本要是已经起了，挂断以后它自己会收拾，再跑一遍 STOP 也无妨
        o.hangUp()
        o.root(STOP)
        return problem
    }

    /** 热点名。同一台车机一直是同一个，手机才会记住。 */
    fun ssid(): String = Prefs.text("ssid") { "Toyota-" + random(4, "0123456789ABCDEF") }

    /** 热点密码。第一次用时随机生成，之后不变；通过蓝牙发给手机，不用人输入。 */
    fun passphrase(): String = Prefs.text("passphrase") { random(16, "abcdefghjkmnpqrstuvwxyz23456789") }

    private fun random(n: Int, alphabet: String): String {
        val r = SecureRandom()
        val sb = StringBuilder(n)
        for (i in 0 until n) sb.append(alphabet[r.nextInt(alphabet.length)])
        return sb.toString()
    }

    /** 5 GHz 用 149 信道，2.4 GHz 用 6 信道。 */
    fun channel(band5: Boolean): Int = if (band5) 149 else 6

    /** hostapd 的配置：WPA2-CCMP，最多两台设备。不开控制接口，用不着。 */
    fun hostapdConf(iface: String, ssid: String, passphrase: String, band5: Boolean): String {
        require(passphrase.length in 8..63 && ssid.isNotEmpty() && ssid.length <= 32)
        require((ssid + passphrase + iface).none { it == '\n' || it == '\r' })
        val sb = StringBuilder(512)
        sb.append("interface=").append(iface).append('\n')
        sb.append("driver=nl80211\n")
        sb.append("ssid=").append(ssid).append('\n')
        // 不写 country_code：芯片固件里已经是中国区（系统 Wi-Fi 设的）。写了的话 hostapd 会等驱动回一条
        // 「信道表更新了」，这个驱动不回，白等 5 秒才开始广播（实测 5.5 秒 → 0.7 秒）
        if (band5) {
            sb.append("hw_mode=a\nchannel=149\nieee80211n=1\nht_capab=[SHORT-GI-20]\n")
        } else {
            sb.append("hw_mode=g\nchannel=6\nieee80211n=1\n")
        }
        sb.append("wmm_enabled=1\nauth_algs=1\nwpa=2\nwpa_key_mgmt=WPA-PSK\nrsn_pairwise=CCMP\n")
        sb.append("wpa_passphrase=").append(passphrase).append('\n')
        sb.append("ignore_broadcast_ssid=0\nap_isolate=0\nmax_num_sta=2\n")
        return sb.toString()
    }

    /** DHCP 程序发来的一行：「A 地址 MAC 主机名」。主机名可以为空或带空格。不认识的行返回 null。 */
    fun parseLease(line: String): Lease? {
        if (!line.startsWith("A ")) return null
        val a = line.indexOf(' ', 2)
        if (a < 0) return null
        val b = line.indexOf(' ', a + 1)
        val ip = line.substring(2, a)
        val mac = if (b < 0) line.substring(a + 1) else line.substring(a + 1, b)
        if (mac.length != 17 || ip.count { it == '.' } != 3) return null
        return Lease(ip, mac, if (b < 0) "" else line.substring(b + 1).trim())
    }
}

/**
 * 和 DHCP 程序之间的那条连接。socket 文件放在 app 自己的目录里。
 * DHCP 程序启动后先连上来，之后每发出一个地址就写一行；
 * 我们这头一关（或者 app 进程没了），它那头马上收到挂断，自己退出，所以不会留在外面。
 */
class DhcpLink(private val path: File, private val onLease: (Lease) -> Unit, private val onGone: (DhcpLink) -> Unit) {
    /** DHCP 程序连上来了。 */
    val ready = CountDownLatch(1)

    @Volatile
    private var server: android.net.LocalServerSocket? = null
    @Volatile
    private var holder: android.net.LocalSocket? = null

    @Volatile
    private var peer: android.net.LocalSocket? = null

    /** 开始等 DHCP 程序连上来。要在起 DHCP 程序之前调。 */
    fun open() {
        path.parentFile?.mkdirs()
        path.delete()   // 上次没删掉的
        val s = android.net.LocalSocket()
        val srv = try {
            s.bind(android.net.LocalSocketAddress(path.path, android.net.LocalSocketAddress.Namespace.FILESYSTEM))
            android.net.LocalServerSocket(s.fileDescriptor)
        } catch (e: Exception) {
            runCatching { s.close() }
            path.delete()
            throw e
        }
        holder = s
        server = srv
        Thread({ run(srv) }, "dhcp-link").apply { isDaemon = true }.start()
    }

    private fun run(srv: android.net.LocalServerSocket) {
        try {
            srv.accept().use { c ->
                synchronized(this) {
                    if (server !== srv) return
                    peer = c
                    ready.countDown()
                }
                val r = java.io.BufferedReader(java.io.InputStreamReader(c.inputStream), 256)
                while (server === srv) {
                    val line = r.readLine() ?: break
                    onLease(Hotspot.parseLease(line) ?: continue)
                }
            }
        } catch (e: IOException) {
            // 我们自己关的，或者 DHCP 程序退出了
        } finally {
            if (server === srv) onGone(this)
        }
    }

    /** 关掉连接：DHCP 程序随之退出。 */
    @Synchronized
    fun close() {
        val srv = server ?: return
        server = null
        try {
            // 先两头都停掉再关：读或 accept 线程正卡着，光 close 可能叫不醒，DHCP 程序那头也收不到挂断
            runCatching { peer?.shutdownInput() }
            runCatching { peer?.shutdownOutput() }
            runCatching { peer?.close() }
            runCatching { holder?.shutdownInput() }
            runCatching { srv.close() }
            runCatching { holder?.close() }
        } catch (_: Exception) {
        }
        peer = null
        holder = null
        path.delete()
    }
}
