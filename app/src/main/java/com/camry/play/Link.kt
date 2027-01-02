package com.camry.play

import android.content.Context

/** 一台配对过的手机。[near] 是它现在蓝牙连着车机。 */
class Phone(val name: String, val address: String, val lastUsed: Long, val near: Boolean = false)

/**
 * 连接的发起、取消和断开。只在主线程调用。
 */
object Link {
    /** 配对过的手机，最近用的在前。 */
    val phones = ArrayList<Phone>()

    /** 投屏时报给手机的车名。不是蓝牙名，蓝牙名是原厂的。 */
    const val CAR_NAME = "Toyota Camry"

    fun connect(context: Context, p: Phone) {
        Logs.core("连接 ${p.name}")
        val cable = cabled(p)
        if (cable && Wired.active && Session.state == Session.CONNECTING) return      // 正用线连着它
        // 别的手机正用线或无线投屏中：先停下当前会话且不再把旧手机蓝牙连回来，免得和新手机抢蓝牙和 Wi-Fi
        if (Wired.active && !cable || Cast.active || Session.state == Session.CONNECTED) stop(rejoin = false)
        if (cable && Wired.retry(context.applicationContext)) return
        Bluetooth.connect(p.address)
    }

    /** 插着线的话，线那头是不是这台。USB 上看不出是谁，当成最近投过的那台 iPhone；只配对过一台就是它。 */
    private fun cabled(p: Phone) = p.address == Prefs.lastPhone || phones.size == 1

    /** 用户点了连接或重试：iPhone 插着就走有线，没插走无线。 */
    fun retry(context: Context) {
        if (Wired.retry(context.applicationContext)) return
        Logs.core("重试连接")
        if (Session.state != Session.CONNECTED && Cast.active) Cast.disconnect("切换手机")
        Bluetooth.connect("")
    }

    fun cancel() {
        Logs.core("取消连接")
        stop(rejoin = true)
    }

    fun disconnect() {
        Logs.core("手动断开连接")
        stop(rejoin = true)
    }

    private fun stop(rejoin: Boolean) {
        Wired.stop()
        Bluetooth.release()
        quiet(if (rejoin) "手动断开连接" else "切换手机")
    }

    /** 手机答应走有线了：无线停下。 */
    fun yieldToWired() {
        Bluetooth.release()
        quiet("换成有线")
    }

    private fun quiet(why: String) {
        Cast.disconnect(why)
        Session.end()
    }

    fun forget(p: Phone) {
        phones.remove(p)
        Logs.core("移除手机 ${p.name}")
    }
}
