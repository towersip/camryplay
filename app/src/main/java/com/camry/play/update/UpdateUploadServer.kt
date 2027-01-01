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
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 手机局域网/热点传包升级服务（端口 8990，独立于只读调试页 Share 8989）。
 * 仅在用户主动打开「手机传包升级」弹窗时按需启动，关闭弹窗或上传成功后立即关闭。
 * 手机浏览器通过 POST /upload 传回原始 APK 字节流，车机侧完成包名与签名强校验后交由 Updater 安装。
 */
object UpdateUploadServer {
    const val PORT = 8990
    private const val MAX_APK_BYTES = 64L * 1024L * 1024L
    private const val HEADER_LIMIT = 8192

    private const val MAX_CLIENTS = 8

    private class Session(val server: ServerSocket, val onReceived: (File, VerifiedApk) -> Unit) {
        val uploading = AtomicBoolean(false)
        // 和 current 一起在 UpdateUploadServer 的锁里维护，防止 stop 漏掉刚 accept 的连接。
        val clients = HashSet<Socket>()
    }

    @Volatile private var current: Session? = null
    val running: Boolean get() = current != null
    val port: Int get() = current?.server?.localPort ?: 0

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
        val session = Session(sock, onReceived)
        current = session
        Thread({ serve(app, session, html) }, "update-upload").apply {
            isDaemon = true
            start()
        }
        Logs.core("手机传包升级服务已开：端口 ${sock.localPort}")
        return true
    }

    @Synchronized
    fun stop() {
        val session = current ?: return
        current = null
        runCatching { session.server.close() }
        for (client in session.clients) runCatching { client.close() }
        session.clients.clear()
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

    private fun serve(app: Context, session: Session, html: ByteArray) {
        val sock = session.server
        while (!sock.isClosed) {
            val client = try {
                sock.accept()
            } catch (_: Exception) {
                break
            }
            val accepted = synchronized(this) {
                current === session && session.clients.size < MAX_CLIENTS && session.clients.add(client)
            }
            if (!accepted) {
                runCatching { client.close() }
                continue
            }
            // 每条客户端连接独立处理：浏览器空闲预连接不会阻塞后续上传请求
            Thread({
                try {
                    client.use { c ->
                        c.soTimeout = 5_000
                        handle(app, session, c, html)
                    }
                } catch (_: Exception) {
                    // 服务关闭或单个客户端中断
                } finally {
                    synchronized(this) { session.clients.remove(client) }
                }
            }, "update-upload-client").apply {
                isDaemon = true
                start()
            }
        }
    }

    private data class Request(val method: String, val path: String, val headers: Map<String, String>)

    private fun handle(app: Context, session: Session, socket: Socket, html: ByteArray) {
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
            req.method == "POST" && path == "/upload" -> {
                socket.soTimeout = 30_000
                handleUpload(app, session, req, input, out)
            }
            else ->
                send(out, "404 Not Found", "text/plain; charset=utf-8", "没有这个地址".toByteArray())
        }
        out.flush()
    }

    private fun handleUpload(app: Context, session: Session, req: Request, input: InputStream, out: OutputStream) {
        if (current !== session) return
        if (!session.uploading.compareAndSet(false, true)) {
            sendJsonError(out, "409 Conflict", "已有安装包正在上传，请稍候")
            return
        }
        var dir: File? = null
        try {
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
            if (current !== session) return
            val verified = UpdateInstaller.verifyApk(app, apkFile)
            val body = JSONObject()
                .put("ok", true)
                .put("versionName", verified.versionName)
                .put("versionCode", verified.versionCode)
                .put("sha256", verified.sha256)
                .put("message", "安装包已接收并通过签名校验，请在车机屏幕确认安装")
                .toString()
            send(out, "200 OK", "application/json; charset=utf-8", body.toByteArray())
            out.flush()
            // 验包时弹窗可能已经关闭、重开。只有本轮仍有效时才能接管文件并停服。
            synchronized(this) {
                if (current !== session) return
                stop()
            }
            Logs.ok("已通过手机热点收到安装包：${apkFile.name} (${verified.versionName})")
            session.onReceived(dir, verified)
            dir = null
        } catch (e: Exception) {
            if (current !== session) return
            Logs.warn("手机上传安装包被拒绝：${e.message}")
            sendJsonError(out, "400 Bad Request", e.message ?: "安装包校验失败")
        } finally {
            dir?.let { UpdateDownloadCache.release(it, delete = true) }
            session.uploading.set(false)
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
