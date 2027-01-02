package com.camry.play

import android.content.Context
import android.content.SharedPreferences

/** 一项设置：键名和默认值。开关用 0 / 1。 */
class Pref(val key: String, val def: Int)

/** 全部设置。值都是整数，读的是 SharedPreferences 自己的内存缓存，写是异步落盘。 */
object Prefs {
    val APPEARANCE = Pref("appearance", 0)     // 0 自动（跟车灯） 1 白天 2 黑夜
    val CAR_LOOK = Pref("car_look", 0)         // CarPlay 画面的昼夜，和 [APPEARANCE] 各管各的，取值一样
    val UI_SIZE = Pref("ui_size", 2)           // 1 小 2 中 3 大；本应用界面即时生效，CarPlay 投屏重新连接后生效。以前的 0 更小，去掉了，算「小」
    val FPS = Pref("fps", 1)                   // 0 = 30 帧 1 = 60 帧
    val DOCK = Pref("dock", 0)                 // CarPlay 的程序坞：0 左侧 1 底部，重新连接后生效
    val HUD = Pref("hud", 1)                   // HUD 转向提示
    val HUD_ALWAYS = Pref("hud_always", 0)     // HUD 全程常驻：不看提前距离，导航时一直显示下一个转向
    val COMPASS = Pref("compass", 1)           // 手机导航时仪表指南针跟着车头转
    val PHONE_NAVI = Pref("phone_navi", 0)     // 投屏时拦下车机地图发往仪表和 HUD 的导航，见 [Meter]
    val WHEEL = Pref("wheel", 1)               // 方向盘切歌
    val DOUBLE_PAUSE = Pref("double_pause", 0) // 双击上一首暂停
    val AUTO_CONNECT = Pref("auto_connect", 1)
    val WIRED = Pref("wired", 1)               // 插上 iPhone 自动走有线，见 [Wired]
    val STAY_CUT = Pref("stay_cut", 0)         // 投屏时手机蓝牙又连上就再断开
    val AUTO_START = Pref("auto_start", 1)
    val BOOT_ADB = Pref("boot_adb", 0)         // 上电后自动把 USB 口切到 adb，重启后也能连电脑。开着时口子不能接 U 盘
    val METER_TRACK = Pref("meter_track", 1)   // 仪表曲目
    val METER_NAME = Pref("meter_name", 0)     // 仪表媒体页的名字改成 CarPlay，第三行填专辑，见 [Meter]；切到爱趣听就打开我们的界面，见 [Boot.flow]。关着就完全不动仪表服务的内存，爱趣听也照旧
    val METER_LYRICS = Pref("meter_lyrics", 0) // 音乐软件把歌词放进歌名时显示歌词；关着换回歌名
    val METER_ICON = Pref("meter_icon", 12)    // 仪表媒体页的图标编号，METER_NAME 开着才有用
    val VOICE_KEY = Pref("voice_key", 0)       // 0 Siri 1 车机语音
    val BLOCK_MODE = Pref("block_mode", 0)     // 方向盘 MODE 键：0 不拦截（切音源） 1 仅拦截 2 切换 CarPlay 导航全屏/分屏（需标定程序坞导航位）
    val DUCK = Pref("duck", 1)                 // 播报降音。以车机里的实际情况为准，见 [Car.readDuck]
    val NO_SPEECH = Pref("no_speech", 0)       // 禁用腾讯语音。这三项以系统里的实际情况为准，见 [Stock]
    val NO_FLOW = Pref("no_flow", 0)           // 禁用爱趣听
    val NO_WECHAT = Pref("no_wechat", 0)       // 禁用车机微信
    val NO_SIM_PAGE = Pref("no_sim_page", 0)   // 上电时不弹「请激活4G流量」，见 [SimPage]
    val TOP_BAR = Pref("top_bar", 0)
    val BOTTOM_BAR = Pref("bottom_bar", 0)
    val BAND = Pref("band", 0)                 // 0 = 5 GHz 1 = 2.4 GHz
    val SPEED = Pref("speed", 1)               // 取不到车速时用：0 慢 30 / 1 中 60 / 2 快 100
    val DEBUG = Pref("debug", 0)               // 调试模式：记录全部日志，可导出，开放硬件自检
    val AUTO_UPDATE = Pref("auto_update", 1)   // 启动后定期在后台静默检查更新（只检查，不自动下载）
    val NIGHT = Pref("night", 0)               // 不是设置：上次车灯开没开。启动时先按它出界面，免得先白后黑
    internal val MODE_NAV = Pref("mode_nav", 0) // 不是普通整数开关：MODE 程序坞导航位标定变化通知用

