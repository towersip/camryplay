package com.camry.play

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** 起热点的步骤：顺序、起不来时收干净、不碰系统 Wi-Fi 和它的网卡。 */
class HotspotTest {
    @get:Rule
    val tmp = TemporaryFolder()
    private val dir get() = File(tmp.root, "run")

    /** 假的车机：记下发了哪些 root 命令。 */
    private inner class Unit : Hotspot.Outside {
        val commands = ArrayList<String>()
        var failing: String? = null
        var listening = false
        var dhcpJoins = true

        override fun root(cmd: String): String? {
            commands.add(cmd)
            // 建网卡的时候，配置和等 DHCP 的连接必须已经备好
            if (cmd == Hotspot.IFACE_UP) assertTrue(listening && File(dir, "hostapd.conf").exists() && File(dir, "session").exists())
            return if (cmd == failing) "命令没有成功" else null
        }

        override fun listen(socket: File) {
            if (failing == "listen") throw IOException("地址被占了")
            listening = true
        }

        override fun joined() = dhcpJoins
        override fun hangUp() {
            listening = false
        }
    }

    private fun bring(u: Unit, band5: Boolean = true) = Hotspot.bring(dir, "ssid=Toyota-1A2B\n", band5, u)

    @Test
    fun comesUpInOrder() {
        val u = Unit()
        assertNull(bring(u))
        // 换成 40 MHz 时地址和路由已经跟着配好了，不再单独跑 ADDRESS_UP
        assertEquals(listOf(Hotspot.WAIT, Hotspot.PREPARE, Hotspot.IFACE_UP, Hotspot.HOSTAPD, Hotspot.WIDEN, Hotspot.ON_AIR, Hotspot.SERVE), u.commands)
        assertTrue(u.listening)
        assertEquals("ssid=Toyota-1A2B\n", File(dir, "hostapd.conf").readText())
    }

    /** 上电时系统 Wi-Fi 还在开：先准备，开好了接着起，不重做；中间改了设置就按新的重来。 */
    @Test
    fun preparesWhileTheWifiIsStillOpening() {
        val u = Unit()
        assertNull(Hotspot.prepare(dir, "ssid=Toyota-1A2B\n", u))
        assertEquals(listOf(Hotspot.WAIT, Hotspot.PREPARE), u.commands)
        assertFalse("还没起，不能让蓝牙去连手机", u.listening)
        u.commands.clear()
        assertNull(bring(u))
        assertEquals(Hotspot.IFACE_UP, u.commands.first())
        assertFalse(u.commands.contains(Hotspot.PREPARE))

        File(dir, "session").delete()
        assertNull(Hotspot.prepare(dir, "ssid=old\n", u))
        u.commands.clear()
        assertNull(bring(u))
        assertEquals("旧的规则先撤掉，不加两遍", listOf(Hotspot.WAIT, Hotspot.STOP, Hotspot.PREPARE), u.commands.take(3))
        assertEquals("ssid=Toyota-1A2B\n", File(dir, "hostapd.conf").readText())
    }

    /** 最重的登记放在等系统 Wi-Fi 时做；地址和路由跟切 40 MHz 一起配，没配成或者 2.4 GHz 不切的，轮到它自己时再配。 */
    @Test
    fun addressIsReadyByTheTimeItIsWider() {
        val register = "ndc network interface add local bcm1"
        val route = "ndc network route add local bcm1 192.168.50.0/24"
        assertTrue(Hotspot.PREPARE.contains(register))
        for (c in listOf(Hotspot.WIDEN, Hotspot.ADDRESS_UP)) {
            assertFalse(c, c.contains(register))
            assertTrue(c, c.contains(route))
        }
        assertTrue("上次的记号不能算数", Hotspot.PREPARE.contains("rm -f addressed"))
        assertTrue(Hotspot.STOP.contains("ndc network interface remove local bcm1"))
    }

