package com.camry.play

import com.camry.play.carplay.PcmJoin
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PcmJoinTest {
    private fun samples(bytes: ByteArray) = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()

    @Test fun consecutiveMusicIsBitExactIncludingFullScaleSamples() {
        val join = PcmJoin(44100, 2)
        repeat(4) { packet ->
            val data = ByteArray(4096) { (it * 7 + packet).toByte() }
            val before = data.clone()
            join.apply(data, 0, data.size)
            assertArrayEquals(before, data)
        }
    }

    @Test fun missingPacketJoinsEachChannelAcrossShortBuffersWithoutClipping() {
        val join = PcmJoin(48000, 2)
        val tail = ByteArray(4)
        samples(tail).put(Short.MAX_VALUE).put(Short.MIN_VALUE)
        join.apply(tail, 0, 4)
        join.gap()
        var left = 32767
        var right = -32768
        repeat(4) {
            val data = ByteArray(12 + 32 * 4) { 42 }
            val s = samples(data)
            s.position(6)
            repeat(32) { s.put(Short.MIN_VALUE).put(Short.MAX_VALUE) }
            join.apply(data, 12, 128)
            assertTrue(data.take(12).all { it == 42.toByte() })
            repeat(32) { i ->
                val l = s.get(6 + 2 * i).toInt()
                val r = s.get(7 + 2 * i).toInt()
                assertTrue(left - l in 0..684)
                assertTrue(r - right in 0..684)
                left = l
                right = r
            }
        }
        assertEquals(-32768, left)
        assertEquals(32767, right)
    }

    @Test fun resumeAfterSilenceStartsAtZeroInsteadOfLastMusicSample() {
        val join = PcmJoin(44100, 1)
        val b = ByteArray(200)
        val s = samples(b)
        repeat(100) { s.put(22000) }
        join.apply(b, 0, b.size)
        join.gap(silence = true)
        join.apply(b, 0, b.size)
        assertEquals(250, s[0].toInt())
        assertEquals(22000, s[87].toInt())
        assertEquals(22000, s[99].toInt())
    }

    @Test fun incompleteStereoFramesNeverEnterWriteRetryLoop() {
        val feed = Audio.Feed({ fail("不应计入帧数") }, { fail("不应等待超时") })
        assertFalse(feed.push(6, 4) { error("不应写入") })
        assertFalse(feed.push(8, 4) { 2 })
    }
}
