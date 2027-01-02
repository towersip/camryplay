package com.camry.play.update

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.camry.play.BuildConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLConnection
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class HttpStatusException(val statusCode: Int, message: String) : IOException(message)

class DownloadCancelledException : IOException("已取消下载")

/**
 * 挑选可访问外网的 Network，不动进程默认路由，避免影响 CarPlay 热点（bcm1）连接。
 * 参考 DiPlay InternetNetworkSelector，并针对国内 4G 车机补充容错：
 * 优先选同时具备 INTERNET + VALIDATED 的网络；若车机无法连通谷歌校验页导致 VALIDATED 为假，回退到具备 INTERNET 的网络。
 */
object InternetNetworkSelector {
    @Suppress("DEPRECATION")
    fun select(connectivity: ConnectivityManager): Network? {
        val active = connectivity.activeNetwork
        val candidates = ArrayList<Network>()
        if (active != null) candidates.add(active)
        for (n in connectivity.allNetworks) {
            if (n != active) candidates.add(n)
        }
        val validated = candidates.firstOrNull { n ->
            val cap = connectivity.getNetworkCapabilities(n) ?: return@firstOrNull false
            cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
        if (validated != null) return validated
        return candidates.firstOrNull { n ->
            val cap = connectivity.getNetworkCapabilities(n) ?: return@firstOrNull false
            cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
    }

    fun connectionOpener(context: Context): (URL) -> URLConnection {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return { it.openConnection() }
        val network = runCatching { select(cm) }.getOrNull()
        return if (network != null) { url -> network.openConnection(url) } else { url -> url.openConnection() }
    }
}

/**
 * 纯标准库 HTTP 客户端（零第三方依赖），支持：
 * - DiPlay v1 清单地址拼装与 GitHub Releases 地址拼装；
 * - 最多 5 跳跨协议/CDN 重定向（适配 GitHub Release / CNB / R2）；
 * - 主源失败自动回退 fallbackUrl；
 * - 支持下载取消与进度回调。
 */
object UpdateClient {
    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MAX_TEXT_BYTES = 4 * 1024 * 1024
    private const val MAX_APK_BYTES = 64L * 1024L * 1024L
    private const val MAX_REDIRECTS = 5
    private const val BUFFER_BYTES = 64 * 1024

    fun userAgent(): String = "CamryPlay/${BuildConfig.VERSION_NAME} (Android; Camry)"

    /** 根据用户配置或编译默认值决定本次请求地址与是否允许 HTTP。 */
    data class Endpoint(
        val url: String,
        val fallbackUrl: String? = null,
        val allowHttp: Boolean,
        val label: String,
    )

    fun resolveEndpoint(
        customSource: String,
        channel: UpdateChannel,
        clientId: String,
        defaultApiBase: String = BuildConfig.UPDATE_API_BASE_URL,
        defaultAppId: String = BuildConfig.UPDATE_APP_ID,
        defaultGithubRepo: String = BuildConfig.UPDATE_GITHUB_REPO,
    ): Endpoint {
        val raw = customSource.trim().ifEmpty { defaultApiBase.trim() }
        if (raw.isEmpty()) {
            return githubEndpoint(defaultGithubRepo, channel)
        }
        if (raw.startsWith("github:", ignoreCase = true)) {
            return githubEndpoint(raw.substringAfter(':').trim(), channel)
        }
        val allowHttp = raw.startsWith("http://", ignoreCase = true)
        val isHttpOrHttps = allowHttp || raw.startsWith("https://", ignoreCase = true)
        // 支持直接指向静态 JSON 清单（包括托管在 github.com/.../latest.json 的静态文件），需先于 github.com 仓库规则匹配
        if (isHttpOrHttps && raw.substringBefore('?').endsWith(".json", ignoreCase = true)) {
            return Endpoint(url = raw, allowHttp = allowHttp, label = "自定义清单")
        }
        if (raw.startsWith("https://github.com/", ignoreCase = true) ||
            raw.startsWith("http://github.com/", ignoreCase = true)
        ) {
            val repo = raw.substringAfter("github.com/").trim('/').split('/').take(2).joinToString("/")
            if (repo.contains('/')) return githubEndpoint(repo, channel)
        }
        if (!isHttpOrHttps) {
            throw IllegalArgumentException("更新源地址需以 https://、http:// 或 github: 开头")
        }
        val base = raw.trimEnd('/')
        val idParam = if (clientId.isNotBlank()) "?id=${URLEncoder.encode(clientId, "UTF-8")}" else ""
        val url = "$base/api/v1/apps/$defaultAppId/android/${channel.apiName}/latest$idParam"
        return Endpoint(url = url, allowHttp = allowHttp, label = "DiPlay 更新服务")
    }

    private fun githubEndpoint(repo: String, channel: UpdateChannel): Endpoint {
        val clean = repo.trim().trim('/').removeSuffix(".git")
        require(clean.count { it == '/' } == 1 && !clean.contains(' ')) { "GitHub 仓库格式应为 owner/repo" }
        val suffix = if (channel == UpdateChannel.STABLE) "releases/latest" else "releases?per_page=10"
        // 正式版附带无 API 频控限制的 latest.json 静态释放附件作为自动回退（应对 4G 共享出口 IP 触发 GitHub API 60次/小时限流）
        val staticFallback = if (channel == UpdateChannel.STABLE) {
            "https://github.com/$clean/releases/latest/download/latest.json"
        } else null
        return Endpoint(
            url = "https://api.github.com/repos/$clean/$suffix",
            fallbackUrl = staticFallback,
            allowHttp = false,
            label = "GitHub ($clean)",
        )
    }

    fun fetchText(
        url: String,
        accept: String = "application/json",
        openConnection: (URL) -> URLConnection = { it.openConnection() },
    ): String {
        val conn = openFollowingRedirects(url, accept, openConnection)
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.use { readUtf8Limited(url, it) }.orEmpty()
            if (code !in 200..299) {
                throw HttpStatusException(code, "请求失败 (HTTP $code)")
            }
            return body
        } finally {
            conn.disconnect()
        }
    }

    /** 依次尝试主地址与备用地址下载文本（如 CNB → R2 容灾）。 */
    fun fetchTextWithFallback(
        primaryUrl: String,
        fallbackUrl: String?,
        accept: String = "text/plain",
        openConnection: (URL) -> URLConnection = { it.openConnection() },
    ): String {
        return try {
            fetchText(primaryUrl, accept, openConnection)
        } catch (primaryErr: Exception) {
            if (fallbackUrl.isNullOrBlank() || fallbackUrl == primaryUrl) throw primaryErr
            fetchText(fallbackUrl, accept, openConnection)
        }
    }

    /** 依次尝试主地址与备用地址流式下载文件。 */
    fun downloadWithFallback(
        primaryUrl: String,
        fallbackUrl: String?,
        destination: File,
        cancelled: AtomicBoolean,
        openConnection: (URL) -> URLConnection = { it.openConnection() },
        activeConn: AtomicReference<HttpURLConnection?>? = null,
        onProgress: (written: Long, total: Long?) -> Unit,
    ) {
        try {
            download(primaryUrl, destination, cancelled, openConnection, activeConn, onProgress)
        } catch (primaryErr: Exception) {
            if (primaryErr is DownloadCancelledException || cancelled.get()) throw primaryErr
            if (fallbackUrl.isNullOrBlank() || fallbackUrl == primaryUrl) throw primaryErr
            download(fallbackUrl, destination, cancelled, openConnection, activeConn, onProgress)
        }
    }

    fun download(
        url: String,
        destination: File,
        cancelled: AtomicBoolean = AtomicBoolean(false),
        openConnection: (URL) -> URLConnection = { it.openConnection() },
        activeConn: AtomicReference<HttpURLConnection?>? = null,
        onProgress: (written: Long, total: Long?) -> Unit,
    ) {
        if (cancelled.get()) throw DownloadCancelledException()
        destination.parentFile?.mkdirs()
        val conn = openFollowingRedirects(url, "*/*", openConnection, identity = true, activeConn = activeConn, cancelled = cancelled)
        try {
            if (cancelled.get()) throw DownloadCancelledException()
            val code = conn.responseCode
            if (code !in 200..299) throw HttpStatusException(code, "下载失败 (HTTP $code)")
            val total = conn.getHeaderField("Content-Length")?.toLongOrNull()?.takeIf { it > 0L }
            if (total != null && total > MAX_APK_BYTES) {
                throw IOException("安装包体积超过 64 MB 限制")
            }
            var written = 0L
            conn.inputStream.use { input ->
                destination.outputStream().use { output ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    while (true) {
                        if (cancelled.get()) throw DownloadCancelledException()
                        val read = input.read(buffer)
                        if (read < 0) break
                        written += read
                        if (written > MAX_APK_BYTES) {
                            throw IOException("安装包体积超过 64 MB 限制")
                        }
                        output.write(buffer, 0, read)
                        onProgress(written, total)
                    }
                }
            }
            if (total != null && written != total) {
                throw IOException("文件下载不完整 ($written / $total)")
            }
        } catch (t: Throwable) {
            destination.delete()
            if (cancelled.get() && t !is DownloadCancelledException) throw DownloadCancelledException()
            throw t
        } finally {
            activeConn?.compareAndSet(conn, null)
            conn.disconnect()
        }
    }

    private fun openFollowingRedirects(
        startUrl: String,
        accept: String,
        openConnection: (URL) -> URLConnection,
        identity: Boolean = false,
        activeConn: AtomicReference<HttpURLConnection?>? = null,
        cancelled: AtomicBoolean? = null,
    ): HttpURLConnection {
        val allowHttp = startUrl.startsWith("http://", ignoreCase = true)
        var current = URL(startUrl)
        for (hop in 0..MAX_REDIRECTS) {
            if (cancelled?.get() == true) throw DownloadCancelledException()
            val conn = openConnection(current) as? HttpURLConnection
                ?: throw IOException("无法建立 HTTP 连接")
            activeConn?.set(conn)
            val code = try {
                if (cancelled?.get() == true) throw DownloadCancelledException()
                conn.instanceFollowRedirects = false
                conn.requestMethod = "GET"
                conn.connectTimeout = CONNECT_TIMEOUT_MS
                conn.readTimeout = READ_TIMEOUT_MS
                conn.useCaches = false
                conn.setRequestProperty("Accept", accept)
                if (identity) conn.setRequestProperty("Accept-Encoding", "identity")
                conn.setRequestProperty("User-Agent", userAgent())
                conn.responseCode
            } catch (t: Throwable) {
                activeConn?.compareAndSet(conn, null)
                conn.disconnect()
                throw t
            }
            if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 || code == 308
            ) {
                val loc = conn.getHeaderField("Location")
                activeConn?.compareAndSet(conn, null)
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IOException("重定向缺少目标地址")
                val next = URL(current, loc)
                if (!allowHttp && current.protocol.equals("https", ignoreCase = true) &&
                    !next.protocol.equals("https", ignoreCase = true)
                ) {
                    throw IOException("拒绝从 HTTPS 重定向降级到非安全协议")
                }
                current = next
                continue
            }
            return conn
        }
        throw IOException("重定向次数过多")
    }

    private fun readUtf8Limited(url: String, stream: InputStream): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            total += read
            if (total > MAX_TEXT_BYTES) throw IOException("响应体积过大：$url")
            output.write(buffer, 0, read)
        }
        return output.toString("UTF-8")
    }
}