    /**
     * 放行和登记在后台做：起热点不等它，配地址要等它做完；没做成就不配；收拾的时候先等它，不然规则会留下。
     * 真的跑这几段脚本，碰系统的命令换成只记一笔的。
     */
    @Test
    fun firewallIsLaidBesideTheStart() {
        val run = tmp.newFolder()
        val bin = File(run, "bin").apply { mkdir() }
        val did = File(run, "did")
        val boot = File(run, "boot").apply { writeText("7682da31-520e-43e3-ba2d-73b63aac1b0e\n") }
        val uptime = File(run, "uptime").apply { writeText("35.42 60.10\n") }
        fun tool(name: String, body: String) = File(bin, name).apply { writeText("#!/bin/sh\n$body\n") }.setExecutable(true)
        for (n in listOf("iptables", "ip6tables", "ifconfig", "ndc")) tool(n, "echo $n \"$@\" >> did")
        for (n in listOf("chown", "pgrep", "kill")) tool(n, "exit 0")
        fun sh(script: String): Int {
            // 临时目录可能包含空格、盘符和反斜杠，不直接拼进 shell 脚本。
            val s = script.replace(Regex("cd /data\\S+"), "cd .").replace("/proc/sys/kernel/random/boot_id", boot.name)
                .replace("/proc/uptime", uptime.name).replace(Regex("kill \\$\\([^)]*\\)"), ":").replace(Hotspot.RESUME, ":")
            return runTestShell(run, "export PATH=./bin:/usr/bin:/bin; $s")
        }
        fun slowly(end: String) = tool("ip6tables", "sleep 0.5; echo ip6tables \"$@\" >> did; $end")
        fun lines() = did.readLines()
        File(run, "hostapd.conf").writeText("ssid=x\n")

        slowly("exit 0")
        assertEquals(0, sh(Hotspot.PREPARE))
        assertTrue("没等后台那段就回来了", File(run, "laying").exists() && !File(run, "laid").exists())
        assertTrue("配置已经抄好", File(run, "ap/hostapd.conf").exists())
        assertEquals(0, sh(Hotspot.ADDRESS_UP))
        val order = lines()
        assertTrue("$order", order.indexOf("ndc network interface add local bcm1") in 0 until order.indexOfFirst { it.startsWith("ifconfig") })
        assertEquals("35.42", File(run, "laid").readText().trim())

        // 收拾：等它加完再撤，记号都清掉
        did.delete()
        assertEquals(0, sh(Hotspot.PREPARE))
        assertEquals(0, sh(Hotspot.STOP))
        val all = lines()
        assertTrue("$all", all.indexOfLast { it.contains(" -I ") } < all.indexOfFirst { it.contains(" -D ") })
        assertTrue(all.indexOf("ndc network interface add local bcm1") < all.indexOf("ndc network interface remove local bcm1"))
        assertFalse(File(run, "laying").exists() || File(run, "laid").exists())

        // 没做成：不配地址
        did.delete()
        slowly("exit 1")
        assertEquals(0, sh(Hotspot.PREPARE))
        assertTrue(sh(Hotspot.ADDRESS_UP) != 0)
        assertFalse(lines().any { it.startsWith("ifconfig") })

        // 断电前留下的「还在做」不等
        File(run, "laying").writeText("11111111-2222-3333-4444-555555555555\n")
        slowly("exit 0")
        val t = System.nanoTime()
        assertEquals(0, sh(Hotspot.STOP))
        assertTrue(System.nanoTime() - t < 5_000_000_000)
    }

    @Test
    fun cleansUpWhenAStepFails() {
        for (step in listOf(Hotspot.PREPARE, Hotspot.IFACE_UP, Hotspot.HOSTAPD, Hotspot.ON_AIR, Hotspot.SERVE, "dhcp")) {
            val u = Unit()
            u.failing = step
            u.dhcpJoins = step != "dhcp"
            val problem = bring(u)
            assertTrue("$step：$problem", problem != null)
            assertEquals(step, Hotspot.STOP, u.commands.last())
            assertFalse(step, u.listening)
        }
        // 没换成 40 MHz（或 2.4 GHz）时地址和路由单独配：这一步失败也要收干净
        val u = Unit().apply { failing = Hotspot.ADDRESS_UP }
        assertTrue(bring(u, false) != null)
        assertEquals(Hotspot.STOP, u.commands.last())
        assertFalse(u.listening)
        assertEquals("hostapd 起不来", bring(Unit().apply { failing = Hotspot.HOSTAPD }))
    }

