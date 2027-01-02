package com.camry.play

import android.content.Intent
import android.content.pm.PackageInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.location.Location
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import com.camry.play.carplay.AirPlay
import com.camry.play.carplay.Outbox
import com.camry.play.carplay.Playout
import com.camry.play.ui.Projection
import com.camry.play.ui.Segmented
import com.camry.play.ui.Theme
import com.camry.play.ui.Timeline
import com.camry.play.ui.updateSheet
import com.camry.play.ui.uploadSheet
import com.camry.play.update.UpdateChannel
import com.camry.play.update.UpdateClient
import com.camry.play.update.UpdateDownloadCache
import com.camry.play.update.UpdateInstaller
import com.camry.play.update.UpdateRelease
import com.camry.play.update.UpdateStore
import com.camry.play.update.UpdateStage
import com.camry.play.update.UpdateUploadServer
import com.camry.play.update.Updater
import com.camry.play.update.VerifiedApk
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
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 行车安全专项压力与回归测试：
 * 覆盖触控残留防卡死、隧道自动切昼夜防抖动、OTA 主线程安全与行车禁重启互锁、
 * 音频/协议边界与 OOM 防护、传感器异常值防护、以及高并发队列与监听器重入安全。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], qualifiers = "w1280dp-h720dp-land-mdpi")
class SafetyStressTest {

    @After
    fun tearDown() {
        Updater.resetForTest()
        UpdateUploadServer.stop()
        UpdateInstaller.rootRunner = Root::run
        Session.end()
        Audio.end()
        setCarSpeed(-1)
        Prefs[Prefs.APPEARANCE] = 0
    }

    private fun setCarSpeed(speed: Int) {
        Car.speed = speed
    }