    /** 四档车速各自的提前距离（米）：40 以下、40–80、80–120、120 以上。 */
    val LEAD = arrayOf(Pref("lead0", 150), Pref("lead1", 300), Pref("lead2", 600), Pref("lead3", 1000))
    val SPEEDS = intArrayOf(30, 60, 100)

    private lateinit var sp: SharedPreferences
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<(Pref) -> Unit>()

    fun init(context: Context) {
        sp = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    }

    operator fun get(p: Pref): Int = if (::sp.isInitialized) sp.getInt(p.key, p.def) else p.def

    fun on(p: Pref): Boolean = get(p) != 0

    /** 调试构建常驻硬件自检入口，正式版跟随「调试模式」。 */
    internal val debugPageEnabled: Boolean get() = BuildConfig.DEBUG_PAGE || on(DEBUG)

    operator fun set(p: Pref, v: Int) {
        if (get(p) == v) return
        sp.edit().putInt(p.key, v).apply()
        for (l in listeners) l(p)
    }

    /** 一段要长期记住的文字（热点名、密码）。第一次用时由 [make] 生成并存下来。 */
    @Synchronized
    fun text(key: String, make: () -> String): String {
        sp.getString(key, null)?.let { return it }
        val v = make()
        sp.edit().putString(key, v).apply()
        return v
    }

    /** 上次投屏的那台手机的蓝牙地址，还没有过是空的。 */
    var lastPhone: String
        get() = sp.getString("last_phone", null) ?: ""
        set(v) {
            if (v != lastPhone) sp.edit().putString("last_phone", v).apply()
        }

    /** 这台手机（蓝牙地址）连上过投屏没有。 */
    fun met(phone: String): Boolean = sp.getBoolean("met_$phone", false)

    fun met(phone: String, yes: Boolean) {
        if (met(phone) != yes) sp.edit().putBoolean("met_$phone", yes).apply()
    }

    /** 上一次完整连接的四段用时（毫秒），重启后还在。有线和无线各存各的。 */
    fun loadTimes(out: IntArray, wired: Boolean = false) {
        for (i in out.indices) out[i] = sp.getInt((if (wired) "wired_time" else "time") + i, 0)
    }

    fun saveTimes(ms: IntArray, wired: Boolean = false) {
        val e = sp.edit()
        for (i in ms.indices) e.putInt((if (wired) "wired_time" else "time") + i, ms[i])
        e.putBoolean("last_wired", wired)
        e.apply()
    }

    /** 上一次完整连接走的是有线。 */
    val lastWired: Boolean
        get() = sp.getBoolean("last_wired", false)

    private fun modeNavKey(dockBottom: Boolean, widthMm: Int): String =
        "mode_nav_${if (dockBottom) 1 else 0}_$widthMm"

    /** MODE 键在当前 CarPlay 布局（程序坞位置 + 物理宽）下标定的导航图标坐标；未标定时返回 null。 */
    fun modeNavPoint(dockBottom: Boolean, widthMm: Int): Pair<Int, Int>? {
        if (!::sp.isInitialized) return null
        val raw = sp.getString(modeNavKey(dockBottom, widthMm), null) ?: return null
        val comma = raw.indexOf(',')
        if (comma <= 0 || comma >= raw.lastIndex) return null
        val x = raw.substring(0, comma).toIntOrNull() ?: return null
        val y = raw.substring(comma + 1).toIntOrNull() ?: return null
        if (x !in 0 until Video.WIDTH || y !in 0 until Video.HEIGHT) return null
        return x to y
    }

    /** 保存 MODE 键在指定 CarPlay 布局下标定的程序坞导航图标像素坐标。 */
    fun setModeNavPoint(dockBottom: Boolean, widthMm: Int, x: Int, y: Int) {
        if (!::sp.isInitialized) return
        val cx = x.coerceIn(0, Video.WIDTH - 1)
        val cy = y.coerceIn(0, Video.HEIGHT - 1)
        sp.edit().putString(modeNavKey(dockBottom, widthMm), "$cx,$cy").apply()
        for (l in listeners) l(MODE_NAV)
    }

    /** 清除指定 CarPlay 布局的 MODE 导航位标定。 */
    fun clearModeNavPoint(dockBottom: Boolean, widthMm: Int) {
        if (!::sp.isInitialized) return
        sp.edit().remove(modeNavKey(dockBottom, widthMm)).apply()
        for (l in listeners) l(MODE_NAV)
    }

    /** 只在主线程调用。 */
    fun listen(l: (Pref) -> Unit) {
        listeners.addIfAbsent(l)
    }

    fun unlisten(l: (Pref) -> Unit) {
        listeners.remove(l)
    }
}
