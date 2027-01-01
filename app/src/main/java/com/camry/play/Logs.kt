package com.camry.play

import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** 定长的环形日志缓冲。写入不分配对象，可以在任何线程调用。 */
class LogRing(private val cap: Int) {
    /** 读日志用的游标：从 [from] 这一行读起，一次最多读 [n] 行。每个读的人各用各的。 */
    class Cursor(n: Int) {
        val time = LongArray(n)
        val tone = ByteArray(n)
        val text = arrayOfNulls<String>(n)
        var from = 0
        var count = 0
    }

    private val time = LongArray(cap)
    private val tone = ByteArray(cap)
    private val text = arrayOfNulls<String>(cap)
    private var next = 0

    /** 清空以来一共写过多少行，也是下一行的序号。 */
    @Volatile
    var seq = 0
        private set

    @Volatile
    var size = 0
        private set

    @Synchronized
    fun add(t: Long, tone: Int, s: String) {
        time[next] = t
        this.tone[next] = tone.toByte()
        text[next] = s
        next = (next + 1) % cap
        if (size < cap) size++
        seq++
    }

    @Synchronized
    fun clear() {
        text.fill(null)
        next = 0
        size = 0
        seq = 0
    }

    /**
     * 从游标的位置起按时间先后读，读到的行数放在 [Cursor.count]，游标前移。
     * 已经被覆盖掉的行会跳过。
     */
    @Synchronized
    fun read(c: Cursor) {
        if (c.from > seq || c.from < seq - size) c.from = seq - size
        var n = 0
        while (c.from < seq && n < c.text.size) {
            val i = ((next - (seq - c.from)) % cap + cap) % cap
            c.time[n] = time[i]
            c.tone[n] = tone[i]
            c.text[n] = text[i]
            n++
            c.from++
        }
        c.count = n
    }
}

/**
 * 日志。界面上是一条按时间排的流，不分模块。
 * 核心日志一直记；全部日志只在调试模式开着时记。热路径（每帧、每包）不要打日志。
 */
object Logs {
    const val INFO = 0
    const val OK = 1
    const val WARN = 2

    val core = LogRing(512)
    val all = LogRing(2048)

    /** 调试模式。 */
    @Volatile
    var verbose = false

    /** 有新日志时在主线程调一次，最多每半秒一次：投屏时日志多，日志页刷得太勤会和声音抢处理器。只在主线程设置。 */
    var onChange: Runnable? = null

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var pending = false
    private val notify = Runnable {
        pending = false
        onChange?.run()
    }
    private val lock = Object()

    @Volatile
    private var writing = false

    /** 核心日志：连接里程碑、HUD 发送、曲目、方控、错误。每行自己把话说全。 */
    fun core(msg: String, tone: Int = INFO) {
        val t = System.currentTimeMillis()
        core.add(t, tone, msg)
        put(t, tone, msg)
    }

    fun ok(msg: String) = core(msg, OK)

    fun warn(msg: String) = core(msg, WARN)

    /** 全部日志：协议细节。调试模式关着时连字符串都不会拼。 */
    inline fun v(msg: () -> String) {
        if (verbose) put(System.currentTimeMillis(), INFO, msg())
    }

    fun put(t: Long, tone: Int, msg: String) {
        all.add(t, tone, msg)
        if (writing) synchronized(lock) { lock.notify() }
        if (!pending) {
            pending = true
            main.postDelayed(notify, 500)
        }
    }

    fun clear() {
        core.clear()
        all.clear()
        main.post(notify)
    }

    /** 开始把日志写到 app 自己的目录里，一天一个文件，留三天。 */
    fun start(dir: File) {
        if (writing) return
        writing = true
        Thread({ writeLoop(dir) }, "log").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }

    /** 把内存里的日志写成文本。[coreOnly] 只要核心日志。在后台线程调用。 */
    fun dump(out: OutputStream, coreOnly: Boolean) {
        val ring = if (coreOnly) core else all
        val c = LogRing.Cursor(64)
        val sb = StringBuilder(4096)
        c.from = 0
        while (true) {
            ring.read(c)
            if (c.count == 0) break
            sb.setLength(0)
            for (i in 0 until c.count) line(sb, c.time[i], c.tone[i].toInt(), c.text[i]!!)
            out.write(sb.toString().toByteArray())
        }
        out.flush()
    }

    private val tz: TimeZone = TimeZone.getDefault()

    /** 一行的时间部分：时:分:秒.毫秒，按车机时区。 */
    fun clock(sb: StringBuilder, t: Long) {
        val ms = (((t + tz.getOffset(t)) % 86400000 + 86400000) % 86400000).toInt()
        two(sb, ms / 3600000); sb.append(':')
        two(sb, ms / 60000 % 60); sb.append(':')
        two(sb, ms / 1000 % 60); sb.append('.')
        sb.append((ms % 1000 / 100 + '0'.code).toChar()); two(sb, ms % 100)
    }

    private fun two(sb: StringBuilder, v: Int) {
        sb.append((v / 10 + '0'.code).toChar()).append((v % 10 + '0'.code).toChar())
    }

    private fun line(sb: StringBuilder, t: Long, tone: Int, text: String) {
        clock(sb, t)
        sb.append(if (tone == WARN) " ! " else "   ").append(text).append('\n')
    }

    private fun writeLoop(dir: File) {
        val c = LogRing.Cursor(64)
        val sb = StringBuilder(4096)
        val name = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        var day = -1L
        var out: FileOutputStream? = null
        while (true) {
            synchronized(lock) { while (c.from == all.seq) lock.wait() }
            try {
                all.read(c)
                sb.setLength(0)
                for (i in 0 until c.count) {
                    val d = (c.time[i] + tz.getOffset(c.time[i])) / 86400000
                    if (d != day || out == null) {
                        try {
                            out?.write(sb.toString().toByteArray())
                        } finally {
                            runCatching { out?.close() }
                            out = null
                        }
                        sb.setLength(0)
                        day = d
                        out = open(dir, name.format(Date(c.time[i])))
                    }
                    line(sb, c.time[i], c.tone[i].toInt(), c.text[i]!!)
                }
                out?.write(sb.toString().toByteArray())
            } catch (e: Exception) {
                // 盘满或目录没了：先关掉旧句柄防止 FD 泄漏，丢掉这一批，内存里的还在。
                runCatching { out?.close() }
                out = null
            }
        }
    }

    private val sessionLogFiles = HashSet<String>()

    private fun open(dir: File, day: String): FileOutputStream {
        dir.mkdirs()
        val fileName = "$day.log"
        sessionLogFiles.add(fileName)
        val old = System.currentTimeMillis() - 3 * 86400000L
        // 本次进程写过的日志（如上电初期时钟未对准写的 1970 年开机日志）不在当次运行中被顺手删掉
        dir.listFiles()?.forEach { if (it.name !in sessionLogFiles && it.lastModified() < old) it.delete() }
        return FileOutputStream(File(dir, fileName), true)
    }
}
