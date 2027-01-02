package com.camry.play.update

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.camry.play.BuildConfig
import com.camry.play.Car
import com.camry.play.Link
import com.camry.play.Logs
import com.camry.play.Prefs
import com.camry.play.Session
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLConnection
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 在线升级主控制器：
 * - 单例状态机，所有状态通知在主线程派发；
 * - 支持前台手动检查/下载/校验/安装，以及启动后 24 小时节流后台检查（仅检查，绝不自动下载）；
 * - 支持随时取消下载、切换通道（正式/测试/内测）、自定义更新源，以及接管局域网手机上传的已校验 APK。
 */
object Updater {
    @Volatile var stage: UpdateStage = UpdateStage.IDLE
        private set
    @Volatile var release: UpdateRelease? = null
        private set
    @Volatile var available: UpdateRelease? = null
        private set
    @Volatile var verified: VerifiedApk? = null
        private set
    @Volatile var progress: Int = -1
        private set
    @Volatile var downloadedBytes: Long = 0L
        private set
    @Volatile var totalBytes: Long = -1L
        private set
    @Volatile var message: String = ""
        private set

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<Runnable>()
    private val generation = AtomicInteger(0)
    @Volatile private var cancelFlag = AtomicBoolean(false)
    @Volatile private var activeConn = AtomicReference<HttpURLConnection?>(null)
    private var downloadDir: File? = null
    private val started = AtomicBoolean(false)

    /** 测试时可替换网络连接工厂。 */
    internal var connectionFactory: ((Context) -> (URL) -> URLConnection)? = null

    fun listen(r: Runnable) {
        listeners.addIfAbsent(r)
    }

    fun unlisten(r: Runnable) {
        listeners.remove(r)
    }

    private fun notifyChanged() {
        main.post { for (l in listeners) l.run() }
    }

    private fun postIfCurrent(gen: Int, block: () -> Unit) {
        main.post {
            if (gen != generation.get()) return@post
            block()
            for (l in listeners) l.run()
        }
    }

    private fun abortActiveConn() {
        val c = activeConn.getAndSet(null) ?: return
        Thread({ runCatching { c.disconnect() } }, "update-abort").apply {
            isDaemon = true
            start()
        }
    }

    /** 进程启动时在 App.onCreate 调用一次：读取已缓存的可升级版本、安排延迟清理与静默检查。 */
    fun start(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val app = context.applicationContext
        // 首次读更新偏好可能要等磁盘。先让主线程处理启动广播，不阻塞自启和首帧。
        restoreAvailable(app)
        // 启动 60 秒后清理历史下载残留，不抢占开机/CarPlay 首连资源（参考 DiPlay UpdateMaintenance）
        main.postDelayed({
            Thread({ runCatching { UpdateDownloadCache.cleanupAtStartup(app) } }, "update-clean").apply {
                isDaemon = true
                start()
            }
        }, 60_000L)
        // 启动 90 秒后执行一次 24 小时节流的静默检查
        main.postDelayed({ maybeAutoCheck(app) }, 90_000L)
    }

    internal fun restoreAvailable(app: Context): Thread {
        val gen = generation.get()
        return Thread({
            val cached = try {
                if (!UpdateStore.hasAvailable(app)) return@Thread
                UpdateStore.loadAvailable(app, clearInvalid = false)
            } catch (e: RuntimeException) {
                Logs.warn("读取更新缓存失败：${e.message}")
                return@Thread
            }
            main.post {
                // 冷启动期间用户可能已经切换渠道、手动检查或上传了本地安装包。
                if (gen != generation.get() || stage != UpdateStage.IDLE) return@post
                if (cached == null) {
                    UpdateStore.clearAvailable(app)
                    return@post
                }
                available = cached
                release = cached
                stage = UpdateStage.AVAILABLE
                notifyChanged()
            }
        }, "update-cache").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }

    internal fun maybeAutoCheck(app: Context) {
        if (!Prefs.on(Prefs.AUTO_UPDATE)) return
        // 正在连接、投屏中或车辆行驶中不发后台 HTTPS 检查，避免与无线热点或行车链路争抢资源
        if (Session.state == Session.CONNECTING || Session.state == Session.CONNECTED || Car.speed > 0) {
            main.postDelayed({ maybeAutoCheck(app) }, if (Session.state == Session.CONNECTING) 60_000L else 300_000L)
            return
        }
        if (!UpdateStore.shouldAutoCheck(app)) return
        check(app, silent = true)
    }

