package com.camry.play.update

import android.content.Context
import com.camry.play.BuildConfig
import java.io.File
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 持久化更新元数据与客户端标识，参考 DiPlay StableClientId / UpdateAvailability / UpdateDownloadCache。
 * - 生成 10 位稳定随机 clientId（不依赖 ANDROID_ID），用于服务端白名单灰度；
 * - 记录 24 小时后台检查节流与已发现的新版本；
 * - 下载文件独立存放在 cacheDir/update/<uuid>/，进程启动 60 秒后自动清理历史残留。
 */
object UpdateStore {
    private const val PREF_NAME = "camryplay_update_v1"
    private const val KEY_CLIENT_ID = "client_id"
    private const val KEY_CHANNEL = "channel"
    private const val KEY_CUSTOM_SOURCE = "custom_source"
    private const val KEY_LAST_CHECK = "last_check_ms"
    private const val KEY_LAST_RESULT = "last_result"

    private const val KEY_AVAIL_VERSION = "avail_version"
    private const val KEY_AVAIL_CODE = "avail_code"
    private const val KEY_AVAIL_NAME = "avail_name"
    private const val KEY_AVAIL_URL = "avail_url"
    private const val KEY_AVAIL_FALLBACK = "avail_fallback"
    private const val KEY_AVAIL_SUMS = "avail_sums"
    private const val KEY_AVAIL_FALLBACK_SUMS = "avail_fallback_sums"
    private const val KEY_AVAIL_SHA = "avail_sha"
    private const val KEY_AVAIL_SIZE = "avail_size"
    private const val KEY_AVAIL_NOTES = "avail_notes"
    private const val KEY_AVAIL_CHANNEL = "avail_channel"
    private const val KEY_AVAIL_SOURCE = "avail_source"

    const val CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L
    private const val ID_ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun clientId(context: Context): String {
        val sp = prefs(context)
        sp.getString(KEY_CLIENT_ID, null)?.takeIf { it.length == 10 }?.let { return it }
        val r = SecureRandom()
        val sb = StringBuilder(10)
        for (i in 0 until 10) sb.append(ID_ALPHABET[r.nextInt(ID_ALPHABET.length)])
        val created = sb.toString()
        sp.edit().putString(KEY_CLIENT_ID, created).apply()
        return created
    }

    fun channel(context: Context): UpdateChannel {
        val saved = UpdateChannel.fromApiName(prefs(context).getString(KEY_CHANNEL, null))
        return saved ?: UpdateChannel.fromApiName(BuildConfig.UPDATE_CHANNEL) ?: UpdateChannel.STABLE
    }

    fun saveChannel(context: Context, channel: UpdateChannel) {
        prefs(context).edit()
            .putString(KEY_CHANNEL, channel.apiName)
            .remove(KEY_LAST_CHECK)
            .apply()
        clearAvailable(context)
    }

    fun customSource(context: Context): String =
        prefs(context).getString(KEY_CUSTOM_SOURCE, null)?.trim().orEmpty()

    fun saveCustomSource(context: Context, source: String) {
        prefs(context).edit()
            .putString(KEY_CUSTOM_SOURCE, source.trim())
            .remove(KEY_LAST_CHECK)
            .apply()
        clearAvailable(context)
    }

    fun shouldAutoCheck(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val last = prefs(context).getLong(KEY_LAST_CHECK, 0L)
        return last <= 0L || nowMs < last || nowMs - last >= CHECK_INTERVAL_MS
    }

    fun recordCheck(context: Context, result: String, nowMs: Long = System.currentTimeMillis()) {
        prefs(context).edit()
            .putLong(KEY_LAST_CHECK, nowMs)
            .putString(KEY_LAST_RESULT, result)
            .apply()
    }

    fun lastResult(context: Context): String =
        prefs(context).getString(KEY_LAST_RESULT, null).orEmpty()

    fun saveAvailable(context: Context, release: UpdateRelease, channel: UpdateChannel) {
        prefs(context).edit()
            .putString(KEY_AVAIL_VERSION, release.version)
            .putLong(KEY_AVAIL_CODE, release.versionCode)
            .putString(KEY_AVAIL_NAME, release.apkName)
            .putString(KEY_AVAIL_URL, release.apkUrl)
            .putString(KEY_AVAIL_FALLBACK, release.fallbackApkUrl)
            .putString(KEY_AVAIL_SUMS, release.checksumsUrl)
            .putString(KEY_AVAIL_FALLBACK_SUMS, release.fallbackChecksumsUrl)
            .putString(KEY_AVAIL_SHA, release.sha256)
            .putLong(KEY_AVAIL_SIZE, release.size)
            .putString(KEY_AVAIL_NOTES, release.releaseNotes)
            .putString(KEY_AVAIL_CHANNEL, channel.apiName)
            .putString(KEY_AVAIL_SOURCE, release.sourceLabel)
            .apply()
    }

