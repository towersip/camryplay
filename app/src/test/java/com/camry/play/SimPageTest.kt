package com.camry.play

import android.app.Application
import android.os.Looper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** 屏蔽「请激活4G流量」：命令真的在 sh 里跑一遍，只把车机上的路径和用户换掉。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], application = Application::class)
class SimPageTest {
    @get:Rule
    val dir = TemporaryFolder()

    private val root = Stock.root
    private val ran = LinkedBlockingQueue<String>()
    private val file get() = File(dir.root, "KingCardStatus.xml")
    private val listener: (Pref) -> Unit = { if (it == Prefs.NO_SIM_PAGE) SimPage.sync { failures++ } }
    private var failures = 0

    private companion object {
        val TABLES = listOf("iptables", "ip6tables")
    }

    @Before
    fun setUp() {
        Prefs.init(RuntimeEnvironment.getApplication())
        Stock.root = { cmd -> sh(cmd).also { ran.add(cmd) } }
        // 假的防火墙：规则一行一条记在文件里
        for (t in TABLES) File(dir.root, t).apply {
            writeText("#!/bin/sh\nf=\$0.rules; shift; op=\$1; shift; touch \$f\ncase \$op in\n-C) grep -qxF -- \"\$*\" \$f;;\n-I) echo \"\$*\" >>\$f;;\n" +
                "-D) grep -qxF -- \"\$*\" \$f && { grep -vxF -- \"\$*\" \$f >\$f.new; mv \$f.new \$f; };;\nesac\n")
            setExecutable(true)
        }
    }

    @After
    fun tearDown() {
        Prefs.unlisten(listener)
        Stock.root = root
    }

    private fun sh(cmd: String): String? {
        val here = cmd.replace("/data/data/jp.pioneer.ceam.sysview/shared_prefs/KingCardStatus.xml", file.name)
            .replace("chown system:system", "chown \"$(id -u)\"")
        return if (runTestShell(dir.root, "export PATH=.:/usr/bin:/bin; $here") == 0) null else "命令没有成功"
    }

    /** 两张表里各有几条规则。 */
    private fun rules() = TABLES.map { t -> File(dir.root, "$t.rules").let { if (it.exists()) it.readLines() else emptyList() } }

    /** 系统自己存的样子。 */
    private fun stock(status: Int) = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n    <int name=\"status\" value=\"$status\" />\n</map>\n"

    private fun turn(on: Boolean) {
        Prefs[Prefs.NO_SIM_PAGE] = if (on) 1 else 0
        assertTrue(SimPage.apply())
    }

    @Test
    fun nothingRunsByDefault() {
        assertFalse(Prefs.on(Prefs.NO_SIM_PAGE))
        SimPage.start()
        assertEquals(null, ran.poll(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun hidesAndRestores() {
        file.writeText(stock(2))
        turn(true)
        val ours = file.readText()
        assertTrue(ours, "name=\"status\" value=\"3\"" in ours)
        val blocked = rules()
        assertEquals(listOf(1, 1), blocked.map { it.size })
        assertTrue("--dport 53" in blocked[0][0] && "ctms5g" in blocked[0][0])
        turn(true)                              // 每次启动再来一遍，不变，规则也不重复加
        assertEquals(ours, file.readText())
        assertEquals(blocked, rules())
        turn(false)
        assertEquals(listOf(0, 0), rules().map { it.size })
        assertFalse(file.exists())              // 没存过就是没激活，和原来一样
        turn(false)                             // 没有文件也不算失败
        turn(true)                              // 没有文件时自己建
        assertEquals(ours, file.readText())
        file.writeText(stock(2))                // 车机联网问到没激活，改了回去：启动时再存一遍
        ran.clear()
        SimPage.start()
        assertEquals(SimPage.HIDE, ran.poll(5, TimeUnit.SECONDS))
        assertEquals(ours, file.readText())
    }

    @Test
    fun aCardThatReallyIsActiveIsLeftAlone() {
        for (status in intArrayOf(3, 6)) {
            file.writeText(stock(status))
            turn(true)
            assertEquals(stock(status), file.readText())
            assertEquals(listOf(1, 1), rules().map { it.size })
            turn(false)
            assertEquals(stock(status), file.readText())
        }
    }

    @Test
    fun flipsBackOnceWhenTheCommandFails() {
        Stock.root = { ran.add(it); "命令没有成功" }
        Prefs.listen(listener)
        Prefs[Prefs.NO_SIM_PAGE] = 1
        assertEquals(SimPage.HIDE, ran.poll(5, TimeUnit.SECONDS))
        val until = System.currentTimeMillis() + 5000
        while (failures == 0 && System.currentTimeMillis() < until) {
            Thread.sleep(10)
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertEquals(1, failures)
        assertFalse(Prefs.on(Prefs.NO_SIM_PAGE))
        assertEquals(null, ran.poll(200, TimeUnit.MILLISECONDS))   // 拨回去不再执行，不然会来回转
    }
}
