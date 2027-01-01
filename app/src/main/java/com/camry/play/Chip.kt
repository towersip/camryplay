package com.camry.play

import android.content.Context
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import com.camry.play.carplay.I2c
import com.camry.play.carplay.Identity
import com.camry.play.carplay.Mfi
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 车机自带的苹果鉴权芯片。整个 app 共用这一个。
 *
 * 芯片的节点只有 system 和原厂的手机互联组能开。做法是经 root 通道把权限放开、马上打开、马上改回去：
 * 打开以后手里的句柄不再看节点的权限，所以放开的时间只有几十毫秒，退出时没有东西要还原。
 * 放开之前先在 [Undo] 里记一笔：这几十毫秒里被杀掉的话，下次启动先改回去。
 *
 * 芯片焊在主板上，I2C 地址、协议版本与只读证书终身不变：首次读出后缓存到本地，
 * 下次冷启动可直接秒回证书并优先探测正确地址，省去开机 I2C 8 页读取与重试延迟。
 * 都在后台线程调（要等 root 通道，芯片也慢）。
 */
internal object Chip {
    val mfi = Mfi(I2c)
    private const val ALLOW = "chmod 666 /dev/i2c-1"
    private const val CACHE_PREF = "mfi_cache"
    private lateinit var app: Context
    private val startGate = CountDownLatch(1)

    /**
     * app 启动时在主线程调一次。不等投屏准备好，自己先热起来：刚上电时要 1 秒，插着 iPhone 的话鉴权会来得比它早，
     * 要等它（2026-12-27 实车，晚了 0.6 秒）。
     * 命中本地证书缓存后（0xAA00 已可 0ms 应答），可短暂错峰 [deferIfCachedMs]，避开开机首秒 Root 通道拥堵；
     * 一旦首帧画完或开始连接，通过 [wake] 立即唤醒。
     */
    fun start(context: Context, deferIfCachedMs: Long = 0L) {
        app = context.applicationContext
        Thread({ warm(deferIfCachedMs) }, "chip").apply { isDaemon = true }.start()
    }

    /** 提前唤醒正在错峰等待的芯片探测（首页首帧画完或连接开始时调用）。 */
    fun wake() {
        startGate.countDown()
    }

    private fun loadCache(): Boolean {
        val sp = app.getSharedPreferences(CACHE_PREF, Context.MODE_PRIVATE)
        val addr = sp.getInt("addr", 0)
        val proto = sp.getInt("proto", 0)
        val hex = sp.getString("cert", null) ?: return false
        val bytes = Identity.unhex(hex) ?: return false
        if (addr !in 0x10..0x11 || proto !in 2..3 || bytes.isEmpty()) return false
        mfi.seed(addr, proto, bytes)
        return true
    }

    private fun saveCache(cert: ByteArray) {
        val sp = app.getSharedPreferences(CACHE_PREF, Context.MODE_PRIVATE)
        val hex = Identity.hex(cert)
        if (sp.getInt("addr", 0) == mfi.address && sp.getInt("proto", 0) == mfi.protocol && sp.getString("cert", null) == hex) return
        sp.edit().putInt("addr", mfi.address).putInt("proto", mfi.protocol).putString("cert", hex).apply()
    }

    /** 打开节点，把证书先读出来留着，连接的时候就不用等。 */
    private fun warm(deferIfCachedMs: Long) {
        try {
            val cached = loadCache()
            // 上次异常退出留下的节点权限要立即还原，不能跟着缓存命中一起延后。
            if (cached && deferIfCachedMs > 0L && !Wired.busy && Undo.of(app).noted(Undo.I2C) < 0) {
                try {
                    startGate.await(deferIfCachedMs, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    // 提前结束等待，继续探测。
                }
            }
            val t = SystemClock.uptimeMillis()
            val cert: ByteArray?
            val problem = open() ?: if (!mfi.probe()) "芯片没有应答" else {
                cert = mfi.certificate()
                if (cert == null) "读不出证书" else {
                    saveCache(cert)
                    null
                }
            }
            if (problem != null) Logs.warn("鉴权芯片用不了：$problem")
            else Logs.core("鉴权芯片就绪：地址 0x${Integer.toHexString(mfi.address)}，协议 ${mfi.protocol}，" +
                "证书 ${mfi.certificate()?.size} 字节${if (cached) "（命中缓存）" else ""}，用了 ${SystemClock.uptimeMillis() - t} 毫秒")
        } catch (e: Throwable) {
            Logs.warn("鉴权芯片初始化异常：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** 调试页用：从打开节点到签出一个名，整条路走一遍（强制从芯片重读证书并刷新缓存）。 */
    fun check(): String {
        open()?.let { return "-$it" }
        mfi.clearCache()
        if (!mfi.probe()) return "-芯片没有应答"
        val cert = mfi.certificate() ?: return "-读不出证书"
        saveCache(cert)
        val t = SystemClock.uptimeMillis()
        val signature = mfi.sign(ByteArray(if (mfi.protocol >= 3) 32 else 20)) ?: return "-签不出名，错误码 ${mfi.error()}"
        Logs.core("鉴权芯片试签：签名 ${signature.size} 字节，用了 ${SystemClock.uptimeMillis() - t} 毫秒")
        return "+芯片在线，协议 ${mfi.protocol}"
    }

    /** 打开节点。null 是打开了，否则是原因。 */
    @Synchronized
    private fun open(): String? = open(Undo.of(app), ::mode, Root::run) { I2c.open() }

    /**
     * 打开节点的步骤，顺序不能乱：先把上次没改回去的改回去；自己打得开就不动权限；
     * 打不开才记一笔、放开、打开，然后不管成没成功都改回去。
     */
    fun open(undo: Undo, mode: () -> Int, root: (String) -> String?, open: () -> Boolean): String? {
        settle(undo, root)
        if (open()) return null
        val old = mode()
        if (old < 0) return "找不到鉴权芯片节点"
        if (!undo.note(Undo.I2C, old)) return "记不下节点原来的权限"
        val problem = root(ALLOW)
        val opened = problem == null && open()
        settle(undo, root)
        return if (opened) null else if (problem != null) "放不开节点权限：$problem" else "节点打不开"
    }

    /** 把记着的节点权限改回去。改不回去的留着记录，下次再改。 */
    private fun settle(undo: Undo, root: (String) -> String?) {
        for (step in undo.pending()) {
            val problem = root(step.command)
            if (problem == null) undo.done(step.what) else Logs.warn("鉴权芯片节点的权限没改回去：$problem")
        }
    }

    /** 节点现在的权限，没有这个节点是 -1。 */
    private fun mode(): Int = try {
        Os.stat(I2c.PATH).st_mode and 511
    } catch (e: ErrnoException) {
        -1
    }
}
