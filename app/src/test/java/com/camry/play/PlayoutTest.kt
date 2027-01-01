package com.camry.play

import com.camry.play.carplay.Playout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 出声节奏的判断：垫底、欠载后补静音、时钟漂移微调。用一个假的「系统播放缓冲」来跑。 */
class PlayoutTest {
    private val rate = 48000
    private val target = 7200          // 150 毫秒
    private val packet = 1024

    /** 假的系统缓冲：按给定的速率消耗，放空一回记一次欠载。 */
    private class Device(private val capacity: Int) {
        var head = 0.0
        var underruns = 0
        var playing = false
        private var empty = false
        fun run(p: Playout, frames: Double) {
            if (!playing) {
                if (p.written - head < p.target) return
                playing = true
            }
            val have = p.written - head
            if (frames > have) {
                head += have
                if (!empty) underruns++
                empty = true
            } else {
                head += frames
                empty = false
            }
        }
        fun room(p: Playout) = capacity - (p.written - head)
    }

    /** 手机每 [phone] 个车机采样时间送来一包；跑 [seconds] 秒。返回补过的静音帧数。 */
    private fun play(p: Playout, d: Device, seconds: Int, phone: Double, stall: IntRange? = null): Long {
        var padded = 0L
        var n = 0
        val packets = (seconds * rate / phone).toInt()
        while (n < packets) {
            // 卡住的那一段包不来，之后一起到
            val late = stall != null && n in stall
            if (!late) {
                val burst = if (stall != null && n == stall.last + 1) stall.count() + 1 else 1
                for (k in 0 until burst) {
                    val pad = p.before(d.head.toLong(), d.underruns)
                    assertTrue(pad >= 0 && pad <= p.target)
                    padded += pad
                    p.wrote(pad)
                    p.wrote(packet)
                }
            }
            // 这一包的时间里，系统按现在的播放速率放掉这么多
            d.run(p, phone * p.speed / rate)
            n++
        }
        return padded
    }

    @Test
    fun delayedUnderrunCounterDoesNotPadHealthyAudioTwice() {
        val p = Playout(rate, target)
        p.before(0, 0)
        p.wrote(target)
        assertEquals(target, p.before(target.toLong(), 0))
        p.wrote(target + packet)
        assertEquals(0, p.before(target.toLong(), 1))
        assertEquals(1, p.gaps)
    }

    @Test
    fun steadyStreamIsLeftAlone() {
        val p = Playout(rate, target)
        val d = Device(target * 3)
        assertEquals(0, play(p, d, 600, packet.toDouble()))
        assertEquals(rate, p.speed)
        assertEquals(0, p.gaps)
        assertEquals(0, d.underruns)
    }

    @Test
    fun aStallCostsOneGapNotMany() {
        val p = Playout(rate, target)
        val d = Device(target * 3)
        // 第 2000 包起卡 12 包（256 毫秒，比垫底长），然后一起到
        val padded = play(p, d, 300, packet.toDouble(), 2000..2011)
        assertEquals(1, d.underruns)
        assertEquals(1, p.gaps)
        // 断了以后垫底补回来了，后面没有再断；迟到的包一起涌进来多出的那一截，几分钟内靠微调消化掉，回到原速
        assertTrue(padded in 1..target.toLong())
        assertEquals(rate, p.speed)
        assertTrue((p.written - d.head) < target * 1.3)
        // 比垫底短的卡顿不断声
        val q = Playout(rate, target)
        val e = Device(target * 3)
        assertEquals(0, play(q, e, 120, packet.toDouble(), 2000..2004))
        assertEquals(0, e.underruns)
    }

    @Test
    fun clockDriftIsTrimmedWithoutGaps() {
        // 手机的时钟快万分之三：不处理的话每小时多出一秒，缓冲迟早顶满。跑两小时
        val fast = Playout(rate, target)
        val d = Device(target * 3)
        var top = rate
        var bottom = rate
        for (minute in 0 until 120) {
            play(fast, d, 60, packet / 1.0003)
            top = maxOf(top, fast.speed)
            bottom = minOf(bottom, fast.speed)
            assertTrue("缓冲不该顶满", d.room(fast) > packet)
        }
        assertEquals(0, d.underruns)
        assertEquals(rate, bottom)                               // 从不往慢里调
        assertTrue(top > rate && top <= rate + rate * 3 / 1000)  // 调得动，最多千分之三

        // 平常的偏差是十万分之几：绝大部分时间是原速，不做重采样
        val usual = Playout(rate, target)
        val u = Device(target * 3)
        var plain = 0
        for (minute in 0 until 240) {
            play(usual, u, 60, packet / 1.00003)
            if (usual.speed == rate) plain++
        }
        assertEquals(0, u.underruns)
        assertTrue("原速的时间 $plain / 240 分钟", plain > 200)

        // 手机慢万分之三：垫底慢慢掉，调慢一点接住，不断声
        val slow = Playout(rate, target)
        val e = Device(target * 3)
        var low = rate
        for (minute in 0 until 120) {
            play(slow, e, 60, packet / 0.9997)
            low = minOf(low, slow.speed)
        }
        assertEquals(0, e.underruns)
        assertTrue(low < rate && low >= rate - rate * 3 / 1000)
    }

    @Test
    fun realtimeCallCapsLatencyAndCatchesUpQuickly() {
        val callTarget = rate * 30 / 1000          // 30 ms
        val p = Playout(rate, callTarget, realtime = true, dropCapFrames = (rate * 110 / 1000).toLong())
        p.before(0, 0)
        // 音轨尚未真正起播（head == 0）时绝不能丢包，防止 minBufferSize > 90ms 时永久静音死锁
        p.wrote(rate * 150 / 1000)
        assertTrue("未起播（head == 0）时不应丢包", !p.shouldDrop(0))
        assertEquals(0, p.trimmed)
        // 起播（head > 0）后，未超过自定义起播底线 110ms 不丢包；超过后才主动丢旧帧控延迟
        val head100 = (rate * 50 / 1000).toLong()   // queued = 100ms <= 110ms
        assertTrue("未超 dropCapFrames 时不应丢包", !p.shouldDrop(head100))
        val head20 = (rate * 20 / 1000).toLong()    // queued = 130ms > 110ms
        assertTrue("起播后积压超限应触发控延迟丢帧", p.shouldDrop(head20))
        assertEquals(1, p.trimmed)
        // 消耗回 40ms 后不再丢帧，并快速提速追回 30ms 垫底（明显高于音乐 0.3%，且不超过 1.2% 避免变调）
        val head = (rate * 110 / 1000).toLong()     // queued = 40ms
        assertTrue(!p.shouldDrop(head))
        repeat(16) { p.before(head, 0) }
        assertTrue("实时通话应提速收敛，当前 ${p.speed}", p.speed > rate + rate * 3 / 1000)
        assertTrue("实时通话提速应控制在 1.2% 内，当前 ${p.speed}", p.speed <= rate + rate * 6 / 500)
    }
}
