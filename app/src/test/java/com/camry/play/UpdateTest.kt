package com.camry.play

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Looper
import com.camry.play.update.DownloadCancelledException
import com.camry.play.update.UpdateApkProvider
import com.camry.play.update.UpdateCatalog
import com.camry.play.update.UpdateChannel
import com.camry.play.update.UpdateChecksums
import com.camry.play.update.UpdateClient
import com.camry.play.update.UpdateDownloadCache
import com.camry.play.update.UpdateInstaller
import com.camry.play.update.UpdateStage
import com.camry.play.update.UpdateStore
import com.camry.play.update.UpdateUploadServer
import com.camry.play.update.UpdateVersion
import com.camry.play.update.Updater
import com.camry.play.ui.updateSheet
import com.camry.play.ui.updateSourceSheet
import com.camry.play.ui.uploadSheet
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], qualifiers = "w1280dp-h720dp-land-mdpi")
class UpdateTest {
    @After
    fun tearDown() {
        Updater.resetForTest()
        UpdateUploadServer.stop()
        UpdateInstaller.rootRunner = Root::run
    }

    @Test
    fun parsesDiPlayV1ManifestPreferringArmeabiAndFallbacks() {
        val sha = "a".repeat(64)
        val json = """
            {
              "schemaVersion": 1,
              "appId": "camryplay",
              "platform": "android",
              "channel": "stable",
              "version": "0.2.17",
              "versionCode": 55,
              "mandatory": false,
              "releaseNotes": "1. 新增在线升级\n2. 提升稳定性",
              "artifacts": [
                {
                  "name": "CamryPlay-0.2.17-universal.apk",
                  "arch": "universal",
                  "url": "https://r2.example.com/universal.apk",
                  "checksumsUrl": "https://r2.example.com/SHA256SUMS.txt"
                },
                {
                  "name": "CamryPlay-0.2.17-armv7.apk",
                  "arch": "armeabi-v7a",
                  "url": "https://cnb.example.com/armv7.apk",
                  "fallbackUrl": "https://r2.example.com/armv7.apk",
                  "checksumsUrl": "https://cnb.example.com/SHA256SUMS.txt",
                  "fallbackChecksumsUrl": "https://r2.example.com/SHA256SUMS.txt",
                  "sha256": "$sha",
                  "size": 240000
                }
              ]
            }
        """.trimIndent()
        val parsed = UpdateCatalog.parse(json, UpdateChannel.STABLE, allowHttp = false)
        assertTrue(parsed is UpdateCatalog.Parsed.Release)
        val rel = (parsed as UpdateCatalog.Parsed.Release).release
        assertEquals("0.2.17", rel.version)
        assertEquals(55L, rel.versionCode)
        assertEquals("CamryPlay-0.2.17-armv7.apk", rel.apkName)
        assertEquals("https://cnb.example.com/armv7.apk", rel.apkUrl)
        assertEquals("https://r2.example.com/armv7.apk", rel.fallbackApkUrl)
        assertEquals(sha, rel.sha256)
        assertEquals(240000L, rel.size)
        assertTrue(rel.releaseNotes!!.contains("新增在线升级"))
    }

    @Test
    fun diPlayManifestRejectsHttpWhenDisallowedAndHandlesNoUpdate() {
        val noUpd = """{"schemaVersion":1,"updateAvailable":false}"""
        assertTrue(UpdateCatalog.parse(noUpd) is UpdateCatalog.Parsed.NoUpdateAvailable)

        val httpJson = """
            {"schemaVersion":1,"version":"0.2.17","versionCode":55,
             "artifacts":[{"name":"a.apk","url":"http://192.168.1.2/a.apk"}]}
        """.trimIndent()
        assertNull(UpdateCatalog.parse(httpJson, allowHttp = false))
        assertTrue(UpdateCatalog.parse(httpJson, allowHttp = true) is UpdateCatalog.Parsed.Release)
    }

