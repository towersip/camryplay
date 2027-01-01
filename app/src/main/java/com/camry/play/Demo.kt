package com.camry.play

import android.content.Intent
import android.os.SystemClock
import com.camry.play.ui.exportSheet
import com.camry.play.ui.phonesSheet
import com.camry.play.ui.quickSheet
import com.camry.play.ui.updateSheet

/**
 * 只在调试版里用：没有车机和手机时，用启动参数摆出各种状态看界面。正式版里这段代码会被裁掉。
 * 例：am start -n <包名>/com.camry.play.MainActivity --es demo ok --ei page 7 --es sheet export
 */
object Demo {
    private const val PHONE = "iPhone 15 Pro"

    fun handle(a: MainActivity, i: Intent) {
        val now = SystemClock.uptimeMillis()
        i.getStringExtra("wired")?.let {
            when (it) {
                // 和原厂的「ADB On USB」开关跑的是同一个脚本：off 是接手机的用法，on 是 adb
                "off", "on" -> Thread({
                    val problem = if (it == "on") Wired.adb() else Root.run("sh /system/bin/role_to_dio.sh")
                    Logs.core("USB 口切到${if (it == "on") " adb" else "接手机"}：${problem ?: "成功"}")
                }, "usb").start()
                // 撤掉下面那个等拔线的。空跑时口子会断一下，它会当成拔了线，把口子切成供电
                "unready" -> Thread({ Root.run("pkill -f '[w]hile grep -q configured'") }, "usb").start()
                // 等电脑线拔掉，再把口子切成平时接手机的用法，省得断电重启
                "ready" -> Thread({ Root.run("( while grep -q configured /sys/class/udc/ci_hdrc.0/state; do sleep 1; done; sleep 2; sh /system/bin/role_to_dio.sh ) > /dev/null 2>&1 &") }, "usb").start()
                "host" -> Thread({ Logs.core("试还原：${Wired.tryHost() ?: "开始"}") }, "usb").start()
                else -> Wired.start(a, it)
            }
        }
        if (i.hasExtra("night")) {
            Prefs[Prefs.APPEARANCE] = 0
            Car.night = i.getIntExtra("night", 0) != 0
        }
        com.camry.play.ui.ArtCache.syncRender = i.hasExtra("demo")
        when (i.getStringExtra("demo")) {
            "idle" -> {
                Session.end()
                intArrayOf(580, 180, 1740, 910).copyInto(Session.prev)
            }
            "run" -> {
                Session.end()
                intArrayOf(610, 180, 1570, 910).copyInto(Session.prev)
                Session.begin(PHONE, now - 1420)
                Session.stageDone(now - 780)
                Session.stageDone(now - 600)
            }
            "fail" -> {
                Session.end()
                intArrayOf(610, 180, 1570, 910).copyInto(Session.prev)
                Session.begin(PHONE, now - 15820)
                Session.stageDone(now - 15180)
                Session.stageDone(now - 15000)
                Session.fail("手机没有加入车机热点", "检查手机 Wi-Fi 是否打开，然后重试", now)
            }
            "ok" -> {
                Session.end()
                intArrayOf(580, 180, 1740, 910).copyInto(Session.prev)
                Session.begin(PHONE, now)
                Session.stageDone(now + 610)
                Session.stageDone(now + 790)
                Session.stageDone(now + 2360)
                Session.stageDone(now + 3270)
                if (Link.phones.isEmpty()) {
                    Link.phones.add(Phone(PHONE, "00:00:00:00:00:01", System.currentTimeMillis()))
                    Link.phones.add(Phone("iPhone 13", "00:00:00:00:00:02", System.currentTimeMillis() - 3 * 86400000L))
                }
            }
        }
        if (i.getStringExtra("demo")?.startsWith("usb") == true) {
            Session.end()
            Session.begin(PHONE, now - 1130, true)
            intArrayOf(1820, 650, 490, 1240).copyInto(Session.prev)
            when (i.getStringExtra("demo")) {
                "usb-idle" -> Session.end()
                "usb-run" -> Session.advise("正在切换 USB，先不要拔线")
                "usb-fail" -> Session.fail("手机没认出车机", "点重试，或把线拔下重新插一次", now + 6870)
                "usb-ok" -> {
                    Session.stageDone(now + 690)
                    Session.stageDone(now + 1340)
                    Session.stageDone(now + 1830)
                    Session.stageDone(now + 3070)
                }
            }
        }
        if (i.hasExtra("logs")) {
            Logs.core("发现 iPhone 15 Pro，开始蓝牙握手")
            Logs.core("蓝牙 iAP2 链路建立 · 0.61 秒")
            Logs.core("鉴权通过 · 0.18 秒")
            Logs.core("手机加入热点 192.168.50.2 · 1.57 秒")
            Logs.core("首帧画面 1280×720 60 帧 · 0.91 秒")
            Logs.ok("连接完成，从发现手机到出画面 3.27 秒")
            Logs.core("HUD 显示：左转 350 米 中山北路（车速 62，提前 300 米）")
            Logs.core("方向盘按了下一首，已发给手机")
            Logs.warn("取不到车速，HUD 改按默认 60 km/h 计算")
            for (k in 0 until 40) Logs.v { "iAP2 收到 0x4E0$k，长度 ${k * 7}" }
        }
        if (i.hasExtra("key")) {
            Car.key = i.getIntExtra("key", 1)
            Car.keyAt = System.currentTimeMillis()
            Car.title = "海边的周末"
            Car.artist = "木吉他合集"
            Car.album = "夏日公路"
            Car.playing = true
            Car.elapsedMs = 84_000L
            Car.durationMs = 232_000L
            Car.speed = 62
        }
        if (i.hasExtra("tab")) a.debugTab = i.getIntExtra("tab", 0)
        if (i.hasExtra("page")) {
            a.hideProjection()      // 摆成「已连接」时界面会自己进投屏，要看的是这一页
            a.show(i.getIntExtra("page", 0))
        }
        when (i.getStringExtra("sheet")) {
            "phones" -> a.openOverlay(::phonesSheet)
            "export" -> a.openOverlay(::exportSheet)
            "update" -> a.openOverlay(::updateSheet)
            "quick" -> {
                a.showProjection()
                a.openOverlay(::quickSheet)
            }
            "none" -> a.closeOverlay()
        }
    }
}
