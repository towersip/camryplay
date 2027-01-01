package com.camry.play.update

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/** 更新渠道，与 DiPlay-for-Camry 的 stable / beta / alpha 对齐。 */
enum class UpdateChannel(val apiName: String, val label: String) {
    STABLE("stable", "正式版"),
    BETA("beta", "测试版"),
    ALPHA("alpha", "内测版");

    companion object {
        fun fromApiName(value: String?): UpdateChannel? =
            values().firstOrNull { it.apiName.equals(value?.trim(), ignoreCase = true) }
    }
}

/** 更新状态机阶段。 */
enum class UpdateStage {
    IDLE,
    CHECKING,
    AVAILABLE,
    DOWNLOADING,
    VERIFYING,
    READY,
    INSTALLING,
    FAILED,
}

/** 解析出的可下载版本信息。 */
data class UpdateRelease(
    val version: String,
    val versionCode: Long,
    val apkName: String,
    val apkUrl: String,
    val fallbackApkUrl: String? = null,
    val checksumsUrl: String? = null,
    val fallbackChecksumsUrl: String? = null,
    val sha256: String? = null,
    val size: Long = -1L,
    val releaseNotes: String? = null,
    val mandatory: Boolean = false,
    val sourceLabel: String = "",
)

/** 检查更新结果。 */
sealed class UpdateLookupResult {
    data class Available(val release: UpdateRelease) : UpdateLookupResult()
    data class UpToDate(val latestVersion: String? = null) : UpdateLookupResult()
    object ChannelUnavailable : UpdateLookupResult()
}

/**
 * 版本比较：
 * - 清单里提供了正整数 versionCode 时，以 versionCode 为唯一权威（与 DiPlay 规则一致）；
 * - 若来源是 GitHub Releases 等未带 versionCode 的接口，按语义化版本号比较。
 */
object UpdateVersion {
    fun isNewer(
        remoteVersionCode: Long,
        remoteVersion: String,
        installedVersionCode: Long,
        installedVersion: String,
    ): Boolean {
        if (remoteVersionCode > 0L && installedVersionCode > 0L) {
            return remoteVersionCode > installedVersionCode
        }
        return compareSemver(remoteVersion, installedVersion) > 0
    }

    internal fun compareSemver(a: String, b: String): Int {
        val pa = parseSemver(a)
        val pb = parseSemver(b)
        val maxCore = maxOf(pa.core.size, pb.core.size)
        for (i in 0 until maxCore) {
            val va = if (i < pa.core.size) pa.core[i] else 0
            val vb = if (i < pb.core.size) pb.core[i] else 0
            if (va != vb) return va.compareTo(vb)
        }
        if (pa.pre.isEmpty() && pb.pre.isEmpty()) return 0
        if (pa.pre.isEmpty()) return 1      // 正式版 > 预发布版
        if (pb.pre.isEmpty()) return -1
        val maxPre = maxOf(pa.pre.size, pb.pre.size)
        for (i in 0 until maxPre) {
            if (i >= pa.pre.size) return -1
            if (i >= pb.pre.size) return 1
            val sa = pa.pre[i]
            val sb = pb.pre[i]
            val na = sa.toLongOrNull()
            val nb = sb.toLongOrNull()
            val cmp = when {
                na != null && nb != null -> na.compareTo(nb)
                na != null -> -1
                nb != null -> 1
                else -> sa.compareTo(sb, ignoreCase = true)
            }
            if (cmp != 0) return cmp
        }
        return 0
    }

    private data class Semver(val core: List<Int>, val pre: List<String>)

    private fun parseSemver(raw: String): Semver {
        val cleaned = raw.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('+')
        // 兼容形如 "CamryPlay_0.2.17-beta.01" 的前缀展示名
        val start = cleaned.indexOfFirst { it in '0'..'9' }
        val body = if (start >= 0) cleaned.substring(start) else cleaned
        val dash = body.indexOf('-')
        val corePart = if (dash >= 0) body.substring(0, dash) else body
        val prePart = if (dash >= 0) body.substring(dash + 1) else ""
        val core = corePart.split('.').mapNotNull { part ->
            part.takeWhile { it in '0'..'9' }.toIntOrNull()
        }
        val pre = if (prePart.isEmpty()) emptyList() else prePart.split('.', '-', '_').filter { it.isNotEmpty() }
        return Semver(core, pre)
    }
}

/** SHA-256 计算与 SHA256SUMS.txt 校验，参考 DiPlay UpdateChecksums。 */
object UpdateChecksums {
    private val LINE = Regex("^([0-9a-fA-F]{64})\\s+\\*?([^\\s].*)$")
    private val HEX64 = Regex("^[0-9a-fA-F]{64}$")

