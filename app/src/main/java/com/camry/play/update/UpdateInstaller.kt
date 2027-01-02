package com.camry.play.update

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.camry.play.BuildConfig
import com.camry.play.Car
import com.camry.play.Logs
import com.camry.play.Root
import java.io.File
import java.io.IOException

/** 校验通过后的 APK 元数据。 */
data class VerifiedApk(
    val file: File,
    val versionName: String,
    val versionCode: Int,
    val sha256: String,
    val exportedPath: String?,
)

/**
 * 安装包校验与安装器：
 * 1. 强校验包名与当前应用签名一致性（参考 DiPlay PioneerDebugUpdater），阻止不同签名包误装；
 * 2. 可选导出副本到外部应用目录（参考 DiPlay UpdateApkExport），便于车机文件管理器手动安装；
 * 3. 支持「系统安装器」与 CamryPlay 专属「Root 静默安装（可选自动走先锋安全重启）」。
 *    Root 命令严格遵守 Root.kt 规则：100% 写死常量，不拼接任何外部路径或网络字符串。
 */
object UpdateInstaller {
    private const val UPDATE_DIR = "/data/data/${BuildConfig.APPLICATION_ID}/files/update"
    private const val PENDING = "$UPDATE_DIR/pending.apk"
    private const val STAGE = "/data/local/tmp/camryplay-update.apk"
    private const val DIAG = "jp.pioneer.ceam.widget.Diag.IDiagProxy"
    private const val LAUNCH = "${BuildConfig.APPLICATION_ID}/com.camry.play.MainActivity"

    /** Root 静默覆盖安装并重新打开应用（后台子进程执行，当前进程在安装完成瞬间会被系统重启）。 */
    internal const val CMD_INSTALL_RELAUNCH =
        "( cp $PENDING $STAGE && chmod 644 $STAGE && " +
            "{ pm install -r -d $STAGE > $UPDATE_DIR/install.log 2>&1; R=\$?; chmod 644 $UPDATE_DIR/install.log; [ \"\$R\" = 0 ]; } && " +
            "grep -q '^Success' $UPDATE_DIR/install.log && " +
            "rm -f $STAGE $PENDING && am start -n $LAUNCH; " +
            "rm -f $STAGE $PENDING ) >/dev/null 2>&1 &"

    /** Root 静默覆盖安装并走先锋诊断服务安全重启车机（INSTALL.md 推荐的升级后重启流程）。 */
    internal const val CMD_INSTALL_REBOOT =
        "( cp $PENDING $STAGE && chmod 644 $STAGE && " +
            "{ pm install -r -d $STAGE > $UPDATE_DIR/install.log 2>&1; R=\$?; chmod 644 $UPDATE_DIR/install.log; [ \"\$R\" = 0 ]; } && " +
            "grep -q '^Success' $UPDATE_DIR/install.log && " +
            "rm -f $STAGE $PENDING && sleep 1 && " +
            "service call $DIAG 25 s16 $DIAG; " +
            "rm -f $STAGE $PENDING ) >/dev/null 2>&1 &"

    /** 测试里可替换。 */
    internal var rootRunner: (String) -> String? = Root::run

    internal const val SPEED_UNKNOWN = "暂时无法确认车速，收到停车信号后才能重启安装"
    internal const val MOVING = "行车中禁止重启车机，请安全停车后再安装"

    /** 只有明确读到停车信号才能派发自动重启。 */
    internal fun rebootBlockReason(speed: Int = Car.speed): String? = when {
        speed < 0 -> SPEED_UNKNOWN
        speed > 0 -> MOVING
        else -> null
    }