    fun check(context: Context, silent: Boolean = false) {
        if (stage == UpdateStage.CHECKING ||
            stage == UpdateStage.DOWNLOADING ||
            stage == UpdateStage.VERIFYING ||
            stage == UpdateStage.INSTALLING
        ) return
        if (silent && stage == UpdateStage.READY) return
        val app = context.applicationContext
        val gen = generation.incrementAndGet()
        if (!silent) {
            stage = UpdateStage.CHECKING
            message = "正在检查更新..."
            notifyChanged()
        }
        Thread({
            lateinit var channel: UpdateChannel
            val outcome = runCatching {
                channel = UpdateStore.channel(app)
                val custom = UpdateStore.customSource(app)
                val clientId = UpdateStore.clientId(app)
                val opener = connectionFactory?.invoke(app) ?: InternetNetworkSelector.connectionOpener(app)
                val ep = UpdateClient.resolveEndpoint(custom, channel, clientId)
                val body = try {
                    UpdateClient.fetchText(ep.url, "application/json", opener)
                } catch (e: HttpStatusException) {
                    if (e.statusCode == 404) return@runCatching UpdateLookupResult.ChannelUnavailable
                    val fb = ep.fallbackUrl
                    if (!fb.isNullOrBlank()) {
                        try {
                            UpdateClient.fetchText(fb, "application/json", opener)
                        } catch (fbErr: HttpStatusException) {
                            if (fbErr.statusCode == 404) return@runCatching UpdateLookupResult.ChannelUnavailable
                            throw e
                        }
                    } else throw e
                } catch (e: Exception) {
                    val fb = ep.fallbackUrl
                    if (!fb.isNullOrBlank()) UpdateClient.fetchText(fb, "application/json", opener) else throw e
                }
                val parsed = UpdateCatalog.parse(body, channel, ep.allowHttp)
                    ?: throw IOException("无法解析更新清单")
                when (parsed) {
                    is UpdateCatalog.Parsed.NoUpdateAvailable -> UpdateLookupResult.ChannelUnavailable
                    is UpdateCatalog.Parsed.Release -> {
                        val rel = parsed.release.copy(
                            sourceLabel = parsed.release.sourceLabel.ifEmpty { ep.label },
                        )
                        if (UpdateVersion.isNewer(
                                rel.versionCode,
                                rel.version,
                                BuildConfig.VERSION_CODE.toLong(),
                                BuildConfig.VERSION_NAME,
                            )
                        ) {
                            UpdateLookupResult.Available(rel)
                        } else {
                            UpdateLookupResult.UpToDate(rel.version)
                        }
                    }
                }
            }
            main.post {
                if (gen != generation.get()) return@post
                if (stage == UpdateStage.INSTALLING || (silent && stage == UpdateStage.READY)) return@post
                outcome.fold(
                    onSuccess = { res ->
                        when (res) {
                            is UpdateLookupResult.Available -> {
                                available = res.release
                                release = res.release
                                UpdateStore.saveAvailable(app, res.release, channel)
                                UpdateStore.recordCheck(app, "发现新版本 ${res.release.version}")
                                stage = UpdateStage.AVAILABLE
                                message = "发现新版本 ${res.release.version}"
                                Logs.core("在线更新：发现新版本 ${res.release.version}（${res.release.sourceLabel}）")
                            }
                            is UpdateLookupResult.UpToDate -> {
                                available = null
                                release = null
                                UpdateStore.clearAvailable(app)
                                val ver = res.latestVersion ?: BuildConfig.VERSION_NAME
                                UpdateStore.recordCheck(app, "已是最新 ($ver)")
                                if (!silent || stage == UpdateStage.AVAILABLE) {
                                    stage = UpdateStage.IDLE
                                    message = "当前已是最新版本（${BuildConfig.VERSION_NAME}）"
                                }
                            }
                            is UpdateLookupResult.ChannelUnavailable -> {
                                available = null
                                release = null
                                UpdateStore.clearAvailable(app)
                                UpdateStore.recordCheck(app, "${channel.label}暂无可用版本")
                                if (!silent || stage == UpdateStage.AVAILABLE) {
                                    stage = UpdateStage.IDLE
                                    message = "当前渠道（${channel.label}）暂无发布版本"
                                }
                            }
                        }
                    },
                    onFailure = { err ->
                        Logs.warn("检查更新失败：${err.message}")
                        if (!silent) {
                            stage = UpdateStage.FAILED
                            message = "检查失败：${err.message ?: "请检查车机网络连接"}"
                        }
                    },
                )
                notifyChanged()
            }
        }, "update-check").apply {
            isDaemon = true
            start()
        }
    }