    fun parse(text: String): Map<String, String> =
        text.lineSequence()
            .mapNotNull { line ->
                LINE.find(line.trim())?.let { match ->
                    val name = match.groupValues[2].trim().substringAfterLast('/')
                    name to match.groupValues[1].lowercase()
                }
            }
            .toMap()

    fun isValidHex(value: String?): Boolean = value != null && HEX64.matches(value.trim())

    fun sha256Hex(file: File): String = file.inputStream().use { sha256Hex(it) }

    fun sha256Hex(source: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = source.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun matches(expectedHex: String, actualHex: String): Boolean {
        if (!isValidHex(expectedHex) || !isValidHex(actualHex)) return false
        return MessageDigest.isEqual(
            expectedHex.trim().lowercase().toByteArray(),
            actualHex.trim().lowercase().toByteArray(),
        )
    }

    fun matchesMap(expected: Map<String, String>, fileName: String, actualHex: String): Boolean {
        val key = fileName.substringAfterLast('/')
        val wanted = expected[key] ?: expected[fileName] ?: return false
        return matches(wanted, actualHex)
    }
}

/**
 * 更新清单解析器：
 * 1. 完整兼容 DiPlay-for-Camry v1 清单格式（schemaVersion = 1，含 CNB 主链接 + R2 fallbackUrl 容灾、SHA256SUMS.txt、内联 sha256）。
 * 2. 同时兼容 GitHub Releases API 响应（单条对象或发布列表数组，支持 prerelease 映射测试/内测通道及 GitHub 原生 asset digest）。
 */
object UpdateCatalog {
    const val CHECKSUMS_FILE = "SHA256SUMS.txt"
    const val MAX_RELEASE_NOTES_CHARS = 4_000

    sealed class Parsed {
        data class Release(val release: UpdateRelease) : Parsed()
        object NoUpdateAvailable : Parsed()
    }

    /**
     * 解析清单文本。[allowHttp] 为真时允许自定义局域网 HTTP 地址；正式公网源强制 HTTPS。
     */
    fun parse(json: String, channel: UpdateChannel = UpdateChannel.STABLE, allowHttp: Boolean = false): Parsed? {
        val trimmed = json.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("[")) {
            val arr = runCatching { JSONArray(trimmed) }.getOrNull() ?: return null
            return parseGitHubReleaseArray(arr, channel, allowHttp)
        }
        val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
        if (obj.has("schemaVersion")) {
            return parseDiPlayManifest(obj, allowHttp)
        }
        if (obj.has("tag_name") && obj.has("assets")) {
            return parseGitHubReleaseObject(obj, allowHttp)?.let { Parsed.Release(it) }
        }
        return null
    }

    private fun parseDiPlayManifest(manifest: JSONObject, allowHttp: Boolean): Parsed? {
        if (manifest.optInt("schemaVersion") != 1) return null
        if (manifest.has("updateAvailable") && !manifest.optBoolean("updateAvailable")) {
            return Parsed.NoUpdateAvailable
        }
        val version = manifest.optString("versionName").trim().ifEmpty { manifest.optString("version").trim() }
        val versionCode = manifest.optLong("versionCode", -1L)
        if (version.isEmpty() || versionCode <= 0L) return null

        val artifacts = manifest.optJSONArray("artifacts") ?: return null
        var armeabi: JSONObject? = null
        var universal: JSONObject? = null
        var unspecified: JSONObject? = null
        var sawIncompatible = false
        for (i in 0 until artifacts.length()) {
            val a = artifacts.optJSONObject(i) ?: continue
            if (!a.optString("name").trim().endsWith(".apk", ignoreCase = true)) continue
            when (a.optString("arch").trim().lowercase()) {
                "armeabi-v7a" -> if (armeabi == null) armeabi = a
                "universal" -> if (universal == null) universal = a
                "" -> if (unspecified == null) unspecified = a
                else -> sawIncompatible = true
            }
        }
        val artifact = armeabi ?: universal ?: unspecified ?: return if (sawIncompatible) Parsed.NoUpdateAvailable else null

        val apkName = sanitizeFileName(artifact.optString("name")) ?: return null
        val apkUrl = validUrl(artifact.optString("url"), allowHttp) ?: return null
        val fallbackApkUrl = validUrl(artifact.optString("fallbackUrl"), allowHttp)
        val checksumsUrl = validUrl(artifact.optString("checksumsUrl"), allowHttp)
        val fallbackChecksumsUrl = validUrl(artifact.optString("fallbackChecksumsUrl"), allowHttp)
        val inlineSha = artifact.optString("sha256").trim().lowercase().takeIf { UpdateChecksums.isValidHex(it) }
        val size = artifact.optLong("size", -1L)
        val mandatory = manifest.optBoolean("mandatory", false)
        val notes = manifest.optString("releaseNotes").trim().takeIf { it.isNotEmpty() }?.take(MAX_RELEASE_NOTES_CHARS)

        return Parsed.Release(
            UpdateRelease(
                version = version,
                versionCode = versionCode,
                apkName = apkName,
                apkUrl = apkUrl,
                fallbackApkUrl = fallbackApkUrl,
                checksumsUrl = checksumsUrl,
                fallbackChecksumsUrl = fallbackChecksumsUrl,
                sha256 = inlineSha,
                size = size,
                releaseNotes = notes,
                mandatory = mandatory,
                sourceLabel = "DiPlay 更新服务",
            ),
        )
    }