    internal fun hasAvailable(context: Context) = prefs(context).contains(KEY_AVAIL_VERSION)

    fun loadAvailable(
        context: Context,
        installedVersionCode: Long = BuildConfig.VERSION_CODE.toLong(),
        installedVersion: String = BuildConfig.VERSION_NAME,
        clearInvalid: Boolean = true,
    ): UpdateRelease? {
        val sp = prefs(context)
        val storedChannel = UpdateChannel.fromApiName(sp.getString(KEY_AVAIL_CHANNEL, null))
        if (storedChannel != channel(context)) {
            if (clearInvalid) clearAvailable(context)
            return null
        }
        val version = sp.getString(KEY_AVAIL_VERSION, null) ?: return null
        val apkName = sp.getString(KEY_AVAIL_NAME, null) ?: return null
        val apkUrl = sp.getString(KEY_AVAIL_URL, null) ?: return null
        val versionCode = sp.getLong(KEY_AVAIL_CODE, 0L)
        if (!UpdateVersion.isNewer(versionCode, version, installedVersionCode, installedVersion)) {
            if (clearInvalid) clearAvailable(context)
            return null
        }
        return UpdateRelease(
            version = version,
            versionCode = versionCode,
            apkName = apkName,
            apkUrl = apkUrl,
            fallbackApkUrl = sp.getString(KEY_AVAIL_FALLBACK, null),
            checksumsUrl = sp.getString(KEY_AVAIL_SUMS, null),
            fallbackChecksumsUrl = sp.getString(KEY_AVAIL_FALLBACK_SUMS, null),
            sha256 = sp.getString(KEY_AVAIL_SHA, null),
            size = sp.getLong(KEY_AVAIL_SIZE, -1L),
            releaseNotes = sp.getString(KEY_AVAIL_NOTES, null),
            sourceLabel = sp.getString(KEY_AVAIL_SOURCE, null).orEmpty(),
        )
    }

    fun clearAvailable(context: Context) {
        prefs(context).edit()
            .remove(KEY_AVAIL_VERSION)
            .remove(KEY_AVAIL_CODE)
            .remove(KEY_AVAIL_NAME)
            .remove(KEY_AVAIL_URL)
            .remove(KEY_AVAIL_FALLBACK)
            .remove(KEY_AVAIL_SUMS)
            .remove(KEY_AVAIL_FALLBACK_SUMS)
            .remove(KEY_AVAIL_SHA)
            .remove(KEY_AVAIL_SIZE)
            .remove(KEY_AVAIL_NOTES)
            .remove(KEY_AVAIL_CHANNEL)
            .remove(KEY_AVAIL_SOURCE)
            .apply()
    }
}

/** 进程级下载缓存目录管理，自动清理历史旧缓存。 */
object UpdateDownloadCache {
    private val lock = Any()
    private var retained: File? = null
    private val active = HashSet<File>()
    private val cleanedAtStart = AtomicBoolean(false)

    fun root(context: Context): File = File(context.applicationContext.cacheDir, "update")

    fun begin(context: Context): File = synchronized(lock) {
        val dir = root(context).apply { mkdirs() }
        pruneExcept(dir, retained, active)
        File(dir, UUID.randomUUID().toString()).apply {
            check(mkdirs()) { "无法创建更新缓存目录" }
            active.add(this)
        }
    }

    fun retain(dir: File) = synchronized(lock) {
        active.remove(dir)
        retained = dir
    }

    fun release(dir: File, delete: Boolean) = synchronized(lock) {
        active.remove(dir)
        if (retained == dir) retained = null
        if (delete) dir.deleteRecursively()
    }

    fun cleanupAtStartup(context: Context) {
        if (!cleanedAtStart.compareAndSet(false, true)) return
        synchronized(lock) {
            pruneExcept(root(context), retained, active)
        }
        // 清理已安装完成的外部备份旧包
        val ext = context.applicationContext.getExternalFilesDir("update") ?: return
        val pm = context.applicationContext.packageManager
        val current = BuildConfig.VERSION_CODE
        ext.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".apk", ignoreCase = true) }
            .forEach { f ->
                @Suppress("DEPRECATION")
                val code = runCatching { pm.getPackageArchiveInfo(f.absolutePath, 0)?.versionCode }.getOrNull()
                if (code != null && code <= current) f.delete()
            }
    }

    private fun pruneExcept(root: File, keep: File?, inFlight: Set<File>) {
        val keepCanon = keep?.let { runCatching { it.canonicalFile }.getOrNull() }
        val activeCanons = inFlight.mapNotNull { runCatching { it.canonicalFile }.getOrNull() }.toSet()
        root.listFiles().orEmpty()
            .filter { f ->
                if (!f.isDirectory) return@filter false
                val canon = runCatching { f.canonicalFile }.getOrNull() ?: return@filter false
                canon != keepCanon && canon !in activeCanons
            }
            .forEach { it.deleteRecursively() }
    }
}