    fun download(context: Context) {
        val target = release ?: available ?: return
        if (stage == UpdateStage.DOWNLOADING || stage == UpdateStage.VERIFYING || stage == UpdateStage.INSTALLING) return
        val app = context.applicationContext
        val gen = generation.incrementAndGet()
        val cancel = AtomicBoolean(false)
        cancelFlag = cancel
        // 旧任务可能还在等待重定向响应，不能让它覆盖新下载的取消句柄。
        val connection = AtomicReference<HttpURLConnection?>(null)
        activeConn = connection
        discardFile()
        stage = UpdateStage.DOWNLOADING
        progress = 0
        downloadedBytes = 0L
        totalBytes = target.size
        message = "正在下载 ${target.apkName}..."
        notifyChanged()

        Thread({
            val outcome = runCatching {
                val opener = connectionFactory?.invoke(app) ?: InternetNetworkSelector.connectionOpener(app)
                var expectedSha = target.sha256
                if (expectedSha.isNullOrBlank() && !target.checksumsUrl.isNullOrBlank()) {
                    val sumsText = UpdateClient.fetchTextWithFallback(
                        target.checksumsUrl,
                        target.fallbackChecksumsUrl,
                        "text/plain",
                        opener,
                    )
                    val map = UpdateChecksums.parse(sumsText)
                    expectedSha = map[target.apkName] ?: throw IOException("校验清单里找不到 ${target.apkName}")
                }
                if (cancel.get() || gen != generation.get()) throw DownloadCancelledException()
                val dir = UpdateDownloadCache.begin(app)
                try {
                    val apkFile = File(dir, target.apkName)
                    var lastPct = -1
                    var lastNotifyMs = 0L
                    UpdateClient.downloadWithFallback(
                        target.apkUrl,
                        target.fallbackApkUrl,
                        apkFile,
                        cancel,
                        opener,
                        connection,
                    ) { written, total ->
                        val pct = if (total != null && total > 0L) ((written * 100L) / total).toInt().coerceIn(0, 100) else -1
                        val now = System.currentTimeMillis()
                        if (pct != lastPct || now - lastNotifyMs >= 250L) {
                            lastPct = pct
                            lastNotifyMs = now
                            postIfCurrent(gen) {
                                downloadedBytes = written
                                if (total != null && total > 0L) totalBytes = total
                                progress = pct
                            }
                        }
                    }
                    if (cancel.get() || gen != generation.get()) throw DownloadCancelledException()
                    postIfCurrent(gen) {
                        stage = UpdateStage.VERIFYING
                        message = "正在校验 SHA-256 与应用签名..."
                    }
                    dir to UpdateInstaller.verifyApk(app, apkFile, expectedSha)
                } catch (e: Throwable) {
                    UpdateDownloadCache.release(dir, delete = true)
                    throw e
                }
            }
            main.post {
                if (gen != generation.get() || cancel.get()) {
                    outcome.getOrNull()?.let { releaseFile(it.first) }
                    if (gen == generation.get()) {
                        stage = if (available != null) UpdateStage.AVAILABLE else UpdateStage.IDLE
                        message = "已取消下载"
                        notifyChanged()
                    }
                    return@post
                }
                outcome.fold(
                    onSuccess = { (dir, v) ->
                        UpdateDownloadCache.retain(dir)
                        downloadDir = dir
                        verified = v
                        stage = UpdateStage.READY
                        progress = 100
                        message = "校验通过：${v.versionName.ifEmpty { target.version }}（SHA-256 与签名一致）"
                        Logs.ok("更新包已就绪：${v.file.name} (${v.versionName}, code=${v.versionCode})")
                    },
                    onFailure = { err ->
                        if (err is DownloadCancelledException || cancel.get()) {
                            stage = if (available != null) UpdateStage.AVAILABLE else UpdateStage.IDLE
                            message = "已取消下载"
                        } else {
                            stage = UpdateStage.FAILED
                            message = err.message ?: "下载或校验失败"
                            Logs.warn("下载/校验更新失败：${err.message}")
                        }
                    },
                )
                notifyChanged()
            }
        }, "update-download").apply {
            isDaemon = true
            start()
        }
    }

    fun cancelDownload() {
        if (stage != UpdateStage.DOWNLOADING && stage != UpdateStage.VERIFYING) return
        cancelFlag.set(true)
        abortActiveConn()
        if (stage == UpdateStage.DOWNLOADING) {
            message = "正在取消..."
            notifyChanged()
        }
    }