    /**
     * 校验已下载或上传的 APK：
     * - 若提供 [expectedSha256]，先校验 SHA-256；
     * - 校验 APK 包名与当前运行应用完全一致；
     * - 校验 APK 签名证书与当前已安装版本完全一致（可捕获官方包 vs 自编译包不兼容）。
     */
    @Suppress("DEPRECATION")
    fun verifyApk(context: Context, apkFile: File, expectedSha256: String? = null): VerifiedApk {
        if (!apkFile.isFile || apkFile.length() <= 0L) {
            throw IOException("安装包文件无效")
        }
        val actualSha = UpdateChecksums.sha256Hex(apkFile)
        if (!expectedSha256.isNullOrBlank() && !UpdateChecksums.matches(expectedSha256, actualSha)) {
            throw IOException("SHA-256 校验失败，文件可能损坏或被篡改")
        }
        val pm = context.packageManager
        val archive = pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNATURES)
            ?: throw IOException("无法解析 APK，文件可能不完整")
        if (archive.packageName != context.packageName) {
            throw IOException("包名不匹配：期望 ${context.packageName}，实际 ${archive.packageName}")
        }
        val current = runCatching {
            pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
        }.getOrNull()
        val curSigs = current?.signatures
        val newSigs = archive.signatures
        if (curSigs.isNullOrEmpty()) {
            throw IOException("无法读取当前应用签名，已拒绝安装以保障安全")
        }
        if (newSigs.isNullOrEmpty() || !sameSignatures(curSigs, newSigs)) {
            throw IOException("签名证书与当前版本不一致（官方版与自编译版不可直接覆盖），需同签名包或卸载后重装")
        }
        val exported = exportCopy(context, apkFile)
        return VerifiedApk(
            file = apkFile,
            versionName = archive.versionName ?: "",
            versionCode = archive.versionCode,
            sha256 = actualSha,
            exportedPath = exported,
        )
    }

    @Suppress("DEPRECATION")
    private fun sameSignatures(
        a: Array<android.content.pm.Signature>,
        b: Array<android.content.pm.Signature>,
    ): Boolean {
        if (a.size != b.size) return false
        val setA = a.map { it.toCharsString() }.toSet()
        val setB = b.map { it.toCharsString() }.toSet()
        return setA == setB
    }

    /** 导出副本到 /sdcard/Android/data/<包名>/files/update/，便于无系统安装器时手动打开。 */
    private fun exportCopy(context: Context, apkFile: File): String? = runCatching {
        val dir = context.getExternalFilesDir("update") ?: return null
        if (!dir.isDirectory && !dir.mkdirs()) return null
        dir.listFiles().orEmpty()
            .filter { it.isFile && it.name != apkFile.name }
            .forEach { it.delete() }
        val target = File(dir, apkFile.name)
        apkFile.copyTo(target, overwrite = true)
        target.absolutePath
    }.getOrNull()

    /** 调起系统安装器（参考 DiPlay PioneerDebugActivity & DiPlayActivity）。 */
    @Suppress("DEPRECATION")
    fun launchSystemInstaller(context: Context, apkFile: File): String? {
        return try {
            val uri = UpdateApkProvider.uriFor(context, apkFile)
            val intent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
                setDataAndType(uri, UpdateApkProvider.MIME_APK)
                clipData = ClipData.newRawUri("CamryPlay Update", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val pm = context.packageManager
            val targets = pm.queryIntentActivities(intent, 0)
            val launch = if (targets.isNotEmpty()) {
                intent
            } else {
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, UpdateApkProvider.MIME_APK)
                    clipData = ClipData.newRawUri("CamryPlay Update", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            for (t in pm.queryIntentActivities(launch, 0)) {
                context.grantUriPermission(t.activityInfo.packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(launch)
            Logs.core("已调起系统安装器：${apkFile.name}")
            null
        } catch (e: Exception) {
            Logs.warn("调起系统安装器失败：${e.message}")
            "无法打开系统安装器：${e.message}"
        }
    }

    /**
     * 通过车机原厂 Root 通道静默覆盖安装。
     * 先把已校验的 APK 拷入固定路径 files/update/pending.apk，再触发写死的常量命令。
     * 返回 null 表示安装任务已派发（成功后系统会重启进程或重启车机），否则返回失败原因。
     */
    fun installWithRoot(context: Context, apkFile: File, rebootAfter: Boolean): String? {
        val pending = File(context.applicationContext.filesDir, "update/pending.apk")
        return try {
            val dir = File(context.applicationContext.filesDir, "update").apply { mkdirs() }
            File(dir, "install.log").delete()
            apkFile.copyTo(pending, overwrite = true)
            // 断连和拷贝期间车速可能改变。派发前最后一次核对，保留原始已校验包供停车后重试。
            if (rebootAfter) rebootBlockReason()?.let { reason ->
                pending.delete()
                return reason
            }
            val cmd = if (rebootAfter) CMD_INSTALL_REBOOT else CMD_INSTALL_RELAUNCH
            val err = rootRunner(cmd)
            if (err != null) {
                pending.delete()
                Logs.warn("Root 静默安装派发失败：$err")
                return "Root 安装不可用：$err"
            }
            Logs.core(if (rebootAfter) "已启动静默安装，完成后将自动重启车机" else "已启动静默安装，完成后将自动重新打开应用")
            null
        } catch (e: Exception) {
            runCatching { pending.delete() }
            Logs.warn("准备静默安装包失败：${e.message}")
            "准备安装包失败：${e.message}"
        }
    }
}