    private fun parseGitHubReleaseArray(arr: JSONArray, channel: UpdateChannel, allowHttp: Boolean): Parsed? {
        var fallback: UpdateRelease? = null
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            if (item.optBoolean("draft", false)) continue
            val pre = item.optBoolean("prerelease", false)
            if (channel == UpdateChannel.STABLE && pre) continue
            val parsed = parseGitHubReleaseObject(item, allowHttp) ?: continue
            if (channel == UpdateChannel.STABLE) return Parsed.Release(parsed)
            val tag = parsed.version.lowercase()
            val matchesChannel = when (channel) {
                UpdateChannel.ALPHA -> tag.contains("alpha")
                UpdateChannel.BETA -> tag.contains("beta") || !tag.contains("alpha")
                UpdateChannel.STABLE -> !pre
            }
            if (matchesChannel) return Parsed.Release(parsed)
            if (fallback == null) fallback = parsed
        }
        return fallback?.let { Parsed.Release(it) } ?: Parsed.NoUpdateAvailable
    }

    private fun parseGitHubReleaseObject(obj: JSONObject, allowHttp: Boolean): UpdateRelease? {
        val tag = obj.optString("tag_name").trim().removePrefix("v").removePrefix("V")
        if (tag.isEmpty()) return null
        val assets = obj.optJSONArray("assets") ?: return null
        var apkAsset: JSONObject? = null
        var checksumsUrl: String? = null
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            val name = a.optString("name").trim()
            val url = validUrl(a.optString("browser_download_url"), allowHttp) ?: continue
            when {
                name.endsWith(".apk", ignoreCase = true) && apkAsset == null -> apkAsset = a
                name.equals(CHECKSUMS_FILE, ignoreCase = true) -> checksumsUrl = url
            }
        }
        val apk = apkAsset ?: return null
        val apkName = sanitizeFileName(apk.optString("name")) ?: return null
        val apkUrl = validUrl(apk.optString("browser_download_url"), allowHttp) ?: return null
        val digest = apk.optString("digest").trim()
        val inlineSha = if (digest.startsWith("sha256:", ignoreCase = true)) {
            digest.substringAfter(':').trim().lowercase().takeIf { UpdateChecksums.isValidHex(it) }
        } else null
        val size = apk.optLong("size", -1L)
        val notes = obj.optString("body").trim().takeIf { it.isNotEmpty() }?.take(MAX_RELEASE_NOTES_CHARS)
        val versionCode = extractVersionCode(notes)
        return UpdateRelease(
            version = tag,
            versionCode = versionCode,
            apkName = apkName,
            apkUrl = apkUrl,
            checksumsUrl = checksumsUrl,
            sha256 = inlineSha,
            size = size,
            releaseNotes = notes,
            sourceLabel = "GitHub Releases",
        )
    }

    /** 若发布说明中注明了 versionCode（如 `versionCode: 55`），可提前提取；否则为 0 走语义化版本比较。 */
    private fun extractVersionCode(notes: String?): Long {
        if (notes.isNullOrEmpty()) return 0L
        val m = Regex("(?i)\\bversionCode\\s*[:=]\\s*(\\d+)").find(notes) ?: return 0L
        return m.groupValues[1].toLongOrNull() ?: 0L
    }

    private fun validUrl(raw: String?, allowHttp: Boolean): String? {
        val url = raw?.trim() ?: return null
        if (url.isEmpty()) return null
        return when {
            url.startsWith("https://", ignoreCase = true) -> url
            allowHttp && url.startsWith("http://", ignoreCase = true) -> url
            else -> null
        }
    }

    internal fun sanitizeFileName(raw: String?): String? {
        val name = raw?.trim() ?: return null
        if (name.isEmpty() || name.contains('/') || name.contains('\\') || name == "." || name == "..") return null
        return name
    }
}