    /** 接管通过「手机热点传包升级」上传并完成校验的本地 APK。 */
    fun acceptLocalApk(dir: File, apk: VerifiedApk) {
        val apply = {
            if (stage != UpdateStage.INSTALLING) {
                cancelFlag.set(true)
                abortActiveConn()
                generation.incrementAndGet()
                discardFile()
                UpdateDownloadCache.retain(dir)
                downloadDir = dir
                verified = apk
                release = UpdateRelease(
                    version = apk.versionName.ifEmpty { "本地包" },
                    versionCode = apk.versionCode.toLong(),
                    apkName = apk.file.name,
                    apkUrl = "",
                    sha256 = apk.sha256,
                    size = apk.file.length(),
                    sourceLabel = "手机热点上传",
                )
                stage = UpdateStage.READY
                progress = 100
                message = "已接收手机上传包：${apk.versionName.ifEmpty { apk.file.name }}（签名一致）"
                notifyChanged()
            } else {
                UpdateDownloadCache.release(dir, delete = true)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) apply() else main.post(apply)
    }

    fun switchChannel(context: Context, channel: UpdateChannel) {
        if (stage == UpdateStage.INSTALLING) return
        if (UpdateStore.channel(context) == channel) return
        cancelFlag.set(true)
        abortActiveConn()
        generation.incrementAndGet()
        discardFile()
        UpdateStore.saveChannel(context, channel)
        available = null
        release = null
        stage = UpdateStage.IDLE
        message = "已切换到${channel.label}"
        notifyChanged()
    }

    fun setCustomSource(context: Context, source: String) {
        if (stage == UpdateStage.INSTALLING) return
        cancelFlag.set(true)
        abortActiveConn()
        generation.incrementAndGet()
        discardFile()
        UpdateStore.saveCustomSource(context, source)
        available = null
        release = null
        stage = UpdateStage.IDLE
        message = if (source.trim().isEmpty()) "已恢复默认更新源" else "已保存自定义更新源"
        notifyChanged()
    }

    fun installSystem(context: Context) {
        if (stage != UpdateStage.READY) return
        val v = verified ?: return
        val err = UpdateInstaller.launchSystemInstaller(context, v.file)
        if (err != null) {
            message = err
            notifyChanged()
        }
    }

    fun installRoot(context: Context, rebootAfter: Boolean) {
        if (stage != UpdateStage.READY) return
        val v = verified ?: return
        if (rebootAfter) UpdateInstaller.rebootBlockReason()?.let { reason ->
            message = reason
            notifyChanged()
            return
        }
        val app = context.applicationContext
        cancelFlag.set(true)
        abortActiveConn()
        val gen = generation.incrementAndGet()
        stage = UpdateStage.INSTALLING
        message = if (rebootAfter) "正在静默安装，完成后将自动重启车机..." else "正在静默安装，请稍候..."
        notifyChanged()
        // Link.disconnect() 会同步回调 MainActivity.onSession 动 UI，必须在主线程调用，绝不能放进后台线程
        val needWait = Session.state == Session.CONNECTED || Session.state == Session.CONNECTING
        if (needWait) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                Link.disconnect()
            } else {
                main.post { Link.disconnect() }
            }
        }
        Thread({
            if (needWait) runCatching { Thread.sleep(400L) }
            val err = UpdateInstaller.installWithRoot(app, v.file, rebootAfter)
            if (err != null) {
                main.post {
                    if (gen != generation.get()) return@post
                    stage = UpdateStage.READY
                    message = err
                    notifyChanged()
                }
            } else {
                // 若 25 秒后进程仍存活，说明 pm install 未替换成功：读取日志反馈给用户
                main.postDelayed({
                    if (gen != generation.get() || stage != UpdateStage.INSTALLING) return@postDelayed
                    val logFile = File(app.filesDir, "update/install.log")
                    val detail = runCatching {
                        if (logFile.isFile) logFile.readText().trim().lineSequence().lastOrNull().orEmpty() else ""
                    }.getOrDefault("")
                    stage = UpdateStage.READY
                    message = if (detail.isNotEmpty()) "静默安装未完成：$detail（可改用系统安装器）" else "静默安装超时，可改用系统安装器"
                    notifyChanged()
                }, 25_000L)
            }
        }, "update-root-install").apply {
            isDaemon = true
            start()
        }
    }

    fun discardFile(asyncDelete: Boolean = true) {
        val old = downloadDir
        downloadDir = null
        verified = null
        if (old != null) releaseFile(old, asyncDelete)
    }

    private fun releaseFile(old: File, asyncDelete: Boolean = true) {
        if (asyncDelete && Looper.myLooper() == Looper.getMainLooper()) {
            UpdateDownloadCache.release(old, delete = false)
            Thread({ runCatching { old.deleteRecursively() } }, "update-del").apply {
                isDaemon = true
                start()
            }
        } else {
            UpdateDownloadCache.release(old, delete = true)
        }
    }

    /** 测试重置用。 */
    internal fun resetForTest() {
        cancelFlag.set(true)
        abortActiveConn()
        generation.incrementAndGet()
        discardFile(asyncDelete = false)
        stage = UpdateStage.IDLE
        release = null
        available = null
        progress = -1
        downloadedBytes = 0L
        totalBytes = -1L
        message = ""
        connectionFactory = null
    }
}
