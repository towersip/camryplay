package com.camry.play.carplay

/**
 * 一路音频出声的节奏。只做判断，不碰系统的播放接口，所以可以在电脑上测。
 *
 * 声音是手机按它自己的时钟一包包发过来的，车机按自己的时钟放。要处理三件事：
 * 1. 网络有抖动：系统的播放缓冲里要垫着一段（[target] 帧），包晚到一点也不断声。
 * 2. 垫的那段被吃光了（欠载）：系统会立刻接着放，但缓冲是空的，之后每次抖动都会再断。
 *    所以欠载后先补一段静音把垫底补回来，断一次就只断一次。
 * 3. 两边时钟有一点点差：时间长了垫底会慢慢涨上去或者掉下来。偏得多了就把播放速率调千分之几拉回来
 *    （最多千分之三，听不出音高变化），回到正常范围就恢复原速，平时不做任何重采样。
 */
class Playout(
    private val rate: Int,
    val target: Int,
    private val realtime: Boolean = false,
    private val dropCapFrames: Long = 0L,
) {
    /** 已经交给系统的帧数（含补的静音）。 */
    var written = 0L
        private set

    /** 现在该用的播放速率，Hz。等于 [rate] 就是原速。 */
    var speed = rate
        private set

    /** 欠载了几次，给日志看。 */
    var gaps = 0
        private set

    /** 实时语音模式下主动丢弃过多少次积压过期包。 */
    var trimmed = 0
        private set

    private var seenUnderruns = 0
    private var level = 0f          // 垫底的平滑值，帧
    private var started = false
    private var steps = 0           // 现在调了几档

    /**
     * 实时语音（通话/Siri）防延迟积压：无线网络突发涌入导致缓冲水位超过上限时返回 true，
     * 提示调用方跳过这一帧的 AudioTrack 写入（Opus 仍照常解码以保持状态），把延迟立刻拉回垫底。
     */
    fun shouldDrop(head: Long): Boolean {
        if (!realtime || !started || head <= 0L) return false
        val queued = (written - head).coerceAtLeast(0L)
        val cap = maxOf(target * 3L, rate * 90L / 1000L, dropCapFrames)
        if (queued > cap) {
            trimmed++
            level = queued.toFloat()
            return true
        }
        return false
    }

    /**
     * 每写一包之前调。[head] 是系统已经放掉的帧数，[underruns] 是系统累计报的欠载次数。
     * 返回要先补的静音帧数，0 是不用补。
     */
    fun before(head: Long, underruns: Int): Int {
        val now = (written - head).coerceAtLeast(0).toInt()
        if (!started) {
            started = true
            seenUnderruns = underruns
            level = target.toFloat()
            return 0
        }
        val reported = underruns != seenUnderruns
        seenUnderruns = underruns
        // 系统计数可能在补完之后才更新，缓冲已经足够时不能重复记断声或返回负数。
        if ((reported && now < target) || (now == 0 && head > 0)) {
            // 断过了：把垫底补回来，速率回到原速，重新量
            gaps++
            level = target.toFloat()
            steps = 0
            speed = rate
            return target - now
        }
        if (realtime) {
            // 通话与 Siri 对延迟敏感：更快平滑与收敛（±1.2% 以内，避免明显变调），数秒内消化积压
            level += (now - level) / 8f
            val off = level - target
            val unit = maxOf(target / 4f, 1f)
            val want = (off / unit).toInt().coerceIn(-6, 6)
            if (steps == 0) {
                if (want >= 1 || want <= -2) steps = want
            } else if (want == 0) {
                steps = 0
            } else if (want * steps < 0 || want * want > steps * steps) {
                steps = want
            }
            speed = rate + rate * steps / 500
            return 0
        }
        level += (now - level) / 64
        // 偏出目标的四分之一才开始调；每偏一个「目标的八分之一」加一档，最多六档（千分之三）；
        // 回到八分之一以内才恢复原速，免得在边界上来回跳
        val off = level - target
        val want = (off / maxOf(target / 8f, 1f)).toInt().coerceIn(-6, 6)
        if (steps == 0) {
            if (want >= 2 || want <= -2) steps = want
        } else if (want == 0) {
            steps = 0
        } else if (want * steps < 0 || want * want > steps * steps) {
            steps = want                    // 只往大了调，不跟着往回减：不然在两档的边界上一秒跳好几次
        }
        speed = rate + rate * steps / 2000
        return 0
    }

    /** 交给系统 [frames] 帧以后调。 */
    fun wrote(frames: Int) {
        written += frames
    }
}
