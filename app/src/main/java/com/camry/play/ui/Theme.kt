package com.camry.play.ui

/**
 * 最新 iOS 26 / iOS 27 CarPlay（Liquid Glass）双模式色板（深邃石墨黑夜 + 钛银珍珠白昼，纯 Canvas 流光壁纸，零高斯模糊）。
 * 保留所有基础色位字段名（bg / ctl / ac / ok 等）兼容全项目弹窗与控件。
 */
class Palette(
    val isNight: Boolean,
    val bg: Int, val bgTop: Int, val bgMid: Int, val bgEnd: Int,
    val rail: Int, val railLn: Int,
    val card: Int, val cardSub: Int, val cardBd: Int, val chev: Int,
    val heroStart: Int, val heroMid: Int, val heroEnd: Int, val heroBd: Int,
    val ctl: Int, val ctl2: Int, val ln: Int, val off: Int, val tx: Int, val mu: Int,
    val ac: Int, val acTx: Int, val sel: Int, val selTx: Int,
    val ok: Int, val okTx: Int, val okBg: Int,
    val warn: Int, val warnTx: Int, val warnBg: Int,
    val bad: Int, val badBg: Int, val badTx: Int,
    val scrim: Int, val veil: Int, val pop: Int, val press: Int,
)

object Theme {
    private fun c(v: Long) = v.toInt()

    /**
     * 白天模式：真实 iOS CarPlay 钛银珍珠白 + 曜石黑主按钮（告别蓝色按钮）
     * 主按钮/选中胶囊采用苹果高对比曜石黑 #1C1D22 + 纯白字，连接与开关采用 CarPlay 原生苹果绿。
     */
    val day = Palette(
        isNight = false,
        bg = c(0xFFECEEF2), bgTop = c(0xFFF3F4F7), bgMid = c(0xFFEAECF0), bgEnd = c(0xFFE2E4EA),
        rail = c(0xECF7F8FA), railLn = c(0x1E000000),
        card = c(0xF5FFFFFF), cardSub = c(0xFFF3F4F7), cardBd = c(0x1D000000), chev = c(0xFFA1A1A6),
        heroStart = c(0xF7FFFFFF), heroMid = c(0xF2F7F8FA), heroEnd = c(0xEEEDEFF3), heroBd = c(0x22000000),
        ctl = c(0xFFE6E8EC), ctl2 = c(0xFFE8EAEF), ln = c(0x18000000), off = c(0xFFC7C7CC),
        tx = c(0xFF1C1C1E), mu = c(0xFF636366),
        ac = c(0xFF1C1D22), acTx = c(0xFFFFFFFF), sel = c(0x181C1D22), selTx = c(0xFF1C1D22),
        ok = c(0xFF28CD41), okTx = c(0xFF1B8A38), okBg = c(0x1F28CD41),
        warn = c(0xFFFF9500), warnTx = c(0xFFC26A00), warnBg = c(0x24FF9500),
        bad = c(0xFFFF3B30), badBg = c(0x1CFF3B30), badTx = c(0xFFFFFFFF),
        scrim = c(0x66000000), veil = c(0x33000000), pop = c(0xFAFFFFFF), press = c(0x1A000000),
    )

    /**
     * 黑夜模式：最新 iOS 26 / iOS 27 CarPlay（Liquid Glass）曜石石墨暗黑 + 苹果霜白主按钮（告别蓝色按钮）
     * 卡片采用苹果原生深炭灰 #1C1D22 玻璃质感，主按钮/选中胶囊采用高对比霜白 #F5F5F7 + 深黑字，
     * 聚焦框采用半透明白霜玻璃，开关与在线状态采用 CarPlay 原生苹果绿 #30D158。
     */
    val night = Palette(
        isNight = true,
        bg = c(0xFF08080C), bgTop = c(0xFF07070B), bgMid = c(0xFF0E0E14), bgEnd = c(0xFF14131B),
        rail = c(0xEB111216), railLn = c(0x20FFFFFF),
        card = c(0xEB1C1D22), cardSub = c(0xFF25262C), cardBd = c(0x22FFFFFF), chev = c(0xFF6E6E73),
        heroStart = c(0xEC1B1C22), heroMid = c(0xEA181920), heroEnd = c(0xEA15161C), heroBd = c(0x26FFFFFF),
        ctl = c(0xFF2C2D34), ctl2 = c(0xFF33343C), ln = c(0x1EFFFFFF), off = c(0xFF48484A),
        tx = c(0xFFF5F5F7), mu = c(0xFF98989F),
        ac = c(0xFFF5F5F7), acTx = c(0xFF111216), sel = c(0x26FFFFFF), selTx = c(0xFFF5F5F7),
        ok = c(0xFF30D158), okTx = c(0xFF32D74B), okBg = c(0x2930D158),
        warn = c(0xFFFF9F0A), warnTx = c(0xFFFFB340), warnBg = c(0x29FF9F0A),
        bad = c(0xFFFF453A), badBg = c(0x29FF453A), badTx = c(0xFFFFFFFF),
        scrim = c(0xB8000000), veil = c(0x66000000), pop = c(0xF51E1F25), press = c(0x26FFFFFF),
    )

    /** 当前这一套。换了以后要重建界面。 */
    var c = night
}