    private fun touchEvent(
        downTime: Long,
        eventTime: Long,
        action: Int,
        ids: IntArray,
        xs: FloatArray,
        ys: FloatArray,
    ): MotionEvent {
        val props = Array(ids.size) { i ->
            MotionEvent.PointerProperties().apply {
                id = ids[i]
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(ids.size) { i ->
            MotionEvent.PointerCoords().apply {
                x = xs[i]
                y = ys[i]
                pressure = 1f
                size = 1f
            }
        }
        return MotionEvent.obtain(
            downTime, eventTime, action, ids.size, props, coords,
            0, 0, 1f, 1f, 0, 0, 0, 0,
        )
    }

    /** 1) 投屏触控防幽灵触点与三指中断恢复：500 轮随机中断后单指点按永不卡死、不串成双指缩放。 */
    @Test
    fun projectionTouchNeverSticksBlockedOrLeavesPhantomFingers() {
        val ctx = RuntimeEnvironment.getApplication()
        var quickCount = 0
        val p = Projection(ctx) { quickCount++ }
        p.layout(0, 0, 1280, 720)
        p.active = true

        val blockedField = Projection::class.java.getDeclaredField("blocked").apply { isAccessible = true }
        val reportField = Projection::class.java.getDeclaredField("report").apply { isAccessible = true }
        val report = reportField.get(p)
        val ownerField = report.javaClass.getDeclaredField("owner").apply { isAccessible = true }
        fun activeFingers(): Int = (ownerField.get(report) as IntArray).count { it >= 0 }

        // 场景 A：双指按下中途 hideProjection (active = false)，残留触点必须清零
        val t0 = SystemClock.uptimeMillis()
        p.dispatchTouchEvent(touchEvent(t0, t0, MotionEvent.ACTION_DOWN, intArrayOf(1), floatArrayOf(200f), floatArrayOf(200f)))
        p.dispatchTouchEvent(
            touchEvent(
                t0, t0 + 15,
                MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                intArrayOf(1, 2), floatArrayOf(200f, 400f), floatArrayOf(200f, 200f),
            ),
        )
        assertEquals("双指按下中", 2, activeFingers())
        p.active = false
        assertEquals("隐藏投屏后必须立刻释放所有幽灵触点", 0, activeFingers())
        assertFalse("隐藏投屏后 blocked 必须复位", blockedField.getBoolean(p))

        // 场景 B：三指按下触发 blocked = true，期间窗口失焦，之后单指点击必须立即生效
        p.active = true
        val t1 = t0 + 100
        p.dispatchTouchEvent(touchEvent(t1, t1, MotionEvent.ACTION_DOWN, intArrayOf(1), floatArrayOf(200f), floatArrayOf(100f)))
        p.dispatchTouchEvent(
            touchEvent(
                t1, t1 + 15,
                MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                intArrayOf(1, 2), floatArrayOf(200f, 400f), floatArrayOf(100f, 100f),
            ),
        )
        p.dispatchTouchEvent(
            touchEvent(
                t1, t1 + 30,
                MotionEvent.ACTION_POINTER_DOWN or (2 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                intArrayOf(1, 2, 3), floatArrayOf(200f, 400f, 600f), floatArrayOf(100f, 100f, 100f),
            ),
        )
        assertTrue("三指按下进入屏蔽态", blockedField.getBoolean(p))
        p.onWindowFocusChanged(false)
        assertFalse("失焦必须解除屏蔽态", blockedField.getBoolean(p))
        assertEquals(0, activeFingers())

        // 场景 C：视图宽高临时为 0 时收到 ACTION_CANCEL，仍必须无条件清状态
        p.dispatchTouchEvent(touchEvent(t1 + 60, t1 + 60, MotionEvent.ACTION_DOWN, intArrayOf(7), floatArrayOf(300f), floatArrayOf(300f)))
        assertEquals(1, activeFingers())
        p.layout(0, 0, 0, 0)
        p.dispatchTouchEvent(touchEvent(t1 + 60, t1 + 75, MotionEvent.ACTION_CANCEL, intArrayOf(7), floatArrayOf(300f), floatArrayOf(300f)))
        assertEquals("宽高为 0 收到 CANCEL 仍须清零触点", 0, activeFingers())
        assertFalse(blockedField.getBoolean(p))

        // 场景 D：500 轮随机多指中断压力测试
        p.layout(0, 0, 1280, 720)
        var now = t1 + 200
        for (round in 0 until 500) {
            now += 20
            p.dispatchTouchEvent(touchEvent(now, now, MotionEvent.ACTION_DOWN, intArrayOf(round % 5), floatArrayOf(100f + round % 800), floatArrayOf(120f)))
            now += 15
            p.dispatchTouchEvent(touchEvent(now - 15, now, MotionEvent.ACTION_MOVE, intArrayOf(round % 5), floatArrayOf(150f + round % 800), floatArrayOf(240f)))
            when (round % 4) {
                0 -> p.dispatchTouchEvent(touchEvent(now - 15, now + 10, MotionEvent.ACTION_UP, intArrayOf(round % 5), floatArrayOf(150f), floatArrayOf(240f)))
                1 -> p.dispatchTouchEvent(touchEvent(now - 15, now + 10, MotionEvent.ACTION_CANCEL, intArrayOf(round % 5), floatArrayOf(150f), floatArrayOf(240f)))
                2 -> {
                    p.active = false
                    p.active = true
                }
                3 -> p.onWindowFocusChanged(false)
            }
            assertEquals("第 $round 轮结束后不应有残留触点", 0, activeFingers())
            assertFalse("第 $round 轮结束后不应残留屏蔽态", blockedField.getBoolean(p))
        }

        // 最后单指完整点击仍正常记录 1 指并抬起归 0
        now += 50
        p.dispatchTouchEvent(touchEvent(now, now, MotionEvent.ACTION_DOWN, intArrayOf(0), floatArrayOf(640f), floatArrayOf(360f)))
        assertEquals(1, activeFingers())
        p.dispatchTouchEvent(touchEvent(now, now + 20, MotionEvent.ACTION_UP, intArrayOf(0), floatArrayOf(640f), floatArrayOf(360f)))
        assertEquals(0, activeFingers())
    }

    /** 2) 隧道自动切换车灯昼夜：投屏中或传包中不重建整屏视图、不中断传包；退回应用时再应用新主题；切后台立刻停 8990 端口。 */
    @Test
    fun autoThemeSwitchDeferredDuringProjectionAndUploadAndOnStopClosesPort() {
        Prefs.init(RuntimeEnvironment.getApplication())
        Prefs[Prefs.APPEARANCE] = 0
        Car.night = false
        val controller = Robolectric.buildActivity(
            MainActivity::class.java,
            Intent(Intent.ACTION_MAIN).putExtra("demo", "ok"),
        ).setup()
        val a = controller.get()
        val main = shadowOf(Looper.getMainLooper())
        main.idle()

        val shellField = MainActivity::class.java.getDeclaredField("shell").apply { isAccessible = true }
        val dirtyField = MainActivity::class.java.getDeclaredField("themeDirty").apply { isAccessible = true }

        // 进入投屏后模拟进隧道自动切黑夜：shell 对象实例不应被重建，themeDirty 记为 true
        a.showProjection()
        val shellBefore = shellField.get(a)
        Car.night = true
        main.idle()
        assertTrue(Theme.c === Theme.night)
        assertTrue("投屏中应延迟重建 UI", dirtyField.getBoolean(a))
        assertTrue("投屏中不应重建 shell 引发掉帧", shellField.get(a) === shellBefore)

        // 退出投屏后自动应用待重绘主题
        a.hideProjection()
        main.idle()
        assertFalse("退回应用后应已应用延迟主题", dirtyField.getBoolean(a))
        assertTrue("退回应用后 shell 已重绘", shellField.get(a) !== shellBefore)

        // 打开手机传包弹窗后自动切回白天：8990 服务不得被重启/中断
        a.openOverlay(::uploadSheet)
        main.idle()
        assertTrue(UpdateUploadServer.running)
        val portBefore = UpdateUploadServer.port
        Car.night = false
        main.idle()
        assertTrue("传包中切换车灯不能停掉传包服务", UpdateUploadServer.running)
        assertEquals(portBefore, UpdateUploadServer.port)

        // 切离前台 (onStop) 必须立刻关闭 8990 传包端口
        controller.pause().stop()
        main.idle()
        assertFalse("切到后台必须立即停掉手机传包端口", UpdateUploadServer.running)
        val overlay = MainActivity::class.java.getDeclaredField("overlay").apply { isAccessible = true }
        assertTrue("回前台不能继续显示已失效的传包二维码", overlay.get(a) == null)
        controller.destroy()
    }

    /** 3) P0-1 回归：投屏连接状态下触发 Root 安装必须在主线程断开会话，绝不抛出 CalledFromWrongThreadException，且防重复点击。 */
    @Test
    fun installRootDisconnectsOnMainThreadSafelyAndPreventsDoubleInvoke() {
        val main = shadowOf(Looper.getMainLooper())
        val controller = Robolectric.buildActivity(
            MainActivity::class.java,
            Intent(Intent.ACTION_MAIN).putExtra("demo", "ok"),
        ).setup()
        val a = controller.get()
        main.idle()
        assertEquals(Session.CONNECTED, Session.state)

        val dir = UpdateDownloadCache.begin(a)
        val apk = File(dir, "update.apk").apply { writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04)) }
        Updater.acceptLocalApk(dir, VerifiedApk(apk, "0.2.21", 59, "a".repeat(64), null))
        assertEquals(UpdateStage.READY, Updater.stage)

        val runCount = AtomicInteger(0)
        val ranLatch = CountDownLatch(1)
        UpdateInstaller.rootRunner = {
            runCount.incrementAndGet()
            ranLatch.countDown()
            null
        }

        // 在活跃 MainActivity + CONNECTED 状态下调起 Root 安装（不重启）
        Updater.installRoot(a, rebootAfter = false)
        // 连点第二次必须被拦截
        Updater.installRoot(a, rebootAfter = false)
        main.idle()

        assertEquals("主线程同步断开 CarPlay 会话，避免后台线程动 UI 崩溃", Session.IDLE, Session.state)
        assertEquals(UpdateStage.INSTALLING, Updater.stage)
        assertTrue("后台线程正常派发 Root 安装命令", ranLatch.await(3, TimeUnit.SECONDS))
        assertEquals("防双击：只允许派发一次安装命令", 1, runCount.get())
        controller.pause().stop().destroy()
    }

    /** 4) 行车中安全互锁：车速 > 0 时禁止重启安装、延后后台自动检查，界面按钮置灰提示。 */
    @Test
    fun rebootInstallRechecksMotionAfterDisconnect() {
        val ctx = RuntimeEnvironment.getApplication()
        val dir = UpdateDownloadCache.begin(ctx)
        val apk = File(dir, "upload.apk").apply { writeBytes(byteArrayOf(1, 2)) }
        Updater.acceptLocalApk(dir, VerifiedApk(apk, "1", 99, "a".repeat(64), null))
        Session.begin("phone", 1000)
        val dispatched = AtomicBoolean(false)
        UpdateInstaller.rootRunner = { dispatched.set(true); null }
        setCarSpeed(0)
        val moving = Runnable { if (Session.state == Session.IDLE) setCarSpeed(10) }
        Session.listen(moving)
        try {
            Updater.installRoot(ctx, rebootAfter = true)
            val until = System.nanoTime() + 3_000_000_000L
            while (Updater.stage == UpdateStage.INSTALLING && !dispatched.get() && System.nanoTime() < until) {
                Thread.sleep(10)
                shadowOf(Looper.getMainLooper()).idle()
            }
            assertFalse("断连后车辆已移动，不能继续派发重启", dispatched.get())
            assertEquals(UpdateStage.READY, Updater.stage)
            assertTrue(apk.isFile)
            assertFalse(File(ctx.filesDir, "update/pending.apk").exists())
        } finally {
            Session.unlisten(moving)
        }
    }

    @Test
    fun movingVehicleBlocksRebootInstallAndDefersAutoCheck() {
        val main = shadowOf(Looper.getMainLooper())
        val controller = Robolectric.buildActivity(
            MainActivity::class.java,
            Intent(Intent.ACTION_MAIN).putExtra("demo", "ok"),
        ).setup()
        val a = controller.get()
        main.idle()

        val dir = UpdateDownloadCache.begin(a)
        val apk = File(dir, "update.apk").apply { writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04)) }
        Updater.acceptLocalApk(dir, VerifiedApk(apk, "0.2.21", 59, "a".repeat(64), null))

