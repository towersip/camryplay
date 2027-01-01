package com.camry.play

import android.content.Context
import android.media.AudioManager
import com.camry.play.carplay.Info

/**
 * 投屏的声音从车机的哪条通道出去，和出声、录音要向车机拿的几样东西。
 *
 * 先锋改过系统的音频：通道号写在 [android.media.AudioAttributes] 的内容类型里，音轨和音频焦点都按它换成一个「令牌」，
 * 令牌不在台上就没有声音。普通的媒体、导航用途没有令牌，声音会送进一个没人管的输出口，卡死在里面。能用的两个：
 * - [MEDIA]：爱趣听的。车机的音源在爱趣听（300）时才出声，所以放音乐要先切音源、再要焦点。
 * - [GUIDE]：高德播报的。混在当前音源上面，不用切音源，只要一个临时的焦点。提示音、Siri、通话也走它。
 *
 * 用户自己切走音源时不抢回来；切回爱趣听时车机会通知，那时重新要焦点。只有从蓝牙音乐回到投屏例外，见 [back]。
 * 除了 [init] 和 [update]，都在车机线程上。
 */
object Route {
    const val MEDIA = 401
    const val GUIDE = 400

    /** 切音源、要麦克风以后，隔这么久再核对一次：车机换音源时会把麦克风的归属重置，比通知晚。 */
    private const val SETTLE = 300L

    private var manager: AudioManager? = null
    private var me = ""

    // 现在要什么
    private var music = false
    private var guide = false
    private var call = false
    private var mic = false

    // 现在有什么
    private var musicOn = false
    private var guideOn = false
    private var callOn = false
    private var micOn = false
    private var switching = false       // 切音源的命令发了，还没换好
    @Volatile private var source = -1
    private var blue = false            // 刚才在原厂蓝牙音乐，还没换到别的音源

    /** 从蓝牙音乐回到爱趣听、投屏放过音乐时叫一次。测试里换成假的。 */
    internal var returned: () -> Unit = Bluetooth::back

    /** 车机的音源在它自己的蓝牙电话上（206 是来电，208 是通话）：这个电话归原厂管。哪个线程都能读。 */
    val stockCall: Boolean get() = source.let { it == 206 || it == 208 }

    /** 车机现在的音源是投屏用的那个。哪个线程都能读。 */
    val ours: Boolean get() = source == Pioneer.MEDIA_SOURCE

    private val onMusic = AudioManager.OnAudioFocusChangeListener { lost("音乐", it) { musicOn = false } }
    private val onGuide = AudioManager.OnAudioFocusChangeListener { lost("播报", it) { guideOn = false } }

    fun init(context: Context) {
        manager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        me = context.packageName
    }

    /** 是不是音乐。主声道上只有写明是音乐的才算：导航播报也会走主声道，用途是 default。 */
    fun isMusic(type: Int, audioType: String) = Info.isMusic(type, audioType)

    /**
     * 现在有哪几种声音。哪个线程都能调。
     * [pick] 是刚开始放音乐、Siri 或通话：车机不在爱趣听的音源就切过去。
     */
    fun update(music: Boolean, guide: Boolean, call: Boolean, mic: Boolean, pick: Boolean) {
        Car.onSource { p ->
            this.music = music
            this.guide = guide
            this.call = call
            this.mic = mic
            if (pick && p != null) safely {
                if (p.source() != Pioneer.MEDIA_SOURCE) {
                    switching = true
                    p.selectMedia()
                }
            }
            apply(p)
        }
        if (pick) check()
    }

    /**
     * 界面回到前台，手机那边还在放音乐。音源停在蓝牙音乐的话切回来：手机那一路没断过，不会再有「刚开始放」，不切就一直没声音。
     * 收音机、U 盘不动：用户可能是边听边看导航。音源没变、焦点却被别的应用拿走了的，重新要。
     */
    fun back() {
        Car.onSource { p ->
            if (!music) return@onSource
            if (p != null) safely {
                if (p.source() == Pioneer.BLUETOOTH_SOURCE) {
                    Logs.core("从蓝牙音乐回到投屏，把音源切回来")
                    switching = true
                    p.selectMedia()
                }
            }
            apply(p)
        }
        check()
    }

    /** 车机通知音源换了。切音源过程中会先回调一次 0（旧音源退出），此时保持 switching 防止提前抢麦克风后被车机重置。 */
    internal fun refresh(p: Pioneer?) = safely {
        val now = p?.source() ?: Pioneer.MEDIA_SOURCE
        if (now != 0) switching = false
        apply(p)
        if (mic && !switching) check()
    }

    private fun check() = Car.onSource(SETTLE) { p ->
        if (switching) {
            switching = false
            Logs.warn("车机没有切到爱趣听的音源，还在 $source")
        }
        apply(p)
    }

    /** 把「有什么」调成「要什么」。已经一致的不动，所以多调几次没关系。 */
    private fun apply(p: Pioneer?) = safely {
        val now = p?.source() ?: Pioneer.MEDIA_SOURCE     // 类库用不了：不知道音源，只管要焦点
        if (now != source) {
            source = now
            Logs.v { "车机音源 $now" }
            // 换音源时会先经过 0（关），不算换到了别处
            if (now == Pioneer.BLUETOOTH_SOURCE) blue = true
            else if (now > 0) {
                if (blue && music && now == Pioneer.MEDIA_SOURCE) returned()
                blue = false
            }
        }
        if (now != Pioneer.MEDIA_SOURCE) musicOn = false  // 音源换走，焦点也就没了
        else if (music && !musicOn) musicOn = focus("音乐", onMusic, MEDIA, AudioManager.AUDIOFOCUS_GAIN)
        if (!music && musicOn) {
            musicOn = false
            manager?.abandonAudioFocus(onMusic)
        }

        if (guide && !guideOn) guideOn = focus("播报", onGuide, GUIDE, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        if (!guide && guideOn) {
            guideOn = false
            manager?.abandonAudioFocus(onGuide)
        }

        if (call != callOn) {
            callOn = call
            manager?.mode = if (call) AudioManager.MODE_IN_COMMUNICATION else AudioManager.MODE_NORMAL
        }

        if (mic && !switching) {
            val had = micOn
            micOn = p == null || p.takeMic(me)
            if (micOn != had) Logs.v { if (micOn) "麦克风归我们了" else "麦克风没要到" }
            if (micOn) Audio.micReady()
        } else if (!mic && micOn) {
            micOn = false
            p?.giveMic(me)
        }
    }

    private fun focus(what: String, listener: AudioManager.OnAudioFocusChangeListener, stream: Int, gain: Int): Boolean {
        val ok = manager?.requestAudioFocus(listener, stream, gain) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (ok) Logs.v { "${what}焦点（$stream）拿到了，音源 $source" } else Logs.warn("车机不给${what}焦点（$stream），音源 $source")
        return ok
    }

    /** 焦点变化（主线程上）。永久失去才算没了；暂时失去由车机压住我们的声音，完了它会还回来。 */
    private fun lost(what: String, change: Int, gone: () -> Unit) {
        Logs.v { "${what}焦点变化 $change" }
        if (change == AudioManager.AUDIOFOCUS_LOSS) Car.onSource { gone() }
    }

    /** 车机的服务没了会抛错：记下来，不让车机线程死。 */
    private inline fun safely(what: () -> Unit) {
        try {
            what()
        } catch (e: RuntimeException) {
            Logs.warn("音源操作失败：${e.message ?: e.javaClass.simpleName}")
        }
    }
}