    @Test
    fun parsesGitHubReleaseAndPrereleaseChannels() {
        val sha = "b".repeat(64)
        val arr = """
            [
              {
                "tag_name": "v0.2.18-beta.1",
                "prerelease": true,
                "draft": false,
                "body": "测试版\nversionCode: 56",
                "assets": [
                  {
                    "name": "CamryPlay-0.2.18-beta.1.apk",
                    "size": 250000,
                    "digest": "sha256:$sha",
                    "browser_download_url": "https://github.com/u/r/releases/download/v0.2.18-beta.1/CamryPlay-0.2.18-beta.1.apk"
                  }
                ]
              },
              {
                "tag_name": "0.2.17",
                "prerelease": false,
                "draft": false,
                "body": "正式版说明",
                "assets": [
                  {
                    "name": "CamryPlay-0.2.17.apk",
                    "size": 235000,
                    "browser_download_url": "https://github.com/u/r/releases/download/0.2.17/CamryPlay-0.2.17.apk"
                  },
                  {
                    "name": "SHA256SUMS.txt",
                    "browser_download_url": "https://github.com/u/r/releases/download/0.2.17/SHA256SUMS.txt"
                  }
                ]
              }
            ]
        """.trimIndent()

        val stable = UpdateCatalog.parse(arr, UpdateChannel.STABLE) as UpdateCatalog.Parsed.Release
        assertEquals("0.2.17", stable.release.version)
        assertEquals(0L, stable.release.versionCode)
        assertNotNull(stable.release.checksumsUrl)

        val beta = UpdateCatalog.parse(arr, UpdateChannel.BETA) as UpdateCatalog.Parsed.Release
        assertEquals("0.2.18-beta.1", beta.release.version)
        assertEquals(56L, beta.release.versionCode)
        assertEquals(sha, beta.release.sha256)
    }

    @Test
    fun versionComparisonUsesVersionCodeFirstAndSemverFallback() {
        assertTrue(UpdateVersion.isNewer(55, "0.2.16", 54, "0.2.16"))
        assertFalse(UpdateVersion.isNewer(54, "0.2.99", 54, "0.2.16"))
        assertTrue(UpdateVersion.isNewer(0, "0.2.17", 54, "0.2.16"))
        assertFalse(UpdateVersion.isNewer(0, "0.2.16", 54, "0.2.16"))
        assertTrue(UpdateVersion.isNewer(0, "0.2.17", 54, "0.2.17-beta.1"))
        assertTrue(UpdateVersion.isNewer(0, "0.2.17-beta.2", 54, "0.2.17-beta.1"))
        assertFalse(UpdateVersion.isNewer(0, "0.2.17-alpha.1", 54, "0.2.17-beta.1"))
    }

    @Test
    fun checksumsParseAndMatch() {
        val hex = "0123456789abcdef".repeat(4)
        val parsed = UpdateChecksums.parse("$hex  *CamryPlay-0.2.17.apk\nignored line\n")
        assertTrue(UpdateChecksums.matchesMap(parsed, "CamryPlay-0.2.17.apk", hex.uppercase()))
        assertFalse(UpdateChecksums.matchesMap(parsed, "CamryPlay-0.2.17.apk", "f".repeat(64)))
        assertFalse(UpdateChecksums.matchesMap(parsed, "other.apk", hex))
    }

    @Test
    fun resolvesEndpointsAcrossDiPlayStaticJsonAndGitHub() {
        assertEquals("towersip/camryplay", BuildConfig.UPDATE_GITHUB_REPO)

        val defaultEp = UpdateClient.resolveEndpoint("", UpdateChannel.STABLE, "id1")
        assertEquals("https://api.github.com/repos/towersip/camryplay/releases/latest", defaultEp.url)
        assertEquals("https://github.com/towersip/camryplay/releases/latest/download/latest.json", defaultEp.fallbackUrl)

        val diplay = UpdateClient.resolveEndpoint("https://upd.example.com/", UpdateChannel.BETA, "AbC1234567", "", "camryplay", "towersip/camryplay")
        assertEquals("https://upd.example.com/api/v1/apps/camryplay/android/beta/latest?id=AbC1234567", diplay.url)
        assertFalse(diplay.allowHttp)

        val direct = UpdateClient.resolveEndpoint("http://192.168.1.9:8080/latest.json", UpdateChannel.STABLE, "id1")
        assertEquals("http://192.168.1.9:8080/latest.json", direct.url)
        assertTrue(direct.allowHttp)

        val gh = UpdateClient.resolveEndpoint("github:user/fork", UpdateChannel.STABLE, "id1")
        assertEquals("https://api.github.com/repos/user/fork/releases/latest", gh.url)
        assertEquals("https://github.com/user/fork/releases/latest/download/latest.json", gh.fallbackUrl)

        val ghBeta = UpdateClient.resolveEndpoint("https://github.com/user/fork", UpdateChannel.BETA, "id1")
        assertEquals("https://api.github.com/repos/user/fork/releases?per_page=10", ghBeta.url)
        assertNull(ghBeta.fallbackUrl)
    }