    @Test
    fun touchesNothingWhenItCannotStart() {
        // root 通道本身不通
        var u = Unit()
        u.failing = Hotspot.WAIT
        assertEquals("root 通道用不了：命令没有成功", bring(u))
        assertEquals(1, u.commands.size)
        // 运行目录写不了
        u = Unit()
        u.failing = "listen"
        assertTrue(bring(u)!!.startsWith("写不了运行目录"))
        assertEquals(listOf(Hotspot.WAIT, Hotspot.PREPARE, Hotspot.STOP), u.commands)
    }

    @Test
    fun finishesWhatAKilledRunLeft() {
        // 上一次收拾的那段脚本被杀了：session 还在，替它收拾完再起
        dir.mkdirs()
        File(dir, "session").writeText("")
        var u = Unit()
        assertNull(bring(u))
        assertEquals(listOf(Hotspot.WAIT, Hotspot.STOP, Hotspot.PREPARE), u.commands.take(3))
        // 上一次收拾完了（session 没了）：不用再收拾
        File(dir, "session").delete()
        u = Unit()
        assertNull(bring(u))
        assertFalse(u.commands.contains(Hotspot.STOP))
        // 刚才那次起到一半 app 就没了（记号还在）：同样先收拾，不然留下的 hostapd 占着网卡，以后都起不来
        u = Unit()
        assertNull(bring(u))
        assertEquals(listOf(Hotspot.WAIT, Hotspot.STOP, Hotspot.PREPARE), u.commands.take(3))
    }

    /** 收拾时能认出留下的 hostapd（现在的和 0.1.5 以前的写法），认不出别的，也认不出收拾的脚本自己。 */
    @Test
    fun cleanupFindsOnlyOurHostapd() {
        val find = Regex(Regex("H='([^']+)'").find(Hotspot.STOP)!!.groupValues[1])
        val run = "/data/data/com.gtmc.app.fengyunyx.b819/files/run"
        assertTrue(Hotspot.HOSTAPD.contains("/system/bin/hw/hostapd -B $run/ap/hostapd.conf"))
        assertTrue(find.containsMatchIn("/system/bin/hw/hostapd -B $run/ap/hostapd.conf"))
        assertTrue(find.containsMatchIn("/system/bin/hw/hostapd -B -P $run/ap/hostapd.pid $run/ap/hostapd.conf"))
        for (other in listOf("/system/bin/hostapd /data/misc/wifi/hostapd.conf", "/system/bin/hw/wpa_supplicant -iwlan0", Hotspot.STOP, Hotspot.SERVE)) assertFalse(other, find.containsMatchIn(other))
    }

    /** 断电前留下的记号直接删掉，不收拾；这次开机留下的、起到一半的都留着，等着收拾。真的跑一遍这段脚本。 */
    @Test
    fun onlyAMarkFromAnEarlierPowerOnIsDropped() {
        val dir = tmp.newFolder()
        val now = "7682da31-520e-43e3-ba2d-73b63aac1b0e"
        val boot = File(dir, "boot").apply { writeText("$now\n") }
        val script = Hotspot.WAIT.replace(Regex("^cd \\S+"), "cd .").replace("/proc/sys/kernel/random/boot_id", boot.name).replace("-lt 40", "-lt 1")
        fun kept(mark: String): Boolean {
            val f = File(dir, "session").apply { writeText(mark) }
            assertEquals(0, runTestShell(dir, script))
            return f.exists()
        }
        assertFalse("上次上电的", kept("11111111-2222-3333-4444-555555555555\n"))
        assertTrue("这次的", kept("$now\n"))
        assertTrue("起到一半", kept("起到一半"))
        assertTrue("空的", kept(""))
    }

    /** 车机的 pgrep 找不到进程也返回成功：当条件用的话每次都等满。 */
    @Test
    fun cleanupDoesNotTrustPgrepsExitCode() {
        for (c in listOf(Hotspot.STOP, Hotspot.SERVE)) {
            assertFalse(c, Regex("(while|if|&&) pgrep").containsMatchIn(c))
            assertTrue(c, c.contains("while [ -n \"\$(pgrep -f \"\$H\")\" ] && [ \$i -lt 20 ]"))
        }
    }

    /** 投屏中 app 没了：收拾的那段脚本要让芯片恢复扫描，不然系统 Wi-Fi 一直搜不到网。 */
    @Test
    fun everyCleanupLetsTheChipScanAgain() {
        for (c in listOf(Hotspot.SERVE, Hotspot.STOP)) assertTrue(c, c.contains(Hotspot.RESUME))
    }

