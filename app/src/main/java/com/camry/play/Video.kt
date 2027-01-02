package com.camry.play

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * H.264 硬解上屏。画面流的线程把帧塞进解码器，另一个线程把解出来的帧放到 Surface 上；
 * 两边每帧都不分配内存。
 * 有 Surface 就把解码器建好等着（解码参数随码流来），没有 Surface 时帧直接丢掉；
 * Surface 回来以后重建解码器，等手机的下一个关键帧。
 */
object Video {
    const val WIDTH = 1280
    const val HEIGHT = 720

    /** 界面退到后台时，主线程最多等解码器这么久（毫秒）。 */
    private const val STOP_MS = 300L

    /**
     * 界面从后台回来，新解码器还没放出第一张画面时，每隔这么久（毫秒）再要一个关键帧，最多 [ASKS] 次。
     * iPhone 的解码参数写着最多留 4 帧，车机的硬解就真要再收到 4 帧才放第一张；手机画面静止时没有后续的帧，
     * 不补的话会一直黑着，点一下才亮（2026-12-25 台架实测）。
     */
    private const val ASK_MS = 150L
    private const val ASKS = 20

    /**
     * 解码器建不起来，或者一张都没放就出错：隔这么久（毫秒）再建，连着 [TRIES] 次不成就不试了，等界面下次回到前台。
     * 系统的媒体服务重启时会有一小会儿建不出来。
     */
    private const val RETRY_MS = 1000L
    internal const val TRIES = 10

    interface Host {
        /** 需要手机重发一个关键帧。 */
        fun needKeyFrame()

        /** 这次会话的第一帧。[shown] 是 false 表示帧到了但没有地方显示（界面在后台）。 */
        fun onFirstFrame(shown: Boolean)

        fun log(msg: String)
    }

    @Volatile
    var host: Host? = null

    private val lock = Any()
    @Volatile private var startGate: CountDownLatch? = null

    /** Surface 每来一次、没一次就加一。系统每次给的是同一个 Surface 对象，靠它认不出换没换过。在 [lock] 里动。 */
    private var turn = 0
    private var activeSurface: Surface? = null
    private var keeping = false

    /** 建一个已经开始工作的解码器、等一会儿。测试里换成假的。 */
    internal var make: (Surface) -> MediaCodec = ::create
    internal var nap: (Long) -> Unit = Thread::sleep

    @Volatile
    private var codec: MediaCodec? = null

    /** SPS、PPS，起始码格式。每个新建的解码器都要先喂一次。 */
    @Volatile
    private var sets: ByteArray? = null

    /** 已经喂过解码参数、并且从关键帧开始接上了的那个解码器。新会话不能沿用旧进度。 */
    @Volatile private var fed: MediaCodec? = null
    private var stallSince = 0L
    private var reviveAt = 0L
    @Volatile
    private var recovering: MediaCodec? = null
    @Volatile
    private var rxPrioThread: Thread? = null

    /** 我们的界面是不是在前台。出错时的日志和 [Boot] 用。 */
    @Volatile
    var front = false

    /** 解码器上一次自己出错的时刻。 */
    @Volatile
    private var failedAt = 0L

    @Volatile
    private var first = false
    private var askedAt = 0L

    /** 一次会话开始。 */
    fun begin() {
        synchronized(lock) {
            sets = null
            fed = null
            stallSince = 0L
            rxPrioThread = null
            first = false
        }
        wake()
    }

    /** 收帧与解码输出在不同线程，换窗口时只允许其中一方通知一次。 */
    private fun notifyFirst(c: MediaCodec?) {
        if (first) return
        val notify = synchronized(lock) {
            if (first || c !== codec || (c != null && sets == null)) false
            else {
                first = true
                true
            }
        }
        if (notify) host?.onFirstFrame(c != null)
    }

    /** 立即唤醒正在错峰等待创建的解码器线程（首页首帧画完或开始连接时调用）。 */
    fun wake() {
        startGate?.countDown()
    }

