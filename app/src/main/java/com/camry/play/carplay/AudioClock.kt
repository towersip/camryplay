package com.camry.play.carplay

/**
 * 估算当前时刻实际已经从车机喇叭播出的 RTP 采样位置（供 AirPlay `POST /feedback` 回报 `sampleTime`）。
 *
 * 相比按首包到达时刻开环线性外推，这里基于 AudioTrack 真实的播放头（[headFrames]）、
 * 累计写入帧数（[writtenFrames]，含欠载补入的静音帧）、解码器流水线残留帧（如 AAC 首帧缓冲）
 * 与实测/估算的底层 HAL 延迟计算真实出声进度，让 iPhone 端拿到准确的播放时钟，避免歌词领先声音。
 *
 * 每包零分配，使用独立轻量锁保证在 ARMv7 弱内存模型下的跨线程可见性，且绝不与 AudioTrack I/O 互相阻塞。
 */
internal class AudioClock(
    private val clock: Int,
    private val rate: Int,
    defaultHalMs: Int,
) {
    private val snapLock = Any()

    // 一次快照包含旧音乐尾部、补入的静音和新音乐。锁内仅访问数值，不调用音轨或解码器。
    private var ready = false
    private var snapOldEnd = 0L
    private var snapOldRemaining = 0L
    private var snapSample = 0L
    private var snapStartDelay = 0L
    private var snapRemaining = 0L
    private var snapAtNs = 0L
    private var snapSpeed = if (rate > 0) rate else 48000
    private var snapPlaying = false
    private var reported32 = -1L

    // 仅在音频接收线程使用的状态
    private var hasOutput = false
    private var totalAudioClock = 0L
    private var lastEnd32 = -1L
    private var lastWritten = 0L
    private var gapStartFrame = 0L
    private var gapRtp32 = 0L
    private var gapRemaining = 0L
    private var halLatencyFrames = if (rate > 0 && defaultHalMs > 0) rate.toLong() * defaultHalMs / 1000L else 0L

    /** 收到一包但解码器尚未吐出 PCM（如 AAC-LC 首帧缓冲）时调用，保证首包期间 feedback 停在首包时间戳。 */
    fun onPriming(rtpTime32: Long, restarted: Boolean = false) {
        if (hasOutput && !restarted) return
        val rtp = rtpTime32 and 0xffffffffL
        synchronized(snapLock) {
            if (!ready || restarted) {
                hasOutput = false
                gapRemaining = 0L
                lastEnd32 = rtp
                ready = true
                snapOldRemaining = 0L
                reported32 = -1L
                snapSample = rtp
                snapStartDelay = 0L
                snapRemaining = 0L
                snapAtNs = 0L
                snapSpeed = if (rate > 0) rate else 48000
                snapPlaying = false
            }
        }
    }

    /** 用 AudioTrack.getTimestamp() 实测的底层输出延迟平滑校准 HAL 延迟，过滤异常值。 */
    fun updateHalLatency(frames: Long) {
        if (rate <= 0 || frames !in 0L..(rate.toLong() / 2L)) return
        halLatencyFrames += (frames - halLatencyFrames) / 4L
    }

    /**
     * 一包真实音频写入 AudioTrack 后调用。
     *
     * @param rtpTime32 本包 RTP 头中的 32 位时间戳（[clock] 单位）
     * @param inputFrames 本输入包对应的 PCM 帧数（[rate] 单位，AAC 为 1024）
     * @param outputFrames 本次实际写入 AudioTrack 的解码 PCM 帧数（[rate] 单位）
     * @param pendingDecoderFrames 当前仍滞留在解码器内部未吐出的帧数（[rate] 单位，如 AAC 首帧缓冲 1024）
     * @param writtenFrames 写完本包后 AudioTrack 累计写入帧数（含补静音，[rate] 单位）
     * @param headFrames 当前 AudioTrack 已消费帧数（已展开 32 位回绕，[rate] 单位）
     * @param speed 当前 AudioTrack 播放速率（Hz）
     * @param nowNs 读取播放头时的单调时钟 System.nanoTime()
     * @param restarted 手机 RTP 时间戳是否重新计时
     * @param decodedFrames 本次解出的帧数，包含音轨写入超时丢掉的尾部
     */
    fun onWritten(
        rtpTime32: Long,
        inputFrames: Int,
        outputFrames: Int,
        pendingDecoderFrames: Int,
        writtenFrames: Long,
        headFrames: Long,
        speed: Int,
        nowNs: Long,
        restarted: Boolean = false,
        decodedFrames: Int = inputFrames,
    ) {
        if (outputFrames <= 0 || inputFrames <= 0 || rate <= 0 || clock <= 0) return
        val rtp = rtpTime32 and 0xffffffffL
        val inputClock = inputFrames.toLong() * clock / rate
        val outputClock = outputFrames.toLong() * clock / rate
        if (inputClock <= 0L || outputClock <= 0L) return

        val dropped = (decodedFrames - outputFrames).coerceAtLeast(0)
        val pendingClock = (pendingDecoderFrames.coerceAtLeast(0).toLong() + dropped) * clock / rate
        val rtpEnd = (rtp + inputClock - pendingClock) and 0xffffffffL

        if (restarted) onPriming(rtp, restarted = true)
        val playing = headFrames > 0L
        val padded = hasOutput && writtenFrames - outputFrames > lastWritten
        // 两次音乐写入之间多出来的是本机补的静音。若静音前还有未播完的旧音乐（部分欠载或刚欠载尚在 HAL 管道内），
        // 先平滑播完旧音乐到 lastEnd32，再进入静音段并由 startDelay 消化静音与 HAL 延迟，既不倒退也不向前跳变。
        if (!hasOutput || padded) {
            if (padded && playing && gapRemaining == 0L) {
                val prevSample = synchronized(snapLock) { positionAt(nowNs) }
                gapRemaining = (lastEnd32 - prevSample).toInt().toLong().coerceIn(0L, totalAudioClock)
                gapStartFrame = lastWritten
                gapRtp32 = lastEnd32
            }
            // 手机重新计时后，AAC 解码器可能还在吐上一段的尾帧，不能报到新起点之前。
            val available = if (!hasOutput && lastEnd32 >= 0L) (rtpEnd - lastEnd32).toInt().toLong() else outputClock
            if (available <= 0L) return
            hasOutput = true
            totalAudioClock = minOf(outputClock, available)
        } else {
            // AAC 可能连续几包不出声，再成批吐出。比较已写入的末端，不能拿输入包的间隔当成输出量。
            val step = (rtpEnd - lastEnd32).toInt().toLong()
            totalAudioClock += if (step > 0L && step < clock.toLong() * 10L) step else outputClock
        }
        lastEnd32 = rtpEnd
        lastWritten = writtenFrames

        val actualSpeed = if (speed > 0) speed else rate
        if (gapRemaining > 0L) {
            val oldFrames = (gapStartFrame - headFrames + halLatencyFrames).coerceAtLeast(0L)
            gapRemaining = if (playing) minOf(gapRemaining, oldFrames * clock / rate) else 0L
        }

        val queuedFrames = (writtenFrames - headFrames).coerceAtLeast(0L)
        val totalDelayFrames = queuedFrames + halLatencyFrames
        val delayClock = totalDelayFrames * clock / rate

        val clampedDelay = if (!playing) totalAudioClock else minOf(delayClock, totalAudioClock)
        val startDelay = if (!playing) 0L else (delayClock - totalAudioClock).coerceAtLeast(0L)
        val sampleAtSnap = (rtpEnd - clampedDelay) and 0xffffffffL

        synchronized(snapLock) {
            ready = true
            snapOldEnd = gapRtp32
            snapOldRemaining = gapRemaining
            snapSample = sampleAtSnap
            snapStartDelay = startDelay
            snapRemaining = clampedDelay
            snapAtNs = nowNs
            snapSpeed = actualSpeed
            snapPlaying = playing
        }
    }

    /**
     * 查询 [nowNs] 时刻实际播到的 32 位无符号 RTP 采样位置；尚未收到任何包时返回 -1L。
     * 线程安全。
     */
    fun sampleTime(nowNs: Long): Long = synchronized(snapLock) {
        if (!ready) return -1L
        val sample = positionAt(nowNs)
        // 播放头分批更新或 HAL 延迟上调时，等实测进度追上上次反馈。按 32 位有符号差判断回绕。
        if (reported32 < 0L || (sample - reported32).toInt() >= 0) reported32 = sample
        reported32
    }

    /** 在 snapLock 下调用。停包后也能跨过静音，直至最后一个已写入的采样。 */
    private fun positionAt(nowNs: Long): Long {
        if (!snapPlaying) return snapSample
        val dtNs = (nowNs - snapAtNs).coerceAtLeast(0L)
        val dtUs = (dtNs / 1000L).coerceAtMost(60_000_000L)
        val advance = (dtUs * snapSpeed / rate) * clock / 1_000_000L
        // snapStartDelay 已含旧音乐剩余时间，不能再扣一次。
        if (advance < snapOldRemaining) return (snapOldEnd - snapOldRemaining + advance) and 0xffffffffL
        val played = (advance - snapStartDelay).coerceIn(0L, snapRemaining)
        return (snapSample + played) and 0xffffffffL
    }
}