    @Test
    fun clientDownloadsWithFallbackAndSupportsCancellation() {
        val payload = ByteArray(16384) { (it % 251).toByte() }
        val srv = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val t = Thread {
            while (!srv.isClosed) {
                try {
                    srv.accept().use { s ->
                        val head = ByteArray(1024)
                        val n = s.getInputStream().read(head)
                        val line = if (n > 0) String(head, 0, n).lineSequence().firstOrNull().orEmpty() else ""
                        val out = s.getOutputStream()
                        when {
                            line.startsWith("GET /fail") -> {
                                out.write("HTTP/1.1 503 Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            }
                            line.startsWith("GET /redir") -> {
                                out.write("HTTP/1.1 302 Found\r\nLocation: /ok.apk\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            }
                            else -> {
                                out.write("HTTP/1.1 200 OK\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n".toByteArray())
                                out.write(payload)
                            }
                        }
                        out.flush()
                    }
                } catch (_: Exception) {
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val base = "http://127.0.0.1:${srv.localPort}"
            val outFile = File(RuntimeEnvironment.getApplication().cacheDir, "test-dl.apk")
            var lastWritten = 0L
            UpdateClient.downloadWithFallback(
                "$base/fail.apk",
                "$base/redir.apk",
                outFile,
                AtomicBoolean(false),
            ) { w, _ -> lastWritten = w }
            assertEquals(payload.size.toLong(), lastWritten)
            assertEquals(UpdateChecksums.sha256Hex(payload.inputStream()), UpdateChecksums.sha256Hex(outFile))

            val cancelledFile = File(RuntimeEnvironment.getApplication().cacheDir, "test-cancel.apk")
            var threwCancel = false
            try {
                UpdateClient.download("$base/ok.apk", cancelledFile, AtomicBoolean(true)) { _, _ -> }
            } catch (_: DownloadCancelledException) {
                threwCancel = true
            }
            assertTrue(threwCancel)
            assertFalse(cancelledFile.exists())
        } finally {
            srv.close()
            t.interrupt()
        }
    }

    @Test
    fun apkProviderRejectsTraversalAndNonApk() {
        val ctx = RuntimeEnvironment.getApplication()
        val dir = UpdateDownloadCache.begin(ctx)
        val apk = File(dir, "CamryPlay 测试 #1.apk").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val uri = UpdateApkProvider.uriFor(ctx, apk)
        assertTrue(uri.toString().startsWith("content://${ctx.packageName}.update-apks/"))

        val provider = Robolectric.setupContentProvider(UpdateApkProvider::class.java, "${ctx.packageName}.update-apks")
        val cursor = provider.query(uri, null, null, null, null)
        assertTrue(cursor.moveToFirst())
        assertEquals("CamryPlay 测试 #1.apk", cursor.getString(0))
        assertEquals(4L, cursor.getLong(1))
        cursor.close()
        provider.openFile(uri, "r").close()

        var denied = false
        try {
            provider.openFile(Uri.parse("content://${ctx.packageName}.update-apks/..%2Fshared_prefs/a.apk"), "r")
        } catch (_: SecurityException) {
            denied = true
        }
        assertTrue(denied)

        var writeDenied = false
        try {
            provider.openFile(uri, "rw")
        } catch (_: SecurityException) {
            writeDenied = true
        }
        assertTrue(writeDenied)
        UpdateDownloadCache.release(dir, delete = true)
    }

    @Test
    fun rootInstallerUsesConstantCommandsOnly() {
        val ran = ArrayList<String>()
        UpdateInstaller.rootRunner = { cmd -> ran.add(cmd); null }
        val ctx = RuntimeEnvironment.getApplication()
        val apk = File(ctx.cacheDir, "sample.apk").apply { writeBytes(byteArrayOf(0x50, 0x4B)) }
        assertNull(UpdateInstaller.installWithRoot(ctx, apk, rebootAfter = true))
        assertEquals(1, ran.size)
        assertEquals(UpdateInstaller.CMD_INSTALL_REBOOT, ran[0])
        assertTrue(ran[0].contains("pm install -r -d") && ran[0].contains("chmod 644") && ran[0].contains("grep -q '^Success'") && ran[0].contains("IDiagProxy"))
        assertTrue(UpdateInstaller.CMD_INSTALL_RELAUNCH.contains("chmod 644") && UpdateInstaller.CMD_INSTALL_RELAUNCH.contains("rm -f /data/local/tmp/camryplay-update.apk /data/data/"))
    }

    @Test
    fun silentCheckDoesNotClobberReadyOrInstallingState() {
        val ctx = RuntimeEnvironment.getApplication()
        val dir = UpdateDownloadCache.begin(ctx)
        val apk = File(dir, "local.apk").apply { writeBytes(byteArrayOf(0x50, 0x4B)) }
        Updater.acceptLocalApk(dir, com.camry.play.update.VerifiedApk(apk, "0.2.19", 57, "a".repeat(64), null))
        assertEquals(UpdateStage.READY, Updater.stage)
        var called = false
        Updater.connectionFactory = { _ -> { _ -> called = true; throw IllegalStateException("should not run") } }
        Updater.check(ctx, silent = true)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("READY 状态下静默检查不得覆盖已就绪更新包", called)
        assertEquals(UpdateStage.READY, Updater.stage)
    }

    @Test
    fun uploadServerServesPageAndRejectsInvalidApk() {
        val ctx = RuntimeEnvironment.getApplication()
        val local = InetAddress.getByName("127.0.0.1")
        assertTrue(UpdateUploadServer.start(ctx, local, 0) { _, _ -> })
        val port = UpdateUploadServer.port

        fun talk(raw: ByteArray): String = Socket(local, port).use { s ->
            s.soTimeout = 5000
            s.getOutputStream().write(raw)
            s.getOutputStream().flush()
            s.getInputStream().readBytes().toString(Charsets.UTF_8)
        }

        val page = talk("GET / HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
        assertTrue(page.startsWith("HTTP/1.1 200 OK"))
        assertTrue(page.contains("CamryPlay 升级"))

        val info = talk("GET /info HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
        assertTrue(info.contains(BuildConfig.VERSION_NAME))

        val badBody = "not-an-apk".toByteArray()
        val req = ("POST /upload HTTP/1.1\r\nHost: x\r\nContent-Length: ${badBody.size}\r\nX-File-Name: bad.apk\r\n\r\n").toByteArray() + badBody
        val resp = talk(req)
        assertTrue(resp.startsWith("HTTP/1.1 400 "))
        assertTrue(resp.contains("\"ok\":false"))
    }

    @Test
    fun updateSheetsBuildAndDrawOnApi25() {
        val ctx = RuntimeEnvironment.getApplication()
        assertEquals(10, UpdateStore.clientId(ctx).length)
        val controller = Robolectric.buildActivity(MainActivity::class.java, Intent().putExtra("demo", "ok")).setup()
        val a = controller.get()
        shadowOf(Looper.getMainLooper()).idle()
        for (maker in listOf(::updateSheet, ::updateSourceSheet, ::uploadSheet)) {
            a.openOverlay(maker)
            shadowOf(Looper.getMainLooper()).idle()
            val v = a.window.decorView
            v.draw(Canvas(Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)))
        }
        a.closeOverlay()
        assertFalse(UpdateUploadServer.running)
        controller.pause().stop().destroy()
    }
}
