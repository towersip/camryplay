package com.camry.play

import com.camry.play.carplay.AudioPackets
import com.camry.play.carplay.matchesAudioStream
import org.junit.Assert.*
import org.junit.Test

class AudioPacketsTest {
    private val buf = ByteArray(16)
    private val played = mutableListOf<Int>()
    private fun packet(seq: Int): ByteArray {
        buf[2] = (seq ushr 8).toByte()
        buf[3] = seq.toByte()
        buf[12] = buf[2]
        buf[13] = buf[3]
        return buf
    }
    private fun queue(music: Boolean = true) = AudioPackets(music) { b, n ->
        assertEquals(4, n)
        assertEquals(b[2], b[12])
        assertEquals(b[3], b[13])
        played.add(((b[12].toInt() and 255) shl 8) or (b[13].toInt() and 255))
        b[12] = 0 // 模拟后续 PCM 原地改写
    }

    @Test fun orderedPacketsUseReceiveBufferAndIgnoreInvalidLengths() {
        var calls = 0
        val q = AudioPackets(true) { b, _ -> assertSame(buf, b); calls++ }
        q.offer(packet(1), 0, 0)
        q.offer(packet(2), 5, 0)
        repeat(100) {
            q.offer(packet(it), 4, it.toLong())
            assertEquals(it + 1, calls)
            assertEquals(0, q.timeout(it.toLong()))
        }
        assertEquals(0L, q.missed)
    }

    @Test fun reorderedPacketsSurviveBufferReuseDuplicatesAndWrap() {
        val q = queue()
        for (i in listOf(65533, 1, 65535, 65535, 0, 65534, 65535, 1, 2)) q.offer(packet(i), 4, 0)
        assertEquals(listOf(65533, 65534, 65535, 0, 1, 2), played)
        assertEquals(3, q.recovered)
        assertEquals(0L, q.missed)
        assertEquals(0, q.timeout(0))
    }

    @Test fun aPauseDoesNotStrandTheLastPacketsOrExtendTheDeadline() {
        val q = queue()
        q.offer(packet(1), 4, 0)
        q.offer(packet(5), 4, 10)
        q.offer(packet(3), 4, 40)
        assertEquals(2, q.timeout(40))
        assertEquals(listOf(1), played)
        assertEquals(0, q.timeout(42))
        q.offer(packet(2), 4, 43)
        q.offer(packet(6), 4, 44)
        assertEquals(listOf(1, 3, 5, 6), played)
        assertEquals(2L, q.missed)
    }

    @Test fun wideGapsDrainInOrderAndRestartDiscardsOldAudio() {
        val q = queue()
        for (i in listOf(3000, 3003, 3002, 3010, 3012, 1, 2)) q.offer(packet(i), 4, 1)
        assertEquals(0, q.timeout(100))
        assertEquals(listOf(3000, 3002, 3003, 3010, 1, 2), played)
        assertEquals(7L, q.missed)
    }

    @Test fun voiceNeverWaitsForMissingPackets() {
        val q = queue(false)
        for (i in listOf(1, 3, 2, 4)) q.offer(packet(i), 4, 0)
        assertEquals(listOf(1, 3, 4), played)
        assertEquals(1L, q.missed)
    }

    @Test fun arrivingAfterDeadlineCannotReplayAnExpiredPacket() {
        val q = queue()
        q.offer(packet(8), 4, 0)
        q.offer(packet(10), 4, 10)
        q.offer(packet(9), 4, 45)
        q.offer(packet(11), 4, 46)
        assertEquals(listOf(8, 10, 11), played)
        assertEquals(0, q.timeout(46))
        assertEquals(1L, q.missed)
    }

    @Test fun repeatedWirelessBurstsAreDeliveredOnceAcrossWrap() {
        val q = queue()
        repeat(2000) {
            for (i in intArrayOf(0, 3, 4, 2, 1)) q.offer(packet(63000 + 5 * it + i), 4, it * 50L)
        }
        assertEquals((63000 until 73000).map { it and 65535 }, played)
        assertEquals(0L, q.missed)
    }

    @Test fun closingAnAlertDoesNotStopMusicOrAReplacementStream() {
        val alert = mapOf("type" to 100L, "streamConnectionID" to 18L)
        assertTrue(matchesAudioStream(alert, 100, "alert", 18))
        assertFalse(matchesAudioStream(alert, 100, "alert", 19))
        assertFalse(matchesAudioStream(alert, 100, "media", 20))
        assertFalse(matchesAudioStream(alert, 101, "alert", 18))
        val purpose = mapOf("type" to 100L, "audioType" to "alert")
        assertTrue(matchesAudioStream(purpose, 100, "alert", 18))
        assertFalse(matchesAudioStream(purpose, 100, "media", 20))
        assertTrue(matchesAudioStream(mapOf("type" to 102L), 102, "media", 20))
    }
}
