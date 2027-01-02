package com.camry.play

import android.content.Context
import java.io.InputStream
import java.io.OutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import org.json.JSONObject

/**
 * 「发到手机」：调试模式开着时，在热点地址上起一个只读小网页。
 * 手机投屏时本来就连着车机热点，打开它就能下载日志、截取车机画面，不用从车机上拷文件。
 * 一次只服务一个请求，只认四个地址，其余一律 404。
 */
object Share {
    const val PORT = 8989

    @Volatile
    private var server: ServerSocket? = null
    private var client: Socket? = null

    val running: Boolean get() = server != null

    /** 实际监听的端口。 */
    val port: Int get() = server?.localPort ?: 0

    /**
     * 该开就开、该关就关：手机端网页只在调试模式开着、热点也起来了的时候开。
     * 调试开关变了、热点起来或停了的时候调，哪条线程都行。
     */
    @Synchronized
    fun sync(context: Context) {
        if (Prefs.on(Prefs.DEBUG) && Hotspot.up) start(context.applicationContext, InetAddress.getByName(Hotspot.ADDRESS)) else stop()
    }

    /** 在 [address] 上开始服务。[port] 为 0 时由系统挑一个（测试用）。 */
    @Synchronized
    fun start(context: Context, address: InetAddress, port: Int = PORT) {
        if (server != null) return
        val page = try {
            context.assets.open("share.html").use { it.readBytes() }
        } catch (e: IOException) {
            Logs.warn("手机端网页读取失败：${e.message}")
            return
        }
        val s = try {
            ServerSocket(port, 4, address)
        } catch (e: Exception) {
            Logs.warn("手机端网页起不来：${e.message}")
            return
        }
        server = s
        Thread({ serve(s, page) }, "share").apply { isDaemon = true }.start()
        Logs.core("手机端网页已开：${address.hostAddress}:${s.localPort}")
    }

    @Synchronized
    fun stop() {
        val s = server ?: return
        server = null
        runCatching { client?.close() }
        client = null
        try {
            s.close()
        } catch (e: Exception) {
        }
        Logs.core("手机端网页已关")
    }

    private fun serve(s: ServerSocket, page: ByteArray) {
        while (!s.isClosed) {
            try {
                s.accept().use { c ->
                    synchronized(this) {
                        if (server !== s) return
                        client = c
                    }
                    try {
                        c.soTimeout = 5000
                        handle(c, page)
                    } finally {
                        synchronized(this) { if (client === c) client = null }
                    }
                }
            } catch (e: Exception) {
                // 监听被关掉，或者这一个请求读写出错：都不用管，接着等下一个。
            }
        }
    }

    private fun handle(c: Socket, page: ByteArray) {
        val path = requestPath(c.getInputStream()) ?: return
        if (c.isClosed) return
        val out = c.getOutputStream()
        when (path.substringBefore('?')) {
            "/" -> send(out, "200 OK", "text/html; charset=utf-8", page)
            "/status" -> send(out, "200 OK", "application/json", status().toByteArray())
            "/log" -> {
                val coreOnly = path.substringAfter('?', "").startsWith("core")   // 后面还跟着防缓存的时间
                head(out, "200 OK", "text/plain; charset=utf-8", -1, if (coreOnly) "camryplay-core.txt" else "camryplay-all.txt")
                Logs.dump(out, coreOnly)
            }
            "/shot" -> {
                val png = screenshot()
                if (png == null) send(out, "503 Service Unavailable", "text/plain; charset=utf-8", "车机没有截出图来".toByteArray())
                else send(out, "200 OK", "image/png", png)
            }
            else -> send(out, "404 Not Found", "text/plain; charset=utf-8", "没有这个地址".toByteArray())
        }
        out.flush()
    }

    /** 读请求的第一行，取出路径；再把请求头读完。只收 GET，行太长或格式不对返回 null。 */
    private fun requestPath(input: InputStream): String? {
        val line = StringBuilder(64)
        var blank = 0
        var total = 0
        var first: String? = null
        while (blank < 2) {
            val b = input.read()
            if (b < 0 || ++total > 4096) return null
            if (b == '\n'.code) {
                if (first == null) first = line.toString()
                blank++
            } else if (b != '\r'.code) {
                blank = 0
                if (first == null) line.append(b.toChar())
            }
        }
        val parts = first!!.split(' ')
        return if (parts.size == 3 && parts[0] == "GET" && parts[1].startsWith("/")) parts[1] else null
    }

    private fun head(out: OutputStream, code: String, type: String, length: Int, download: String? = null) {
        val h = StringBuilder(160)
        h.append("HTTP/1.1 ").append(code).append("\r\nContent-Type: ").append(type)
        if (length >= 0) h.append("\r\nContent-Length: ").append(length)
        if (download != null) h.append("\r\nContent-Disposition: attachment; filename=\"").append(download).append('"')
        h.append("\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n")
        out.write(h.toString().toByteArray())
    }

    private fun send(out: OutputStream, code: String, type: String, body: ByteArray) {
        head(out, code, type, body.size)
        out.write(body)
    }

    private fun status(): String {
        val state = when (Session.state) {
            Session.CONNECTED -> Session.phone + " · 已连接"
            Session.CONNECTING -> "连接中"
            else -> "未连接"
        }
        return JSONObject().put("state", state).put("version", BuildConfig.VERSION_NAME)
            .put("core", Logs.core.seq).put("all", Logs.all.seq).toString()
    }

    private const val RUN = "/data/data/" + BuildConfig.APPLICATION_ID + "/files/run"

    /** 截图：系统的 screencap 要 root 才截得到；存进 app 自己的运行目录，放开读。 */
    private const val SHOT = "cd $RUN || exit 1; rm -f shot.png; /system/bin/screencap -p shot.png > /dev/null 2>&1 && chmod 644 shot.png"

    /** 截一张车机画面（PNG）。图读出来就删，不留在盘上。只在 share 线程上调（要等 root 通道，一两秒）。 */
    private fun screenshot(): ByteArray? {
        val f = File(RUN, "shot.png")
        try {
            Root.run(SHOT)?.let {
                Logs.warn("截图没成功：$it")
                return null
            }
            val d = f.readBytes()
            // 这台车机的 screencap 有时会在图前面多写几行字：从 PNG 的开头算起
            var i = 0
            while (i + 8 <= d.size && !(d[i] == 0x89.toByte() && d[i + 1] == 'P'.code.toByte() && d[i + 2] == 'N'.code.toByte() && d[i + 3] == 'G'.code.toByte())) i++
            if (i + 8 > d.size) {
                Logs.warn("截图没成功：截出来的不是图（${d.size} 字节）")
                return null
            }
            return if (i == 0) d else d.copyOfRange(i, d.size)
        } catch (e: IOException) {
            Logs.warn("截图没成功：读不到图，${e.message}")
            return null
        } finally {
            f.delete()
        }
    }
}
