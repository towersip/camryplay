package com.camry.play.ui

/**
 * 新版 CarPlay 通透座舱双模式色板（零高斯模糊，纯原生 GradientDrawable / Canvas 绘制）。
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

    /** 白天模式：晴空冰蓝通透风（#F3F7FD → #D7E6FA + 高洁白卡片 + #2684FF 苹果蓝） */
    val day = Palette(
        isNight = false,
        bg = c(0xFFEBF1FA), bgTop = c(0xFFF3F7FD), bgMid = c(0xFFE4EEFB), bgEnd = c(0xFFD7E6FA),
        rail = c(0xFFF4F7FD), railLn = c(0xFFDCE5F4),
        card = c(0xFFF9FBFF), cardSub = c(0xFFF0F5FC), cardBd = c(0xFFDDE6F5), chev = c(0xFF8E9BB0),
        heroStart = c(0xFFF6F9FF), heroMid = c(0xFFE9F2FE), heroEnd = c(0xFFC8DDFB), heroBd = c(0xFFFFFFFF),
        ctl = c(0xFFE7EEF9), ctl2 = c(0xFFE7EEF9), ln = c(0xFFDDE6F5), off = c(0xFFC5D0E2),
        tx = c(0xFF141923), mu = c(0xFF5E6A7E),
        ac = c(0xFF2684FF), acTx = c(0xFFFFFFFF), sel = c(0xFFDCEBFF), selTx = c(0xFF0F62DC),
        ok = c(0xFF25D158), okTx = c(0xFF128A38), okBg = c(0xFFDDF7E5),
        warn = c(0xFFFF9500), warnTx = c(0xFFB26200), warnBg = c(0xFFFFF0D6),
        bad = c(0xFFFF3B30), badBg = c(0xFFFFE5E4), badTx = c(0xFFFFFFFF),
        scrim = c(0x66141D30), veil = c(0x33141D30), pop = c(0xFFF8FBFF), press = c(0x1F141923),
    )

    /** 黑夜模式：深海午夜通透风（#090E19 → #12213D + 深蓝灰卡片 + 发光 LED 车头） */
    val night = Palette(
        isNight = true,
        bg = c(0xFF0A101D), bgTop = c(0xFF090E19), bgMid = c(0xFF0E172B), bgEnd = c(0xFF12213D),
        rail = c(0xFF0D1424), railLn = c(0xFF1D2B45),
        card = c(0xFF151F33), cardSub = c(0xFF1B2740), cardBd = c(0xFF253654), chev = c(0xFF64789C),
        heroStart = c(0xFF152137), heroMid = c(0xFF192B4C), heroEnd = c(0xFF1E3B70), heroBd = c(0xFF2F4D82),
        ctl = c(0xFF1E2C47), ctl2 = c(0xFF233352), ln = c(0xFF253654), off = c(0xFF3B4C6B),
        tx = c(0xFFF2F6FF), mu = c(0xFF8EA1C2),
        ac = c(0xFF1C82FF), acTx = c(0xFFFFFFFF), sel = c(0xFF193561), selTx = c(0xFF78B9FF),
        ok = c(0xFF30D158), okTx = c(0xFF3AD964), okBg = c(0xFF113622),
        warn = c(0xFFFF9F0A), warnTx = c(0xFFFFB84D), warnBg = c(0xFF36260E),
        bad = c(0xFFFF453A), badBg = c(0xFF3D181B), badTx = c(0xFFFFFFFF),
        scrim = c(0xB3040810), veil = c(0x61040810), pop = c(0xFF141E32), press = c(0x29FFFFFF),
    )

    /** 当前这一套。换了以后要重建界面。 */
    var c = day
}
