package com.camry.play

import com.camry.play.carplay.AudioClock
import com.camry.play.carplay.Identity
import com.camry.play.carplay.Info
import com.camry.play.carplay.Plist
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 音频与歌词同步测试：
 * - 验证 /info audioLatencies 如实上报有线/无线音乐、播报、Siri 与通话输出延迟（含 type=102 media）；
 * - 验证 AudioClock 在起播预缓冲、HAL 起步夹紧、AAC 首帧流水线、欠载补静音、暂停封顶、Opus 换算及 32 位回绕下的采样时钟精度。
 */
class AudioClockTest {
    @Test
    fun infoReportsRealisticLatenciesForWiredAndWirelessMusic() {
        val id = Identity(ByteArray(32), ByteArray(64), "AA:BB:CC:DD:EE:FF")
        fun findLatency(rate: Int, type: Long, audioType: String?): Map<*, *> {
            val cfg = Info.Config("Toyota", "Camry", "Toyota", "AA:BB:CC:DD:EE:FF", 1280, 720, 250, 60, null, "Toyota", musicRate = rate)
            val info = Plist.decode(Info.build(cfg, id)) as Map<*, *>
            val list = (info["audioLatencies"] as List<*>).map { it as Map<*, *> }
            return list.first { it["type"] == type && it["audioType"] == audioType }
        }

        // 无线音乐 type=102（同时覆盖 media / default / null，确保 iOS 任意匹配路径都能拿到真实延迟）
        for (kind in listOf(null, "default", "media")) {
            val entry48 = findLatency(48000, 102L, kind)
            assertEquals(0L, entry48["inputLatencyMicros"])
            assertEquals(401_000L, entry48["outputLatencyMicros"])

            val entry44 = findLatency(44100, 102L, kind)
            assertEquals(403_000L, entry44["outputLatencyMicros"])
        }

        // 有线 PCM 音乐 type=100 media：120ms 垫底 + 80ms HAL = 200ms
        val wired = findLatency(48000, 100L, "media")
        assertEquals(0L, wired["inputLatencyMicros"])
        assertEquals(200_000L, wired["outputLatencyMicros"])

        // 导航播报 / 提示音必须保持 0，避免影响 iOS 播报调度、短提示音收尾或路口语音点位
        assertEquals(0L, findLatency(48000, 100L, "default")["outputLatencyMicros"])
        assertEquals(0L, findLatency(48000, 100L, "alert")["outputLatencyMicros"])
        assertEquals(0L, findLatency(48000, 101L, "default")["outputLatencyMicros"])
        assertEquals(0L, findLatency(48000, 101L, null)["outputLatencyMicros"])

        // 通话维持 40ms / 45ms，Siri 55ms，通用兼容兜底 (100, null) 仍为 0
        val call = findLatency(48000, 100L, "telephony")
        assertEquals(40_000L, call["inputLatencyMicros"])
        assertEquals(45_000L, call["outputLatencyMicros"])
        assertEquals(55_000L, findLatency(48000, 100L, "speechRecognition")["outputLatencyMicros"])
        assertEquals(0L, findLatency(48000, 100L, null)["outputLatencyMicros"])
    }

