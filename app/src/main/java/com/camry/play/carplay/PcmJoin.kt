package com.camry.play.carplay

/**
 * 音乐缺包时上一包的尾部已交给音轨，直接拼上下一包可能产生很大的瞬时跳变。
 * 只在断点后的 2 毫秒内从各声道最后一个采样过渡到原声，不增减帧，连续播放不改采样。
 */
internal class PcmJoin(rate: Int, private val channels: Int) {
    private val frames = (rate / 500).coerceAtLeast(1)
    private val last = IntArray(channels)
    private val from = IntArray(channels)
    private var step = frames

    fun gap(silence: Boolean = false) {
        if (silence) last.fill(0)
        last.copyInto(from)
        step = 0
    }

    private fun read(buf: ByteArray, i: Int) = (buf[i].toInt() and 255) or (buf[i + 1].toInt() shl 8)

    /** 调用方保证是完整的 16 位小端 PCM 帧；异常短包或越界直接跳过以防崩溃。 */
    fun apply(buf: ByteArray, off: Int, length: Int) {
        val frameBytes = channels * 2
        if (frameBytes <= 0 || length < frameBytes || length % frameBytes != 0 || off < 0 || off > buf.size - length) return
        val end = off + length
        var i = off
        while (step < frames && i < end) {
            step++
            for (c in 0 until channels) {
                val sample = (from[c] * (frames - step) + read(buf, i) * step) / frames
                buf[i++] = sample.toByte()
                buf[i++] = (sample shr 8).toByte()
            }
        }
        for (c in 0 until channels) last[c] = read(buf, end - (channels - c) * 2)
    }
}
