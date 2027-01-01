package com.camry.play.carplay

/**
 * 一路音频的包是怎么到的，只为断声时查得出原因：是手机自己停了、路上晚了、丢了，还是我们处理得慢。
 * 每包只算几个数，不分配内存；断了才拼字。[clock] 是包头里时间戳的时钟。
 */
class Arrivals(private val clock: Int) {
    /** 离上一包多久（毫秒）。 */
    var waited = 0
        private set

    /** 手机给这一包和上一包打的时间差多少（毫秒）；-1 是对不上，手机重新开始数了。 */
    var phone = 0
        private set

    /** 中间少了几包。 */
    var lost = 0
        private set

    /** 比这一路到得最快的包晚了多少（毫秒）。 */
    var late = 0
        private set

    /** 上一包我们自己处理了多久（毫秒）。 */
    var busy = 0
        private set

    /** 手机自己停了一阵才接着发：它打的时间也跟着跳了，本来就没有声音，不算断。 */
    val paused get() = lost == 0 && phone >= 100 && late < phone / 4

    private var started = false
    private var at = 0L
    private var time = 0
    val rtpTime: Long get() = time.toLong() and 0xffffffffL
    private var sequence = 0
    private var firstAt = 0L
    private var sent = 0L           // 从 [firstAt] 那一包起，手机的时间走了多少
    private var best = 0L

    /** 到了一包，[head] 是 12 字节包头在 [buf] 里的位置。 */
    fun packet(buf: ByteArray, head: Int, now: Long) {
        val s = (buf[head + 2].toInt() and 0xff shl 8) or (buf[head + 3].toInt() and 0xff)
        val t = (buf[head + 4].toInt() and 0xff shl 24) or (buf[head + 5].toInt() and 0xff shl 16) or
            (buf[head + 6].toInt() and 0xff shl 8) or (buf[head + 7].toInt() and 0xff)
        if (!started) {
            started = true
            restart(now)
        } else {
            waited = (now - at).toInt()
            lost = ((s - sequence).toShort() - 1).coerceAtLeast(0)
            val step = t - time
            val ms = step * 1000L / clock
            if (step < 0 || ms > waited + 2000L) {
                phone = -1
                restart(now)
            } else {
                phone = ms.toInt()
                sent += step
                val lag = now - firstAt - sent * 1000 / clock
                if (lag < best) best = lag
                late = (lag - best).toInt()
            }
        }
        at = now
        time = t
        sequence = s
    }

    /** 这一包处理完了。 */
    fun done(now: Long) {
        busy = (now - at).toInt()
    }

    private fun restart(now: Long) {
        firstAt = now
        sent = 0
        best = 0
        late = 0
    }

    /** 断声那一行后半句。[left] 是当时缓冲里还剩多少毫秒。 */
    fun describe(left: Int): String =
        "离上一包 $waited 毫秒，手机的时间走了 ${if (phone < 0) "（重新计时）" else "$phone 毫秒"}，比最快的包晚 $late 毫秒，" +
            "丢 $lost 包，缓冲剩 $left 毫秒，上一包处理 $busy 毫秒"
}