    @Test
    fun prebufferHoldsAtFirstSampleAndTracksSteadyWirelessAacDelay() {
        val rate = 48000
        val clock = AudioClock(clock = rate, rate = rate, defaultHalMs = 80) // HAL = 3840 帧
        assertEquals(-1L, clock.sampleTime(0L))

        val t0 = 48_000L
        // 第 0 包 AAC 预热帧（不吐 PCM）：feedback 必须停在首包时间戳 t0
        clock.onPriming(t0)
        assertEquals(t0, clock.sampleTime(100_000_000L))

        // 第 1..21 包（21 * 1024 = 21504 帧 ≈ 448ms）：AudioTrack 尚未起播（head == 0），必须继续停在 t0
        var written = 0L
        var nowNs = 1_000_000_000L
        for (pkt in 1..21) {
            written += 1024
            nowNs += 21_333_333L
            clock.onWritten(
                rtpTime32 = t0 + pkt * 1024L,
                inputFrames = 1024,
                outputFrames = 1024,
                pendingDecoderFrames = 1024,
                writtenFrames = written,
                headFrames = 0L,
                speed = rate,
                nowNs = nowNs,
            )
            assertEquals("未起播时不能虚报前进", t0, clock.sampleTime(nowNs + 10_000_000L))
        }

        // 刚起播（head = 480 帧 = 10ms，但声音仍在 80ms HAL 管道内，还差 70ms 才出喇叭）
        written += 1024
        nowNs += 21_333_333L
        clock.onWritten(t0 + 22 * 1024L, 1024, 1024, 1024, written, headFrames = 480L, speed = rate, nowNs = nowNs)
        assertEquals("HAL 尚未吐出第一采样时不倒退也不抢跑", t0, clock.sampleTime(nowNs + 20_000_000L))
        // 过了 80ms（超过 70ms 剩余 HAL 延迟 10ms）：开始前进 10ms (= 480 采样)
        assertEquals(t0 + 480L, clock.sampleTime(nowNs + 80_000_000L))

        // 稳态（模拟运行到第 100 包，缓冲水位稳定在 300ms = 14400 帧）
        var pkt = 22
        while (pkt < 100) {
            pkt++
            written += 1024
            nowNs += 21_333_333L
            val head = written - 14_400L // 稳态 300ms 缓冲
            clock.onWritten(t0 + pkt * 1024L, 1024, 1024, 1024, written, head, rate, nowNs)
        }
        // 最新已写入 AudioTrack 的音频尾是 t0 + 100 * 1024（第 100 包本身仍在解码器里）
        // 扬声器正在播放 = rtpEnd - (14400 缓冲 + 3840 HAL) = t0 + 102400 - 18240
        val expectedAtSnap = t0 + 100 * 1024L - (14_400L + 3_840L)
        assertEquals(expectedAtSnap, clock.sampleTime(nowNs))
        // 10ms 后 feedback 精确外推 +480 采样
        assertEquals(expectedAtSnap + 480L, clock.sampleTime(nowNs + 10_000_000L))
    }

    @Test
    fun decoderBacklogDoesNotMoveTheFirstSample() {
        val clock = AudioClock(48000, 48000, 0)
        val start = 900L
        clock.onPriming(start)
        clock.onWritten(start + 1024, 1024, 1024, 1024, 1024, 0, 48000, 0)
        // 第三包只入队，第四包到来时解码器只吐出第二包，首帧仍未起播。
        clock.onPriming(start + 2048)
        clock.onWritten(start + 3072, 1024, 1024, 2048, 2048, 0, 48000, 1)
        assertEquals(start, clock.sampleTime(1))
        // 下一次同时吐出两包。播放头走了 480 帧，不受积压变化影响。
        clock.onWritten(start + 4096, 1024, 2048, 1024, 4096, 480, 48000, 2)
        assertEquals(start + 480, clock.sampleTime(2))
    }

    @Test
    fun aacRestartWaitsForOldDecoderFramesToDrain() {
        val clock = AudioClock(48000, 48000, 0)
        clock.onWritten(50_000, 1024, 1024, 0, 1024, 500, 48000, 0)
        clock.onPriming(0, restarted = true)
        clock.onWritten(0, 1024, 1024, 1024, 2048, 1024, 48000, 1)
        assertEquals(0L, clock.sampleTime(1_000_000))
        clock.onWritten(1024, 1024, 1024, 1024, 3072, 2048, 48000, 2_000_000)
        assertEquals(0L, clock.sampleTime(2_000_000))
        assertEquals(480L, clock.sampleTime(12_000_000))
    }

    @Test
    fun partialWriteStopsAtTheLastAcceptedFrame() {
        val clock = AudioClock(48000, 48000, 0)
        clock.onWritten(1200, 480, 240, 0, 240, 120, 48000, 0)
        assertEquals(1320L, clock.sampleTime(0))
        assertEquals(1440L, clock.sampleTime(1_000_000_000L))
    }

    @Test
    fun underrunSilencePaddingAndPauseCapAreReflectedAccurately() {
        val rate = 48000
        val clock = AudioClock(clock = rate, rate = rate, defaultHalMs = 80) // 3840 帧
        val t0 = 100_000L
        var written = 0L
        var head = 0L
        var nowNs = 1_000_000_000L

        // 稳态播放 40 包有线 PCM（每包 480 帧 = 10ms，稳态缓冲 120ms = 5760 帧）
        for (i in 0 until 40) {
            written += 480
            head = (written - 5_760L).coerceAtLeast(0L)
            nowNs += 10_000_000L
            clock.onWritten(t0 + i * 480L, 480, 480, 0, written, head, rate, nowNs)
        }
        val steadyEnd = t0 + 40 * 480L
        assertEquals(steadyEnd - (5_760L + 3_840L), clock.sampleTime(nowNs))

        // 模拟欠载：AudioTrack 放空后先补了 5760 帧（120ms）静音，再写入第 40 包（480 帧）
        head = written
        written += 5_760L + 480L
        nowNs += 500_000_000L
        assertEquals(steadyEnd, clock.sampleTime(nowNs))
        clock.onWritten(t0 + 40 * 480L, 480, 480, 0, written, head, rate, nowNs)
        // 插入的静音不占手机的 RTP 时间。补静音和 HAL 延迟期间停在上一包结尾，不能倒退 200ms。
        val afterPadEnd = t0 + 41 * 480L
        assertEquals(steadyEnd, clock.sampleTime(nowNs))
        assertEquals(steadyEnd, clock.sampleTime(nowNs + 200_000_000L))
        assertEquals(steadyEnd + 240, clock.sampleTime(nowNs + 205_000_000L))

        // 模拟手机暂停 10 秒不再发包：sampleTime 最多前进到 afterPadEnd 即停住，绝不继续漂移
        assertEquals(afterPadEnd, clock.sampleTime(nowNs + 10_000_000_000L))
    }

