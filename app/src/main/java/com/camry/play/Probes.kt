package com.camry.play

/** 调试页「车机状态」的一行：检查一项依赖是不是正常。 */
class Probe(val name: String, val check: () -> String) {
    /** 结果的第一个字符是状态：+ 正常、- 异常、? 还没有接上。后面是说明。 */
    @Volatile
    var result = "?未检测"
}

object Probes {
    private const val LATER = "?未接入"

    val all = arrayOf(
        Probe("Root 通道") { Root.check() },
        Probe("蓝牙") { Bluetooth.state },
        Probe("热点") { Hotspot.check() },
        Probe("DHCP") { Hotspot.dhcpState },
        Probe("鉴权") { Chip.check() },
        Probe("加解密") {
            // 一行放不下完整的原因：界面只显示冒号前面的，完整的进日志
            com.camry.play.carplay.Crypto.selfTest()?.let { Logs.warn("加解密自检：$it"); "-" + it.substringBefore('：') } ?: "+系统库可用"
        },
        Probe("车速") { Car.speedText() },
        Probe("昼夜") { Car.nightText() },
        Probe("仪表服务") { Car.meterState },
        Probe("仪表显示") { Meter.state },
        Probe("指南针") { Car.compassText() },
        Probe("音源") { Car.sourceState },
        Probe("方控") { Car.keyState },
    )

    /** 全部重测一遍。在后台线程调用。 */
    fun run() {
        for (p in all) p.result = try {
            p.check()
        } catch (e: Throwable) {
            "-" + (e.message ?: e.javaClass.simpleName)
        }
    }
}