        // 行车中（60 km/h）试图触发重启安装 -> 必须被拒绝
        setCarSpeed(60)
        var rootCalled = false
        UpdateInstaller.rootRunner = { rootCalled = true; null }
        Updater.installRoot(a, rebootAfter = true)
        main.idle()
        assertFalse("行车中绝不允许派发重启安装", rootCalled)
        assertEquals(UpdateStage.READY, Updater.stage)
        assertTrue(Updater.message.contains("行车中禁止重启"))

        // 界面渲染：应出现「停车后可重启安装」提示
        a.openOverlay(::updateSheet)
        main.idle()
        val out = ArrayList<View>()
        a.window.decorView.findViewsWithText(out, "停车后可重启安装", View.FIND_VIEWS_WITH_TEXT)
        assertTrue("行车中更新弹窗必须显示停车后可重启安装", out.isNotEmpty())
        fun shows(label: String): Boolean {
            main.idle()
            out.clear()
            a.window.decorView.findViewsWithText(out, label, View.FIND_VIEWS_WITH_TEXT)
            return out.isNotEmpty()
        }
        setCarSpeed(-1)
        assertTrue(shows("等待车速信号"))
        assertFalse(shows("一键安装并重启"))
        setCarSpeed(0)
        assertTrue(shows("一键安装并重启"))
        assertFalse(shows("行车中禁止重启"))
        assertFalse(shows("无法确认车速"))
        setCarSpeed(60)
        assertTrue(shows("停车后可重启安装"))
        a.closeOverlay()
        assertNull(Car.onMotionChanged)