    @Test
    fun partialUnderrunPaddingDrainsOldAudioBeforeHoldingSilence() {
        val rate = 48000
        val clock = AudioClock(clock = rate, rate = rate, defaultHalMs = 80) // 3840 帧
        val t0 = 200_000L
        var written = 0L
        var head = 0L
        var nowNs = 1_000_000_000L

        // 稳态播放 40 包有线 PCM（每包 480 帧 = 10ms，稳态缓冲 120ms = 5760 帧）
        for (i in 0 until 40) {
            written += 480
            head = (written - 5_760L).coerceAtLeast(0L)
            nowNs += 10_000_000L
            clock.onWritten(t0 + i * 480L, 480, 480, 0, written, head, rate, nowNs)
        }
        val steadyEnd = t0 + 40 * 480L

        // 模拟延迟上报的欠载：缓冲里仍有 100ms（4800 帧）旧音乐 + 80ms（3840 帧）HAL 未播完，此时补了 200ms（9600 帧）静音
        head = written - 4_800L
        written += 9_600L + 480L
        nowNs += 10_000_000L
        clock.onWritten(t0 + 40 * 480L, 480, 480, 0, written, head, rate, nowNs)
        assertEquals("还有 180ms 旧音频未出喇叭，绝不能瞬间向前跳到 steadyEnd", steadyEnd - 8_640L, clock.sampleTime(nowNs))

        // 接下来 180ms（18 包）继续平滑播完剩余旧音乐
        for (k in 1..18) {
            written += 480
            head += 480
            nowNs += 10_000_000L
            clock.onWritten(t0 + (40 + k) * 480L, 480, 480, 0, written, head, rate, nowNs)
            if (k == 17) assertEquals(steadyEnd - 480L, clock.sampleTime(nowNs))
        }
        // 旧音频播完后进入 200ms 静音段：停在 steadyEnd 不倒退也不抢跑，200ms 后平滑衔接新音频
        assertEquals(steadyEnd, clock.sampleTime(nowNs))
        assertEquals(steadyEnd, clock.sampleTime(nowNs + 200_000_000L))
        assertEquals(steadyEnd + 480L, clock.sampleTime(nowNs + 210_000_000L))
    }

    @Test
    fun stoppingDuringPartialUnderrunStillPlaysTheBufferedTail() {
        val clock = AudioClock(48000, 48000, 80)
        val end = 219_200L
        // 补静音前尚有 100ms 音乐排队和 80ms HAL 延迟。补 20ms 静音后又写入 100ms 音乐。
        clock.onWritten(200_000, 19_200, 19_200, 0, 19_200, 13_440, 48000, 0)
        repeat(10) { i ->
            val frames = i * 480L
            clock.onWritten(end + frames, 480, 480, 0, 20_640 + frames, 14_400 + frames, 48000, 20_000_000L + i * 10_000_000L)
        }
        // 手机停包后只有 feedback 查询，播放头不再由写入线程采样。
        assertEquals(end - 480, clock.sampleTime(190_000_000))
        assertEquals(end, clock.sampleTime(200_000_000))
        assertEquals(end, clock.sampleTime(220_000_000))
        assertEquals(end + 480, clock.sampleTime(230_000_000))
        assertEquals(end + 4_800, clock.sampleTime(1_000_000_000))
    }