    /** 停着扫描起热点：按 20 MHz 起，中途不放开。按 40 MHz 起的话 hostapd 要自己扫，停着就起不来。 */
    @Test
    fun nothingScansWhileTheHotspotStarts() {
        assertTrue(Hotspot.IFACE_UP.contains(Hotspot.QUIET))
        for (c in listOf(Hotspot.HOSTAPD, Hotspot.WIDEN, Hotspot.ADDRESS_UP, Hotspot.ON_AIR)) assertFalse(c, c.contains("scansuppress"))
        assertFalse(Hotspot.hostapdConf("bcm1", "x", "password", true).contains("HT40"))
    }

    /** 换不成 40 MHz 不算失败，20 MHz 照样能用；2.4 GHz 不换。 */
    @Test
    fun wideningIsOptional() {
        val u = Unit()
        u.failing = Hotspot.WIDEN
        assertNull(bring(u))
        assertEquals(Hotspot.SERVE, u.commands.last())
        val v = Unit()
        assertNull(bring(v, false))
        assertFalse(v.commands.contains(Hotspot.WIDEN))
    }

    @Test
    fun rootCommandsCarryNothingFromOutside() {
        // 热点名和密码只进配置文件；命令是固定的那几条，里面只有写死的路径和数字
        val all = listOf(Hotspot.WAIT, Hotspot.PREPARE, Hotspot.IFACE_UP, Hotspot.HOSTAPD, Hotspot.WIDEN, Hotspot.ADDRESS_UP, Hotspot.ON_AIR, Hotspot.SERVE, Hotspot.STOP)
        val u = Unit()
        Hotspot.bring(dir, Hotspot.hostapdConf("bcm1", "x; reboot #", "pass\$(reboot)word", true), true, u)
        assertTrue(all.containsAll(u.commands))
        for (c in all) assertFalse(c, c.contains("reboot") || c.contains("Toyota"))
        // 每条都只在 app 自己的目录里动文件
        for (c in listOf(Hotspot.PREPARE, Hotspot.SERVE, Hotspot.STOP)) assertTrue(c, c.startsWith("cd /data/data/com.gtmc.app.fengyunyx.b819/files/run "))
    }

    @Test
    fun leavesTheSystemsOwnWifiAlone() {
        // 系统 Wi-Fi 的开关、网卡驱动、wlan0 的状态都不动：wlan0 只在建网卡时当「在哪块芯片上建」用，和读它的地址
        val all = listOf(Hotspot.WAIT, Hotspot.PREPARE, Hotspot.IFACE_UP, Hotspot.HOSTAPD, Hotspot.WIDEN, Hotspot.ADDRESS_UP, Hotspot.ON_AIR, Hotspot.SERVE, Hotspot.STOP)
        for (c in all) for (bad in listOf("svc wifi", "insmod", "rmmod", "unbind", "ifconfig wlan0", "ip link set wlan0", "pkill", "killall")) assertFalse("$bad：$c", c.contains(bad))
        for (c in all - Hotspot.IFACE_UP) assertFalse(c, c.replace(Hotspot.RESUME, "").contains("wlan0"))
        // 这块芯片的固件：删虚拟网卡会死，有一块时再建一块也会死。不删；建之前先看有没有
        for (c in all) assertFalse(c, c.contains("interface_remove"))
        assertEquals(1, Regex("interface_create").findAll(Hotspot.IFACE_UP).count())
        assertTrue(Hotspot.IFACE_UP.indexOf("if [ -z \"\$N\" ]; then /system/bin/wl") > Hotspot.IFACE_UP.indexOf("wl0.*"))
        // 防火墙：加了几条，收拾时就删几条，只认我们自己的网卡
        val added = Regex("tables -w -I (\\S+) 1 (-[io] bcm1 -j ACCEPT)").findAll(Hotspot.PREPARE).map { it.groupValues[1] + " " + it.groupValues[2] }.toList()
        val removed = Regex("tables -w -D (\\S+) (-[io] bcm1 -j ACCEPT)").findAll(Hotspot.STOP).map { it.groupValues[1] + " " + it.groupValues[2] }.toList()
        assertEquals(4, added.size)
        assertEquals(added, removed)
    }
}
