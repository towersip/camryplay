package com.camry.play.carplay

/** 每个音频接收线程独占。只接收校验已通过的 RTP 包，保留 12 字节头给 Arrivals。 */
internal class AudioPackets(music: Boolean, private val output: Output) {
    fun interface Output {
        fun play(buf: ByteArray, length: Int)
    }

    // 顺序到达直接交给解码器。只在音乐缺包时等一下，通话、Siri 和提示音不等。
    private val slots = Array(if (music) 4 else 0) { ByteArray(PACKET_BYTES) }
    private val lengths = IntArray(slots.size)
    private var last = -1
    private var count = 0
    private var deadline = 0L

    var recovered = 0
        private set
    var missed = 0L
        private set

    private fun seq(buf: ByteArray) = ((buf[2].toInt() and 255) shl 8) or (buf[3].toInt() and 255)
    private fun distance(buf: ByteArray) = (seq(buf) - last).toShort().toInt()

    /** length 为净载荷长度。接收缓冲会立即复用，只有乱序包才复制。 */
    fun offer(buf: ByteArray, length: Int, nowMs: Long) {
        if (length <= 0 || length > PACKET_BYTES - 12 || length > buf.size - 12) return
        if (count != 0 && nowMs >= deadline) drain(true)
        val ahead = distance(buf)
        if (last < 0 || ahead <= -1000) {
            // 手机重新编号，旧流的待播包不能混入新流。
            lengths.fill(0)
            count = 0
        } else if (ahead <= 0) {
            return
        } else if (ahead > 1) {
            if (ahead <= slots.size) {
                val i = seq(buf) % slots.size
                if (lengths[i] != 0) return
                buf.copyInto(slots[i], 0, 0, length + 12)
                lengths[i] = length
                if (count++ == 0) deadline = nowMs + WAIT_MS
                return
            }
            drain(true)
            missed += distance(buf) - 1
        }
        last = seq(buf)
        output.play(buf, length)
        if (count != 0) drain(false)
    }

    /** 只在有缺口时设置接收超时。即使手机此时暂停，已收到的最后几包也不会一直压着。 */
    fun timeout(nowMs: Long): Int {
        if (count == 0) return 0
        if (nowMs < deadline) return (deadline - nowMs).toInt()
        drain(true)
        return 0
    }

    private fun drain(force: Boolean) {
        while (count > 0) {
            var next = -1
            var ahead = Int.MAX_VALUE
            for (i in slots.indices) {
                if (lengths[i] == 0) continue
                val d = distance(slots[i])
                if (d < ahead) {
                    next = i
                    ahead = d
                }
            }
            if (!force && ahead != 1) return
            if (!force) recovered++
            missed += ahead - 1
            val n = lengths[next]
            lengths[next] = 0
            count--
            last = seq(slots[next])
            output.play(slots[next], n)
        }
    }

    companion object {
        const val PACKET_BYTES = 2048
        const val WAIT_MS = 32L
    }
}

/** 同一种主声道可以同时有媒体、播报等用途。手机给了连接号时，以连接号为准。 */
internal fun matchesAudioStream(request: Map<*, *>, type: Int, purpose: String, connection: Long): Boolean {
    if (request["type"] != type.toLong()) return false
    val id = request["streamConnectionID"]
    if (id != null) return id == connection
    val use = request["audioType"]
    return use == null || use == purpose
}