    @Test
    fun stalePlaybackHeadCannotUndoReportedProgress() {
        for (advance in listOf(0L, 240L)) {
            val clock = AudioClock(48000, 48000, 80)
            clock.onWritten(200_000, 19_200, 19_200, 0, 19_200, 13_440, 48000, 0)
            clock.onWritten(219_200, 480, 480, 0, 20_640, 14_400, 48000, 20_000_000)
            val reported = clock.sampleTime(29_000_000)
            assertEquals(210_992L, reported)
            clock.onWritten(219_680, 480, 480, 0, 21_120, 14_400 + advance, 48000, 30_000_000)
            assertEquals("播放头仅前进 $advance 帧时不能回退", reported, clock.sampleTime(30_000_000))
            assertEquals(211_520L + advance, clock.sampleTime(50_000_000))
        }
    }

    @Test
    fun feedbackCrossesRtpWrapAndResetsOnRestart() {
        val clock = AudioClock(48000, 48000, 0)
        clock.onWritten(0xffff_ff00L, 480, 480, 0, 480, 160, 48000, 0)
        assertEquals(0xffff_ffa0L, clock.sampleTime(0))
        assertEquals(48L, clock.sampleTime(3_000_000))
        clock.onWritten(224, 480, 480, 0, 960, 160, 48000, 4_000_000)
        assertEquals(48L, clock.sampleTime(4_000_000))
        clock.onWritten(0, 480, 480, 0, 1440, 960, 48000, 5_000_000, restarted = true)
        assertEquals(0L, clock.sampleTime(5_000_000))
    }

    @Test
    fun opusClockConversionWraparoundAndHalCalibration() {
        // Opus RTP 时钟 16kHz，PCM 解码输出 48kHz，每包 960 帧 = 320 RTP 时钟单位
        val opusClock = AudioClock(clock = 16000, rate = 48000, defaultHalMs = 15) // 720 PCM 帧 = 240 clock
        val nearWrap = 0xFFFF_FE00L
        // 写入 10 包（9600 PCM 帧 = 3200 clock），head 落后 1440 PCM 帧（30ms = 480 clock）
        var written = 0L
        var nowNs = 10_000_000_000L
        for (i in 0 until 10) {
            written += 960
            nowNs += 20_000_000L
            val head = (written - 1440L).coerceAtLeast(0L)
            opusClock.onWritten((nearWrap + i * 320L) and 0xffffffffL, 960, 960, 0, written, head, 48000, nowNs)
        }
        // rtpEnd = (nearWrap + 3200) mod 2^32 = 2688；延迟 = (1440 + 720) * 16000 / 48000 = 720
        val expected = ((nearWrap + 3200L) - 720L) and 0xffffffffL
        assertEquals(expected, opusClock.sampleTime(nowNs))

        // HAL 延迟平滑校准：非法值（负数、>500ms）忽略，合法值向实测值收敛
        opusClock.updateHalLatency(-100L)
        opusClock.updateHalLatency(40_000L) // > 24000 (500ms)
        written += 960
        nowNs += 20_000_000L
        opusClock.onWritten((nearWrap + 10 * 320L) and 0xffffffffL, 960, 960, 0, written, written - 1440L, 48000, nowNs)
        val beforeCal = opusClock.sampleTime(nowNs)
        assertEquals(((nearWrap + 3520L) - 720L) and 0xffffffffL, beforeCal)

        // 合法实测 HAL = 4800 PCM 帧（100ms），多次平滑校准后收敛到实测值（误差 < 1ms）
        repeat(24) { opusClock.updateHalLatency(4800L) }
        written += 960
        nowNs += 20_000_000L
        opusClock.onWritten((nearWrap + 11 * 320L) and 0xffffffffL, 960, 960, 0, written, written - 1440L, 48000, nowNs)
        // HAL 从 15ms 调至 100ms，本包只过了 20ms。先保持已报位置，65ms 后新进度追上。
        assertEquals("延迟上调不能倒退", beforeCal, opusClock.sampleTime(nowNs))
        assertEquals(beforeCal, opusClock.sampleTime(nowNs + 60_000_000L))
        nowNs += 100_000_000L
        val afterCal = opusClock.sampleTime(nowNs)
        val expectedAfterCal = (nearWrap + 3840L - (480L + 1600L) + 1600L) and 0xffffffffL
        assertTrue("校准后应接近 100ms HAL: got=$afterCal expected=$expectedAfterCal", Math.abs(afterCal - expectedAfterCal) <= 10L)

        // RTP 重新计时（restarted = true）立即切到新基准
        written += 960
        nowNs += 20_000_000L
        opusClock.onWritten(500L, 960, 960, 0, written, written - 1440L, 48000, nowNs, restarted = true)
        assertEquals(500L, opusClock.sampleTime(nowNs))
    }
}