    /** 界面的 Surface 有了，或者没了（null）。在主线程调。[deferMs] 大于 0 时暂缓拉起 MediaCodec，避免与首帧抢占调度。 */
    fun surface(s: Surface?, deferMs: Long = 0L) {
        if (s != null) Startup.mark("画面窗口就绪")
        val old: MediaCodec?
        val mine: Int
        val gate = if (s != null && deferMs > 0L) CountDownLatch(1) else null
        val since = SystemClock.uptimeMillis() - failedAt
        if (s == null && failedAt != 0L && since < 3000) host?.log("解码器出错后 $since 毫秒，系统收走了画面")
        synchronized(lock) {
            mine = ++turn
            old = codec
            codec = null
            activeSurface = s
            keeping = s != null
            // 每一代 Surface 单独等待，换窗口只唤醒上一代，让它检查 turn 后退出。
            val previous = startGate
            startGate = gate
            previous?.countDown()
        }
        // Surface 要销毁了：先让解码器停下。只在界面进出后台时发生。
        // 不能一直等：解码器可能正在等这个 Surface 腾出一格，而我们不返回它就不会销毁，两边会互相等死
        // （2026-12-24 台架上卡死过）。到时间就返回，Surface 一销毁，解码器那边报错退出，自己就停了
        if (old != null) {
            val t = Thread({ release(old) }, "video-stop")
            t.start()
            t.join(STOP_MS)
            if (t.isAlive) host?.log("解码器 $STOP_MS 毫秒没停下来，不等了")
        }
        if (s != null) Thread({
            if (gate != null) {
                try {
                    gate.await(deferMs, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    // 提前结束等待，仍要核对窗口。
                }
                synchronized(lock) { if (turn != mine) return@Thread }
            }
            keep(s, mine)
        }, "video").start()
    }

    /** 让解码器一直在，直到这个 Surface 没了：出错就重建。 */
    private fun keep(s: Surface, mine: Int) {
        try {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
            var fails = 0
            while (true) {
                val frames = run(s, mine)
                if (frames < 0) return
                if (frames > 0) fails = 0           // 刚才还好好的：马上重建
                else if (++fails < TRIES) nap(RETRY_MS)
                else {
                    host?.log("解码器连着 $TRIES 次没建成，稍后有新画面再试")
                    return
                }
                synchronized(lock) { if (turn != mine) return }
            }
        } finally {
            synchronized(lock) { if (turn == mine) keeping = false }
        }
    }

    private fun create(s: Surface): MediaCodec {
        val c = MediaCodec.createDecoderByType("video/avc")
        try {
            val f = MediaFormat.createVideoFormat("video/avc", WIDTH, HEIGHT)
            // 车机的硬解默认攒几帧、排好顺序才放。投屏的帧本来就是按顺序来的：叫它解一帧放一帧。
            // 这个参数是车机系统的媒体库自己认的（2026-12-29 台架，iPhone：从塞进去到取出来 26～47 毫秒降到 7～10 毫秒，
            // 画面停下时最后几帧也不再压着）
            f.setString("disreorder", "1")
            c.configure(f, s, null, 0)
            c.start()
        } catch (e: RuntimeException) {
            release(c)                          // 不放掉的话硬解一直被它占着
            throw e
        }
        return c
    }

    private fun release(c: MediaCodec) {
        try {
            c.release()
        } catch (e: RuntimeException) {
        }
    }

    /** 建解码器，然后一直把解出来的帧放到屏幕上，直到解码器被释放（返回 -1）或者出错（返回放了几帧）。 */
    private fun run(s: Surface, mine: Int): Int {
        val began = SystemClock.uptimeMillis()
        val c = try {
            make(s)
        } catch (e: Exception) {
            host?.log("解码器建不起来：${e.message}")
            return 0
        }
        val stale = synchronized(lock) {
            if (turn == mine) codec = c
            turn != mine
        }
        if (stale) {
            release(c)   // 硬解释放可能阻塞，不能拿着主线程换窗口所需的锁。
            return -1
        }
        // 会话已经在跑（界面从后台回来）：要一个关键帧才能接上
        val back = sets != null
        if (back) host?.needKeyFrame()

        val info = MediaCodec.BufferInfo()
        var failure: RuntimeException? = null
        var drawing = false
        var frames = 0
        var asks = 0
        try {
            while (true) {
                drawing = false
                val waiting = back && frames == 0 && asks < ASKS
                val i = c.dequeueOutputBuffer(info, if (waiting) ASK_MS * 1000 else -1)
                if (i < 0) {
                    if (waiting && i == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        asks++
                        host?.needKeyFrame()
                    }
                    continue
                }
                drawing = true
                c.releaseOutputBuffer(i, true)
                frames++
                if (frames == 1) Startup.firstFrame()
                if (back && frames == 1) host?.log("切回后 ${SystemClock.uptimeMillis() - began} 毫秒出画面，补要了 $asks 次关键帧")
                notifyFirst(c)
            }
        } catch (e: RuntimeException) {
            // 解码器被释放了（正常）、媒体服务重启或它自己出了错
            failure = e
        }
        val broken: Boolean
        synchronized(lock) {
            broken = codec === c
            if (broken) codec = null
        }
        if (recovering === c) recovering = null
        if (!broken) return -1
        failedAt = SystemClock.uptimeMillis()
        host?.log("解码器出错，重建：${if (drawing) "上屏" else "取画面"}时，${reason(failure)}，已放 $frames 帧，" +
            "界面在${if (front) "前台" else "后台"}，画面${if (s.isValid) "还在" else "已被收走"}")
        release(c)
        return frames
    }

    /** 错误的类型和系统给的说明。 */
    internal fun reason(e: RuntimeException?): String =
        if (e is MediaCodec.CodecException) "解码器报错 ${e.diagnosticInfo}（${if (e.isTransient) "暂时的" else if (e.isRecoverable) "可恢复" else "不可恢复"}）"
        else "${e?.javaClass?.simpleName} ${e?.message ?: "没有说明"}"

    /** 解码参数到了。在画面流的线程上调。 */
    fun config(sets: ByteArray) {
        this.sets = sets
        fed = null
        stallSince = 0L
    }

    /** 一帧（起始码格式），从 buf 的当前位置到末尾。在画面流的线程上调；buf 用完就可以复用。 */
    fun frame(buf: ByteBuffer, key: Boolean) {
        val cur = Thread.currentThread()
        if (rxPrioThread !== cur) {
            rxPrioThread = cur
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
        }
        val c = codec
        if (c == null) {
            notifyFirst(null)
            maybeRevive()
            return
        }
        if (c !== fed) {
            // 新的解码器，或者上一帧没塞进去：从关键帧重新接上，前面先喂解码参数
            if (!key) {
                askKey()
                return
            }
            val s = sets ?: return
            if (!put(c, ByteBuffer.wrap(s), MediaCodec.BUFFER_FLAG_CODEC_CONFIG)) {
                noteStall(c)
                return
            }
            fed = c
        }
        if (!put(c, buf, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)) {
            fed = null
            noteStall(c)
            askKey()
        } else {
            stallSince = 0L
        }
    }

    /** 硬解卡死自愈：连续 2 秒塞不进任何帧（i.MX6 VPU 偶发无响应），主动释放当前解码器触发 keep() 重建，防止行车画面永久定格。 */
    private fun noteStall(c: MediaCodec) {
        val now = SystemClock.uptimeMillis()
        if (stallSince == 0L) {
            stallSince = now
            return
        }
        if (now - stallSince < 2000L || codec !== c || recovering === c) return
        stallSince = 0L
        recovering = c
        host?.log("硬解连续 2 秒塞不进画面，主动释放并重建")
        Thread({ release(c) }, "video-recover").apply {
            isDaemon = true
            start()
        }
    }

    /** 若先前因媒体服务重启超过重试上限而退出，前台画面还在且仍有新帧到来时每隔 5 秒尝试拉回解码器。 */
    private fun maybeRevive() {
        val now = SystemClock.uptimeMillis()
        if (now - reviveAt < 5000L) return
        val s: Surface
        val mine: Int
        synchronized(lock) {
            if (keeping || codec != null) return
            val cur = activeSurface ?: return
            if (!cur.isValid) return
            s = cur
            mine = turn
            keeping = true
        }
        reviveAt = now
        Thread({ keep(s, mine) }, "video").start()
    }

    /** 塞不进去（解码器 20 毫秒内腾不出输入缓冲，或者已经被释放）返回 false。 */
    private fun put(c: MediaCodec, buf: ByteBuffer, flags: Int): Boolean {
        val len = buf.remaining()
        try {
            val i = c.dequeueInputBuffer(20000)
            if (i < 0) return false
            val b = c.getInputBuffer(i)
            if (b == null || b.capacity() < len) {
                c.queueInputBuffer(i, 0, 0, 0, 0)
                return false
            }
            b.clear()
            b.put(buf)
            c.queueInputBuffer(i, 0, len, System.nanoTime() / 1000, flags)
            return true
        } catch (e: RuntimeException) {
            return false
        }
    }

    /** 关键帧半秒内只要一次。 */
    private fun askKey() {
        val now = SystemClock.uptimeMillis()
        if (now - askedAt < 500) return
        askedAt = now
        host?.needKeyFrame()
    }
}