        // 行车中后台自动检查必须延后，不发 HTTPS 请求
        Updater.resetForTest()
        Prefs[Prefs.AUTO_UPDATE] = 1
        var netCalled = false
        Updater.connectionFactory = { _ -> { _ -> netCalled = true; throw IOException("should not run") } }
        Updater.maybeAutoCheck(a)
        main.idle()
        assertFalse("行车中不得发起后台自动检查网络请求", netCalled)

        controller.pause().stop().destroy()
    }

    @Test
    fun unknownSpeedBlocksRebootBeforeDisconnect() {
        val ctx = RuntimeEnvironment.getApplication()
        val dir = UpdateDownloadCache.begin(ctx)
        val apk = File(dir, "upload.apk").apply { writeBytes(byteArrayOf(1, 2)) }
        Updater.acceptLocalApk(dir, VerifiedApk(apk, "1", 99, "a".repeat(64), null))
        Session.begin("phone", 1000)
        setCarSpeed(-1)
        val dispatched = AtomicBoolean(false)
        UpdateInstaller.rootRunner = { dispatched.set(true); null }
        Updater.installRoot(ctx, rebootAfter = true)
        assertEquals(Session.CONNECTING, Session.state)
        assertEquals(UpdateStage.READY, Updater.stage)
        assertTrue(Updater.message.contains("无法确认车速"))
        assertTrue(apk.isFile)
        assertFalse(dispatched.get())
    }

    /** 5) P0-3 回归：切换通道后，旧下载线程绝不可把状态覆盖为 VERIFYING 或 READY，且缓存隔离不误删已就绪 APK。 */
    @Test
    fun staleDownloadCannotClobberStateAndFailedUploadKeepsReadyApk() {
        val ctx = RuntimeEnvironment.getApplication()
        val main = shadowOf(Looper.getMainLooper())

        // 验证 UpdateDownloadCache 隔离：已有 retained 包时，新 begin() 失败删除不得破坏旧包
        val readyDir = UpdateDownloadCache.begin(ctx)
        val readyApk = File(readyDir, "ready.apk").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        UpdateDownloadCache.retain(readyDir)
        val badUploadDir = UpdateDownloadCache.begin(ctx)
        File(badUploadDir, "bad.apk").writeBytes(byteArrayOf(9, 9))
        UpdateDownloadCache.release(badUploadDir, delete = true)
        assertFalse("失败的上传临时目录应被删除", badUploadDir.exists())
        assertTrue("已就绪的 READY 更新包绝不能被后续失败的上传误删", readyApk.isFile && readyApk.length() == 4L)
        UpdateDownloadCache.release(readyDir, delete = true)

        // 验证静态 GitHub latest.json 预设正确路由到自定义清单而非 API
        val staticEp = UpdateClient.resolveEndpoint(
            "https://github.com/towersip/camryplay/releases/latest/download/latest.json",
            UpdateChannel.STABLE,
            "id1",
        )
        assertEquals("https://github.com/towersip/camryplay/releases/latest/download/latest.json", staticEp.url)
        assertEquals("自定义清单", staticEp.label)

        // 验证超 64 MB 的异常下载响应被立即拦截
        val srv = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val t = Thread {
            while (!srv.isClosed) {
                try {
                    srv.accept().use { s ->
                        val req = ByteArray(1024)
                        s.getInputStream().read(req)
                        val out = s.getOutputStream()
                        out.write("HTTP/1.1 200 OK\r\nContent-Length: 70000000\r\nConnection: close\r\n\r\n".toByteArray())
                        out.flush()
                    }
                } catch (_: Exception) {
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            val dest = File(ctx.cacheDir, "too-big.apk")
            var threw = false
            try {
                UpdateClient.download("http://127.0.0.1:${srv.localPort}/huge.apk", dest) { _, _ -> }
            } catch (e: IOException) {
                threw = e.message?.contains("64 MB") == true
            }
            assertTrue("超过 64 MB 的异常下载必须拒绝", threw)
            assertFalse("失败后不得遗留损坏文件", dest.exists())
        } finally {
            srv.close()
            t.interrupt()
        }

        // 验证切换通道后，已启动的旧下载线程结束时无法把状态篡改成 VERIFYING/FAILED
        val relField = Updater::class.java.getDeclaredField("release").apply { isAccessible = true }
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)
        val original = UpdateStore.channel(ctx)
        val other = if (original == UpdateChannel.BETA) UpdateChannel.STABLE else UpdateChannel.BETA
        val srv2 = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val t2 = Thread {
            try {
                srv2.accept().use { s ->
                    s.getInputStream().read(ByteArray(512))
                    started.countDown()
                    gate.await(3, TimeUnit.SECONDS)
                    val out = s.getOutputStream()
                    out.write("HTTP/1.1 200 OK\r\nContent-Length: 4\r\nConnection: close\r\n\r\n1234".toByteArray())
                    out.flush()
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }
        try {
            relField.set(
                Updater,
                UpdateRelease("0.9.9", 99, "a.apk", "http://127.0.0.1:${srv2.localPort}/a.apk", size = 4),
            )
            Updater.download(ctx)
            assertTrue(started.await(3, TimeUnit.SECONDS))
            Updater.switchChannel(ctx, other)
            assertEquals(UpdateStage.IDLE, Updater.stage)
            gate.countDown()
            Thread.sleep(150)
            main.idle()
            assertEquals("过期下载线程绝不能把状态篡改成 VERIFYING/FAILED", UpdateStage.IDLE, Updater.stage)
        } finally {
            srv2.close()
            t2.interrupt()
            Updater.switchChannel(ctx, original)
        }
    }

    /** 6) 签名校验失败即拒绝（Fail-Closed）：若无法读取当前应用签名，绝不允许跳过签名校验。 */
    @Test
    fun verifyApkFailsClosedWhenCurrentSignaturesMissing() {
        val ctx = RuntimeEnvironment.getApplication()
        val dir = UpdateDownloadCache.begin(ctx)
        val apk = File(dir, "fake.apk").apply { writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04)) }
        @Suppress("DEPRECATION")
        val pm = shadowOf(ctx.packageManager)
        val archiveInfo = PackageInfo().apply {
            packageName = ctx.packageName
            versionName = "0.2.21"
            versionCode = 59
        }
        pm.setPackageArchiveInfo(apk.absolutePath, archiveInfo)

        var err: String? = null
        try {
            UpdateInstaller.verifyApk(ctx, apk)
        } catch (e: IOException) {
            err = e.message
        }
        assertNotNull("当前签名缺失时必须 Fail-Closed 抛出异常", err)
        assertTrue("报错信息应指明签名问题: $err", err!!.contains("签名"))
        UpdateDownloadCache.release(dir, delete = true)
    }

    /** 7) 音频边界、卡死脱困与 10,000 包抖动压测：不越界、不死锁、通话延迟稳态可控。 */
    @Test
    fun audioBoundsFeedStallRecoveryAndPlayoutStress() {
        // 越界槽位完全安全，不抛 ArrayIndexOutOfBoundsException
        val dummy = ByteArray(64)
        Audio.data(-1, dummy, 0, 64)
        Audio.data(8, dummy, 0, 64)
        Audio.data(999, dummy, 0, 64)
        assertEquals(-1L, Audio.sampleTime(-1, 0L))
        assertEquals(-1L, Audio.sampleTime(0, 0L))
        assertEquals(-1L, Audio.sampleTime(8, 0L))
        Audio.close(-1)
        Audio.close(99)
        Audio.end()
        assertFalse(Audio.inCall)

        // Feed 卡死脱困：AudioTrack 连续返回 0 超过 STALL (200ms) 后自动丢包脱困，不死锁，恢复后立刻续播
        var wroteFrames = 0
        var naps = 0
        val feed = Audio.Feed({ wroteFrames += it }, { naps++ })
        val okStall = feed.push(1024, 4) { 0 }
        assertFalse("持续阻塞应超时返回 false 脱困", okStall)
        assertTrue("达到 STALL 后立刻退出不再死等", naps <= 45)
        val okResume = feed.push(1024, 4) { off -> 1024 - off }
        assertTrue("底层恢复后必须立即恢复播放", okResume)
        assertEquals(256, wroteFrames)

        // Playout 10,000 包（无线语音 16kHz + 音乐 48kHz）剧烈抖动/突发/欠载压测
        for ((rate, realtime) in listOf(16000 to true, 48000 to false)) {
            val target = if (realtime) rate * 30 / 1000 else rate * 100 / 1000
            val p = Playout(rate, target = target, realtime = realtime)
            var head = 0L
            var underruns = 0
            val step = if (realtime) 320 else 1024
            for (i in 0 until 10_000) {
                // 模拟无线突发涌入、偶发欠载、以及 head 滞后
                if (i % 400 == 0 && i > 0) {
                    underruns++
                    head = p.written
                } else if (i % 50 !in 0..5) {
                    head = (head + step).coerceAtMost(p.written)
                }
                if (p.shouldDrop(head)) continue
                val pad = p.before(head, underruns)
                assertTrue("补静音帧数不能为负", pad >= 0)
                if (pad > 0) p.wrote(pad)
                p.wrote(step)
                assertTrue("调整后采样率必须在合法区间: ${p.speed}", p.speed in (rate * 95 / 100)..(rate * 105 / 100))
            }
            assertTrue("10,000 包压测后应持续写入", p.written > 0)
            if (realtime) assertTrue("实时语音突发积压应触发主动丢弃控延迟", p.trimmed > 0)
        }
    }

    /** 8) AirPlay Replies 1 MB 防 OOM 拦截 + Outbox 满载与非阻塞关闭压测。 */
    @Test
    fun airPlayRepliesPreventsOomAndOutboxHandlesSaturation() {
        val repliesCls = Class.forName("com.camry.play.carplay.Replies")
        val ctor = repliesCls.getDeclaredConstructor().apply { isAccessible = true }
        val add = repliesCls.getDeclaredMethod("add", ByteArray::class.java, Int::class.javaPrimitiveType).apply { isAccessible = true }
        val next = repliesCls.getDeclaredMethod("next").apply { isAccessible = true }

        // 攻击/畸形流 1：无 \r\n\r\n 持续灌入 > 1 MB 头部 -> 必须抛 IOException 而非 OOM
        val r1 = ctor.newInstance()
        val chunk = ByteArray(65536) { 'A'.code.toByte() }
        var oomBlocked = false
        try {
            repeat(20) { add.invoke(r1, chunk, chunk.size) }
        } catch (e: java.lang.reflect.InvocationTargetException) {
            oomBlocked = e.targetException is IOException
        }
        assertTrue("超过 1 MB 未终止的 RTSP 响应头必须拒绝防止 OOM", oomBlocked)

        // 攻击/畸形流 2：伪造 Content-Length: 50000000 -> 必须抛 IOException
        val r2 = ctor.newInstance()
        val huge = "RTSP/1.0 200 OK\r\nContent-Length: 50000000\r\n\r\n".toByteArray()
        add.invoke(r2, huge, huge.size)
        var hugeBlocked = false
        try {
            next.invoke(r2)
        } catch (e: java.lang.reflect.InvocationTargetException) {
            hugeBlocked = e.targetException is IOException
        }
        assertTrue("超大 Content-Length 响应体必须拒绝防止 OOM", hugeBlocked)

        // Outbox 满载 + 多线程并发关闭：绝不阻塞、绝不死锁
        val box = Outbox(16)
        repeat(100) { box.command(byteArrayOf(it.toByte())) }
        repeat(1000) { box.touch(ByteArray(12) { idx -> ((it + idx) and 0xff).toByte() }) }
        val woken = CountDownLatch(1)
        val consumer = Thread {
            val report = ByteArray(12)
            while (box.take(report) != null) { /* drain */ }
            woken.countDown()
        }.apply { isDaemon = true; start() }
        Thread.sleep(30)
        box.close()
        assertTrue("Outbox.close() 必须立刻唤醒阻塞中的消费线程", woken.await(2, TimeUnit.SECONDS))
        consumer.join(1000)
    }

    /** 9) 监听器重入注销安全、陀螺仪 NaN/Infinity 投毒防护、HudGate 负时间跳变、分段控件禁用与时间轴零除防护。 */
    @Test
    fun listenersReentrantSafetyAndSensorGuardsAndUiEdgeCases() {
        // Prefs / Session 监听器在回调中移除自己 + 重复注册去重：绝不抛 IndexOutOfBoundsException
        Prefs.init(RuntimeEnvironment.getApplication())
        var prefCalls = 0
        lateinit var selfRemovingPref: (Pref) -> Unit
        selfRemovingPref = {
            prefCalls++
            Prefs.unlisten(selfRemovingPref)
        }
        Prefs.listen(selfRemovingPref)
        Prefs.listen(selfRemovingPref) // 去重
        Prefs[Prefs.WHEEL] = if (Prefs.on(Prefs.WHEEL)) 0 else 1
        assertEquals("重复注册应只回调一次且重入移除不崩", 1, prefCalls)

        var sessCalls = 0
        lateinit var selfRemovingSession: Runnable
        selfRemovingSession = Runnable {
            sessCalls++
            Session.unlisten(selfRemovingSession)
        }
        Session.listen(selfRemovingSession)
        Session.listen(selfRemovingSession)
        Session.begin("iPhone", 0)
        assertEquals(1, sessCalls)
        Session.end()

        // Heading 防 NaN / Infinity 投毒
        val heading = Heading()
        val loc = Location("gps").apply {
            bearing = 90f
            speed = 15f
        }
        heading.fix(loc, 50)
        assertTrue(heading.dir.isFinite() && heading.dir in 0f..360f)
        assertFalse("NaN 角速度必须被拦截", heading.gyro(Float.NaN, 100, 50))
        assertFalse("正无穷角速度必须被拦截", heading.gyro(Float.POSITIVE_INFINITY, 100, 50))
        assertFalse("负无穷角速度必须被拦截", heading.gyro(Float.NEGATIVE_INFINITY, 100, 50))
        assertTrue("异常陀螺仪输入后航向仍必须保持有限值", heading.dir.isFinite())

        // HudGate 负时间间隔防护（时间回跳）
        val gate = HudGate()
        gate.pace(80, 10_000L)
        gate.pace(60, 5_000L) // 负 dt
        val avg = HudGate::class.java.getDeclaredField("average").apply { isAccessible = true }.getFloat(gate)
        assertTrue("负 dt 不得污染平均车速: $avg", avg.isFinite() && avg > 0f)

        // Segmented 禁用时点击子项不得触发回调
        val ctx = RuntimeEnvironment.getApplication()
        var picked = -1
        val seg = Segmented(ctx, arrayOf("正式", "测试", "内测"), 0) { picked = it }
        seg.isEnabled = false
        seg.getChildAt(2).performClick()
        assertEquals("禁用态 Segmented 不得响应子项点击", -1, picked)
        seg.isEnabled = true
        seg.getChildAt(2).performClick()
        assertEquals(2, picked)

        // Timeline 在 prev 全为 0 且处于 CONNECTING 时绘制不得除零产出 NaN
        Session.end()
        Session.prev.fill(0)
        Session.begin("iPhone", 0)
        val tlCtrl = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a = tlCtrl.get()
        val tl = Timeline(a)
        Timeline::class.java.getDeclaredMethod("update").apply { isAccessible = true }.invoke(tl)
        val exp = Timeline::class.java.getDeclaredField("expected").apply { isAccessible = true }.getInt(tl)
        assertTrue("expected 必须 >= 1 防除零 NaN", exp >= 1)
        tl.layout(0, 0, 912, 120)
        tl.draw(Canvas(Bitmap.createBitmap(912, 120, Bitmap.Config.ARGB_8888)))
        tlCtrl.pause().stop().destroy()
        Session.end()
    }

    /** 7) 界面缩放大小（小 / 中 / 大）联动本应用界面即时重绘，且投屏中修改延迟至退回应用再重绘防掉帧。 */
    @Test
    fun uiSizeScalesAppUiAndDefersRebuildDuringProjection() {
        Prefs.init(RuntimeEnvironment.getApplication())
        Prefs[Prefs.UI_SIZE] = 2
        val controller = Robolectric.buildActivity(
            MainActivity::class.java,
            Intent(Intent.ACTION_MAIN).putExtra("demo", "ok").putExtra("page", 2),
        ).setup()
        val a = controller.get()
        val main = shadowOf(Looper.getMainLooper())
        main.idle()

        val shellField = MainActivity::class.java.getDeclaredField("shell").apply { isAccessible = true }
        val dirtyField = MainActivity::class.java.getDeclaredField("themeDirty").apply { isAccessible = true }
        val titleField = MainActivity::class.java.getDeclaredField("title").apply { isAccessible = true }
        try {
            val midShell = shellField.get(a)
            val midSize = (titleField.get(a) as TextView).textSize

            // 在应用内切到「大」：立即重绘并放大字号
            Prefs[Prefs.UI_SIZE] = 3
            main.idle()
            val largeShell = shellField.get(a)
            val largeSize = (titleField.get(a) as TextView).textSize
            assertTrue("切到大号应立即重建界面", largeShell !== midShell)
            assertTrue("大号字号 ($largeSize) 必须大于中号 ($midSize)", largeSize > midSize)

            // 切到「小」：立即缩小字号
            Prefs[Prefs.UI_SIZE] = 1
            main.idle()
            val smallSize = (titleField.get(a) as TextView).textSize
            assertTrue("小号字号 ($smallSize) 必须小于中号 ($midSize)", smallSize < midSize)

            // 投屏中（例如通过快捷面板）修改界面大小：不应立即重建 shell，退回应用后生效
            a.showProjection()
            val projShell = shellField.get(a)
            Prefs[Prefs.UI_SIZE] = 3
            main.idle()
            assertTrue("投屏中修改界面大小应延迟重建", dirtyField.getBoolean(a))
            assertTrue("投屏中不应重建 shell", shellField.get(a) === projShell)

            a.hideProjection()
            main.idle()
            assertFalse("退回应用后应清除挂起标记", dirtyField.getBoolean(a))
            assertTrue("退回应用后应按新尺寸重绘", shellField.get(a) !== projShell)
            assertEquals(largeSize, (titleField.get(a) as TextView).textSize, 0.01f)
        } finally {
            Prefs[Prefs.UI_SIZE] = 2
            controller.pause().stop().destroy()
            Session.end()
        }
    }

    /** 10) 后台连上 CarPlay 后回前台自动切入投屏；切投屏时即使有挂起主题也不触发多余整屏重建。 */
    @Test
    fun backgroundConnectedCarPlayAutoShowsOnResumeAndShowProjectionSkipsRebuild() {
        Prefs.init(RuntimeEnvironment.getApplication())
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a = controller.get()
        val main = shadowOf(Looper.getMainLooper())
        main.idle()

        val projField = MainActivity::class.java.getDeclaredField("projection").apply { isAccessible = true }
        val shellField = MainActivity::class.java.getDeclaredField("shell").apply { isAccessible = true }
        val dirtyField = MainActivity::class.java.getDeclaredField("themeDirty").apply { isAccessible = true }
        fun projActive(): Boolean = (projField.get(a) as Projection).active

        // 应用退到后台（例如开机被安全警告或原厂桌面盖住），期间 CarPlay 连上
        controller.pause()
        assertFalse(Video.front)
        Session.begin("iPhone 16 Pro", 0)
        for (i in 1..Session.STAGES) Session.stageDone(i * 300L)
        main.idle()
        assertFalse("在后台时暂不切投屏", projActive())

        // 回到前台：必须自动切入投屏，不再卡在首页
        controller.resume()
        main.idle()
        assertTrue("后台连上后回到前台应自动进入投屏画面", projActive())

        // 用户主动离开投屏后切后台再回来，保持用户停留在应用界面
        a.hideProjection()
        controller.pause()
        controller.resume()
        main.idle()
        assertFalse("用户主动离开投屏后不应强行拉回", projActive())

        // 若有挂起的 themeDirty 且存在弹窗，进入投屏时 closeOverlay() 不得触发多余的 shell 重建
        a.openOverlay(::updateSheet)
        dirtyField.setBoolean(a, true)
        val shellBefore = shellField.get(a)
        a.showProjection()
        main.idle()
        assertTrue(projActive())
        assertTrue("切投屏时不应重建即将隐藏的 shell", shellField.get(a) === shellBefore)
        assertTrue("挂起的 themeDirty 应留到退出投屏再应用", dirtyField.getBoolean(a))

        controller.pause().stop().destroy()
        Session.end()
    }

    /** 11) 首页与默认顶栏复用缓存、离线壁纸/英雄卡渲染缓存与主题切换失效验证。 */
    @Test
    fun homeTabAndCanvasCachesReuseAcrossSwitchesAndInvalidateOnThemeChange() {
        Prefs.init(RuntimeEnvironment.getApplication())
        Prefs[Prefs.APPEARANCE] = 2
        Prefs[Prefs.FPS] = 0
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val a = controller.get()
        val main = shadowOf(Looper.getMainLooper())
        main.idle()

        val homeField = MainActivity::class.java.getDeclaredField("cachedHomeBody").apply { isAccessible = true }
        val actionsField = MainActivity::class.java.getDeclaredField("cachedDefaultActions").apply { isAccessible = true }

        val homeFirst = homeField.get(a)
        assertTrue("首屏应缓存首页视图", homeFirst != null)

        // 切换到导航页、媒体页：默认右上角操作栏只构建一次并复用
        a.show(3)
        main.idle()
        val actionsFirst = actionsField.get(a)
        assertTrue("二级页应缓存默认顶栏控件", actionsFirst != null)

        a.show(4)
        main.idle()
        assertTrue("连续切换二级页应复用同一套默认顶栏", actionsField.get(a) === actionsFirst)

        // 在后台修改设置后切回首页：首页实例复用，不销毁重建
        Prefs[Prefs.FPS] = 1
        a.show(0)
        main.idle()
        assertTrue("切回首页应直接复用 cachedHomeBody", homeField.get(a) === homeFirst)

        // 切换昼夜外观：重建整屏后旧缓存必须失效并重新生成
        Prefs[Prefs.APPEARANCE] = 1
        main.idle()
        assertTrue("切换主题后应生成新的首页视图", homeField.get(a) !== homeFirst)
        assertTrue("切换主题后旧顶栏缓存应清空", actionsField.get(a) == null)

        // 离线缓存画布视图（壁纸、英雄车头、徽标、昼夜图标、仪表预览、Dock 顶栏）在白天/黑夜重复绘制无异常且缓存复用
        val wp = com.camry.play.ui.CarPlayWallpaperView(a)
        val hero = com.camry.play.ui.HeroCarView(a)
        val badge = com.camry.play.ui.SquircleBadge(a, com.camry.play.ui.SquircleBadge.CARPLAY_OK)
        val look = com.camry.play.ui.LookModeIcon(a)
        val cluster = com.camry.play.ui.ClusterPreviewView(a)
        val dockHead = com.camry.play.ui.DockHeaderView(a)

        val bmp = android.graphics.Bitmap.createBitmap(400, 240, android.graphics.Bitmap.Config.ARGB_8888)
        val cv = android.graphics.Canvas(bmp)
        wp.layout(0, 0, 400, 240)
        hero.layout(0, 0, 320, 200)
        badge.layout(0, 0, 64, 64)
        look.layout(0, 0, 24, 24)
        cluster.layout(0, 0, 400, 180)
        val heroCache = hero.javaClass.getDeclaredField("cache").apply { isAccessible = true }
        for (night in booleanArrayOf(false, true)) {
            Theme.c = if (night) Theme.night else Theme.day
            wp.draw(cv)
            wp.draw(cv)
            val previous = heroCache.get(hero)
            hero.draw(cv)
            val rendered = heroCache.get(hero)
            assertNotNull("车头图绘制后应持有位图", rendered)
            assertTrue("切换主题时应替换旧位图", rendered !== previous)
            hero.draw(cv)
            assertTrue("相同主题重复绘制应复用位图", heroCache.get(hero) === rendered)
            badge.draw(cv)
            badge.draw(cv)
            look.draw(cv)
            look.draw(cv)
            cluster.draw(cv)
            dockHead.refresh()
            dockHead.refresh()
        }
        bmp.recycle()

        Prefs[Prefs.FPS] = 0
        controller.pause().stop().destroy()
        Session.end()
    }
}
