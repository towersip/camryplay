package com.camry.play.update

import android.content.Context
import com.camry.play.BuildConfig
import com.camry.play.Hotspot
import com.camry.play.Logs
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder

/**
 * 手机局域网/热点传包升级服务（端口 8990，独立于只读调试页 Share 8989）。
 * 仅在用户主动打开「手机传包升级」弹窗时按需启动，关闭弹窗或上传成功后立即关闭。
 * 手机浏览器通过 POST /upload 传回原始 APK 字节流，车机侧完成包名与签名强校验后交由 Updater 安装。
 */
object UpdateUploadServer {
    const val PORT = 8990
    private const val MAX_APK_BYTES = 64L * 1024L * 1024L
    private const val HEADER_LIMIT = 8192

    @Volatile
    private var server: ServerSocket? = null

    @Volatile
    private var onUploaded: ((File, VerifiedApk) -> Unit)? = null

    val running: Boolean get() = server != null
    val port: Int get() = server?.localPort ?: 0

    @Synchronized
    fun start(
        context: Context,
        bindAddress: InetAddress? = null,
        listenPort: Int = PORT,
        onReceived: (File, VerifiedApk) -> Unit,
    ): Boolean {
        stop()
        val app = context.applicationContext
        val html = try {
            app.assets.open("update.html").use { it.readBytes() }
        } catch (e: IOException) {
            Logs.warn("传包升级网页缺失：${e.message}")
            return false
        }
        val sock = try {
            if (bindAddress != null) ServerSocket(listenPort, 4, bindAddress) else ServerSocket(listenPort, 4)
        } catch (e: Exception) {
            Logs.warn("传包升级服务起不来：${e.message}")
            return false
        }
        server = sock
        onUploaded = onReceived
        Thread({ serve(app, sock, html) }, "update-upload").apply {
            isDaemon = true
            start()
        }
        Logs.core("手机传包升级服务已开：端口 ${sock.localPort}")
        return true
    }

    @Synchronized
    fun stop() {
        val s = server ?: return
        server = null
        onUploaded = null
        runCatching { s.close() }
        Logs.core("手机传包升级服务已关")
    }

    /** 列出本机可供手机访问的 IPv4 地址（优先车机热点 192.168.50.1，其次局域网 Wi-Fi）。 */
    fun addresses(): List<String> {
        val out = ArrayList<String>()
        if (Hotspot.up) out.add(Hotspot.ADDRESS)
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && !a.isLoopbackAddress) {
                        val ip = a.hostAddress ?: continue
                        if (ip !in out) out.add(ip)
                    }
                }
            }
        }
        return out
    }

    private fun serve(app: Context, sock: ServerSocket, html: ByteArray) {
        while (!sock.isClosed) {
            try {
                sock.accept().use { c ->
                    c.soTimeout = 30_000
                    handle(app, c, html)
                }
            } catch (_: Exception) {
                // 服务关闭或单个客户端中断
            }
        }
    }

    private data class Request(val method: String, val path: String, val headers: Map<String, String>)

    private fun handle(app: Context, socket: Socket, html: ByteArray) {
        val input = BufferedInputStream(socket.getInputStream(), 65536)
        val out = socket.getOutputStream()
        val req = readRequest(input) ?: return
        val path = req.path.substringBefore('?')
        when {
            req.method == "GET" && path == "/" ->
                send(out, "200 OK", "text/html; charset=utf-8", html)
            req.method == "GET" && path == "/info" -> {
                val info = JSONObject()
                    .put("version", BuildConfig.VERSION_NAME)
                    .put("versionCode", BuildConfig.VERSION_CODE)
                    .put("package", app.packageName)
                    .toString()
                send(out, "200 OK", "application/json; charset=utf-8", info.toByteArray())
            }
            req.method == "POST" && path == "/upload" ->
                handleUpload(app, req, input, out)
            else ->
                send(out, "404 Not Found", "text/plain; charset=utf-8", "没有这个地址".toByteArray())
        }
        out.flush()
    }

    private fun handleUpload(app: Context, req: Request, input: InputStream, out: OutputStream) {
        val length = req.headers["content-length"]?.toLongOrNull()
        if (length == null || length <= 0L || length > MAX_APK_BYTES) {
            sendJsonError(out, "400 Bad Request", "文件大小无效（限制 64 MB 以内）")
            return
        }
        val rawName = req.headers["x-file-name"]?.let {
            runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it)
        }
        val safeName = UpdateCatalog.sanitizeFileName(rawName)
            ?.takeIf { it.endsWith(".apk", ignoreCase = true) }
            ?: "CamryPlay-upload.apk"
        var dir: File? = null
        try {
            dir = UpdateDownloadCache.begin(app)
            val apkFile = File(dir, safeName)
            apkFile.outputStream().use { fos ->
                val buf = ByteArray(65536)
                var remaining = length
                while (remaining > 0L) {
                    val want = minOf(buf.size.toLong(), remaining).toInt()
                    val n = input.read(buf, 0, want)
                    if (n <= 0) throw IOException("上传中断，数据不完整")
                    fos.write(buf, 0, n)
                    remaining -= n
                }
            }
            val verified = UpdateInstaller.verifyApk(app, apkFile)
            val body = JSONObject()
                .put("ok", true)
                .put("versionName", verified.versionName)
                .put("versionCode", verified.versionCode)
                .put("sha256", verified.sha256)
                .put("message", "安装包已接收并通过签名校验，请在车机屏幕确认安装")
                .toString()
            send(out, "200 OK", "application/json; charset=utf-8", body.toByteArray())
            Logs.ok("已通过手机热点收到安装包：${apkFile.name} (${verified.versionName})")
            onUploaded?.invoke(dir, verified)
        } catch (e: Exception) {
            dir?.let { UpdateDownloadCache.release(it, delete = true) }
            Logs.warn("手机上传安装包被拒绝：${e.message}")
            sendJsonError(out, "400 Bad Request", e.message ?: "安装包校验失败")
        }
    }

    private fun readRequest(input: InputStream): Request? {
        val headerBuf = ByteArray(HEADER_LIMIT)
        var pos = 0
        var crlfState = 0
        while (pos < HEADER_LIMIT) {
            val b = input.read()
            if (b < 0) return null
            headerBuf[pos++] = b.toByte()
            crlfState = when {
                b == '\r'.code && (crlfState == 0 || crlfState == 2) -> crlfState + 1
                b == '\n'.code && (crlfState == 1 || crlfState == 3) -> crlfState + 1
                b == '\n'.code && crlfState == 2 -> 4
                b == '\n'.code -> 2
                else -> 0
            }
            if (crlfState == 4) break
        }
        if (crlfState != 4) return null
        val text = String(headerBuf, 0, pos, Charsets.ISO_8859_1)
        val lines = text.split("\r\n", "\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null
        val first = lines[0].split(' ')
        if (first.size != 3 || !first[1].startsWith("/")) return null
        val headers = HashMap<String, String>()
        for (i in 1 until lines.size) {
            val colon = lines[i].indexOf(':')
            if (colon > 0) {
                headers[lines[i].substring(0, colon).trim().lowercase()] = lines[i].substring(colon + 1).trim()
            }
        }
        return Request(first[0], first[1], headers)
    }

    private fun sendJsonError(out: OutputStream, status: String, msg: String) {
        val body = JSONObject().put("ok", false).put("error", msg).toString()
        send(out, status, "application/json; charset=utf-8", body.toByteArray())
    }

    private fun send(out: OutputStream, code: String, type: String, body: ByteArray) {
        val head = "HTTP/1.1 $code\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray())
        out.write(body)
    }
}
