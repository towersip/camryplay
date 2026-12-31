package com.camry.play.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.camry.play.Car
import com.camry.play.Prefs
import com.camry.play.Session
import java.util.Calendar
import kotlin.math.cos
import kotlin.math.sin

/** 渐变圆角底。 */
fun gradientBox(
    colors: IntArray,
    radius: Float = 0f,
    strokeW: Int = 0,
    stroke: Int = 0,
    orientation: GradientDrawable.Orientation = GradientDrawable.Orientation.TL_BR,
): GradientDrawable = GradientDrawable(orientation, colors).apply {
    cornerRadius = radius
    if (strokeW > 0) setStroke(strokeW, stroke)
}

/**
 * 最新 iOS 26 / iOS 27 CarPlay（Liquid Glass）风格流光丝带抽象壁纸（纯 Canvas 贝塞尔层叠 + 径向柔光，零图片、零高斯模糊）。
 * 黑夜：曜石黑底 + 暮光紫韵/钛金丝带；
 * 白天：珍珠钛银底 + 极浅云霜/香槟柔和流光，高级克制不艳俗。
 */
class CarPlayWallpaperView(ctx: Context) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    override fun onDraw(cv: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val night = Theme.c.isNight

        // 1) 底层基底渐变（iOS 26/27 CarPlay 钛金石墨暗夜 / 暖珍珠钛银白昼，零荧光蓝）
        p.shader = LinearGradient(
            0f, 0f, w, h,
            if (night) intArrayOf(0xFF07070A.toInt(), 0xFF0E0D14.toInt(), 0xFF130F17.toInt())
            else intArrayOf(0xFFF4F4F6.toInt(), 0xFFECEEF2.toInt(), 0xFFE5E6EC.toInt()),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        cv.drawRect(0f, 0f, w, h, p)

        // 2) 柔和环境径向光晕（Liquid Glass 暮光紫韵 / 暖香槟钛金景深）
        p.shader = RadialGradient(
            w * 0.24f, h * 0.18f, w * 0.52f,
            if (night) 0x366D5BD0 else 0x26D6C7E8,
            0x00000000,
            Shader.TileMode.CLAMP,
        )
        cv.drawRect(0f, 0f, w, h, p)

        p.shader = RadialGradient(
            w * 0.84f, h * 0.82f, w * 0.56f,
            if (night) 0x34A855F7 else 0x22E8C8D8,
            0x00000000,
            Shader.TileMode.CLAMP,
        )
        cv.drawRect(0f, 0f, w, h, p)

        p.shader = RadialGradient(
            w * 0.72f, h * 0.20f, w * 0.42f,
            if (night) 0x26F59E0B else 0x24F3D5B5,
            0x00000000,
            Shader.TileMode.CLAMP,
        )
        cv.drawRect(0f, 0f, w, h, p)

        // 3) 经典 Apple CarPlay 丝绸流光波带 #1（主对角钛银暮光波浪）
        path.reset()
        path.moveTo(-w * 0.05f, h * 0.72f)
        path.cubicTo(w * 0.22f, h * 0.36f, w * 0.54f, h * 0.88f, w * 1.05f, h * 0.22f)
        path.lineTo(w * 1.05f, h * 0.68f)
        path.cubicTo(w * 0.62f, h * 1.08f, w * 0.28f, h * 0.62f, -w * 0.05f, h * 0.98f)
        path.close()
        p.shader = LinearGradient(
            0f, h * 0.3f, w, h * 0.7f,
            if (night) intArrayOf(0x28525266, 0x387C5CFA, 0x2EC06C84)
            else intArrayOf(0x38FFFFFF, 0x28D4CCE4, 0x24E5D2C4),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP,
        )
        cv.drawPath(path, p)

        // 4) 丝绸流光波带 #2（柔和交叉香槟银光带）
        path.reset()
        path.moveTo(w * 0.12f, -h * 0.05f)
        path.cubicTo(w * 0.44f, h * 0.42f, w * 0.72f, h * 0.08f, w * 1.05f, h * 0.56f)
        path.lineTo(w * 1.05f, h * 0.34f)
        path.cubicTo(w * 0.70f, -h * 0.06f, w * 0.46f, h * 0.26f, w * 0.28f, -h * 0.05f)
        path.close()
        p.shader = LinearGradient(
            w * 0.15f, 0f, w, h * 0.55f,
            if (night) intArrayOf(0x22E5E7EB, 0x2C9CA3AF, 0x22A855F7)
            else intArrayOf(0x52FFFFFF, 0x22D6D3D1, 0x22E9D5FF),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP,
        )
        cv.drawPath(path, p)
    }
}

/**
 * CarPlay 分屏主仪表盘左侧大卡背景：
 * 还原真实 iOS CarPlay 左侧地图主视图质感（精绘矢量街道网 + 苹果蓝导航路线 + 右侧凯美瑞光影车头）。
 */
class HeroCarView(ctx: Context) : View(ctx) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    private val rect = RectF()

    var connState: Int = Session.IDLE
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
        }

    override fun onDraw(cv: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val night = Theme.c.isNight
        val corner = context.dpf(26f)
        val u = context.uiScale()

        cv.save()
        rect.set(0f, 0f, w, h)
        path.reset()
        path.addRoundRect(rect, corner, corner, Path.Direction.CW)
        cv.clipPath(path)

        // 1) 真实 CarPlay 地图卡片基底色
        paint.shader = LinearGradient(
            0f, 0f, w, h,
            if (night) intArrayOf(0xFF1A1C24.toInt(), 0xFF161A26.toInt(), 0xFF131620.toInt())
            else intArrayOf(0xFFF6F7F9.toInt(), 0xFFEDF1F7.toInt(), 0xFFE5EAF2.toInt()),
            null,
            Shader.TileMode.CLAMP,
        )
        cv.drawRect(rect, paint)
        paint.shader = null

        // 2) 极简 Apple Maps 风格背景街区与主干道纹理（低对比度不抢前景字）
        paint.color = if (night) 0xFF1F2430.toInt() else 0xFFE2E8F0.toInt()
        rect.set(w * 0.06f, h * 0.14f, w * 0.34f, h * 0.38f)
        cv.drawRoundRect(rect, 16f * u, 16f * u, paint)
        rect.set(w * 0.56f, h * 0.08f, w * 0.92f, h * 0.36f)
        cv.drawRoundRect(rect, 18f * u, 18f * u, paint)
        // 公园浅绿块
        paint.color = if (night) 0x2230D158 else 0x2634C759
        rect.set(w * 0.62f, h * 0.44f, w * 0.94f, h * 0.72f)
        cv.drawRoundRect(rect, 20f * u, 20f * u, paint)

        // 街道线
        stroke.color = if (night) 0xFF282D3B.toInt() else 0xFFFFFFFF.toInt()
        stroke.strokeWidth = 10f * u
        cv.drawLine(0f, h * 0.48f, w, h * 0.40f, stroke)
        cv.drawLine(w * 0.28f, 0f, w * 0.34f, h, stroke)
        stroke.strokeWidth = 6f * u
        cv.drawLine(0f, h * 0.76f, w, h * 0.70f, stroke)
        cv.drawLine(w * 0.78f, 0f, w * 0.72f, h, stroke)

        // CarPlay 畅通绿导航路线流光（已连接时高亮苹果绿，连接中霜白微光，失败偏红）
        val routeColor = when (connState) {
            Session.FAILED -> if (night) 0x66FF453A else 0x55FF3B30
            Session.CONNECTED -> if (night) 0x8830D158.toInt() else 0x7228CD41
            Session.CONNECTING -> if (night) 0x66E5E7EB else 0x55636366
            else -> if (night) 0x338E8E93 else 0x338E8E93
        }
        stroke.color = routeColor
        stroke.strokeWidth = 11f * u
        path.reset()
        path.moveTo(w * 0.33f, h)
        path.lineTo(w * 0.305f, h * 0.456f)
        path.lineTo(w * 0.755f, h * 0.42f)
        path.lineTo(w * 0.778f, 0f)
        cv.drawPath(path, stroke)

        // 路线上的 CarPlay 畅通绿定位标记
        val px = w * 0.305f
        val py = h * 0.456f
        paint.color = if (connState == Session.CONNECTED) Theme.c.ok else Theme.c.mu
        cv.drawCircle(px, py, 10f * u, paint)
        stroke.color = Color.WHITE
        stroke.strokeWidth = 3.5f * u
        cv.drawCircle(px, py, 10f * u, stroke)

        // 3) 底部柔和渐变遮罩，让前景文字与按钮层次极清晰
        paint.shader = LinearGradient(
            0f, h * 0.28f, 0f, h,
            if (night) intArrayOf(0x28161820, 0xD6181A22.toInt(), 0xFA191B22.toInt())
            else intArrayOf(0x22FFFFFF, 0xDCFFFFFF.toInt(), 0xFAFFFFFF.toInt()),
            floatArrayOf(0f, 0.56f, 1f),
            Shader.TileMode.CLAMP,
        )
        cv.drawRect(0f, h * 0.28f, w, h, paint)

        // 4) 中右完整构图凯美瑞正面轮廓剪影 + 发光 LED 日行灯（左右后视镜完整无裁切）
        val s = minOf((h * 0.34f) / 304f, (w * 0.64f) / 480f)
        val cx = w * 0.60f
        val carTop = h * 0.14f
        val carBottom = carTop + 304f * s

        paint.shader = null
        paint.color = if (night) 0xFF2C3346.toInt() else 0xFFB0BDD2.toInt()
        rect.set(cx - 216f * s, carTop + 128f * s, cx - 174f * s, carTop + 150f * s)
        cv.drawRoundRect(rect, 10f * s, 10f * s, paint)
        rect.set(cx + 174f * s, carTop + 128f * s, cx + 216f * s, carTop + 150f * s)
        cv.drawRoundRect(rect, 10f * s, 10f * s, paint)

        path.reset()
        path.moveTo(cx - 234f * s, carBottom)
        path.lineTo(cx - 230f * s, carTop + 198f * s)
        path.quadTo(cx - 222f * s, carTop + 160f * s, cx - 178f * s, carTop + 148f * s)
        path.lineTo(cx - 144f * s, carTop + 86f * s)
        path.quadTo(cx - 120f * s, carTop + 56f * s, cx, carTop + 54f * s)
        path.quadTo(cx + 120f * s, carTop + 56f * s, cx + 144f * s, carTop + 86f * s)
        path.lineTo(cx + 178f * s, carTop + 148f * s)
        path.quadTo(cx + 222f * s, carTop + 160f * s, cx + 230f * s, carTop + 198f * s)
        path.lineTo(cx + 234f * s, carBottom)
        path.close()
        paint.shader = LinearGradient(
            cx, carTop + 54f * s, cx, carBottom,
            if (night) intArrayOf(0xFF3A4358.toInt(), 0xFF252A38.toInt(), 0x00181A22)
            else intArrayOf(0xFFAAB8CE.toInt(), 0xFFC8D3E3.toInt(), 0x00FFFFFF),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        cv.drawPath(path, paint)

        // 挡风玻璃
        path.reset()
        path.moveTo(cx - 148f * s, carTop + 144f * s)
        path.lineTo(cx - 118f * s, carTop + 86f * s)
        path.quadTo(cx, carTop + 72f * s, cx + 118f * s, carTop + 86f * s)
        path.lineTo(cx + 148f * s, carTop + 144f * s)
        path.quadTo(cx, carTop + 134f * s, cx - 148f * s, carTop + 144f * s)
        path.close()
        paint.shader = LinearGradient(
            cx - 120f * s, carTop + 66f * s, cx + 120f * s, carTop + 146f * s,
            if (night) 0xFF0E1018.toInt() else 0xFF8395B0.toInt(),
            if (night) 0xFF1F2433.toInt() else 0xFFA5B5CC.toInt(),
            Shader.TileMode.CLAMP,
        )
        cv.drawPath(path, paint)

        // LED 日行大灯（纯白水晶光晕）
        val failed = connState == Session.FAILED
        val connected = connState == Session.CONNECTED
        val haloCenter = when {
            failed -> 0x55FF453A
            connected -> if (night) 0x78F5F7FA.toInt() else 0xCCFFFFFF.toInt()
            else -> if (night) 0x38D1D5DB else 0x70FFFFFF
        }
        val bladeColor = when {
            failed -> 0xEBFF453A.toInt()
            connected -> Color.WHITE
            else -> if (night) 0xAADDEEFF.toInt() else 0xCCFFFFFF.toInt()
        }
        for (side in intArrayOf(-1, 1)) {
            val lx = cx + side * 158f * s
            val ly = carTop + 204f * s
            paint.shader = RadialGradient(lx, ly, 58f * s, haloCenter, 0x00FFFFFF, Shader.TileMode.CLAMP)
            cv.drawCircle(lx, ly, 58f * s, paint)
            paint.shader = null
            paint.color = bladeColor
            path.reset()
            path.moveTo(cx + side * 116f * s, carTop + 212f * s)
            path.quadTo(cx + side * 164f * s, carTop + 206f * s, cx + side * 206f * s, carTop + 188f * s)
            path.lineTo(cx + side * 200f * s, carTop + 206f * s)
            path.quadTo(cx + side * 156f * s, carTop + 222f * s, cx + side * 118f * s, carTop + 220f * s)
            path.close()
            cv.drawPath(path, paint)
        }
        cv.restore()
    }
}

/**
 * 真实 iOS CarPlay 风格精绘圆角矩形（Squircle）App 图标（纯 Canvas，零外部图片）。
 */
class SquircleBadge(ctx: Context, var kind: Int) : View(ctx) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    private val rect = RectF()

    override fun onDraw(cv: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = minOf(w, h) * 0.24f
        rect.set(0f, 0f, w, h)

        when (kind) {
            CARPLAY_OK, CARPLAY_RUN, CARPLAY_IDLE, CARPLAY_FAIL -> {
                val (c1, c2) = when (kind) {
                    CARPLAY_OK -> 0xFF3CE86F.toInt() to 0xFF1CC74E.toInt()
                    CARPLAY_RUN -> 0xFFB8BCC6.toInt() to 0xFF7B808C.toInt()
                    CARPLAY_FAIL -> 0xFFFF6961.toInt() to 0xFFFF3B30.toInt()
                    else -> 0xFF8E8E93.toInt() to 0xFF636366.toInt()
                }
                fillGrad(cv, w, h, r, c1, c2)
                stroke.color = Color.WHITE
                stroke.strokeWidth = w * 0.088f
                val arc = RectF(w * 0.21f, h * 0.21f, w * 0.79f, h * 0.79f)
                cv.drawArc(arc, 38f, 284f, false, stroke)
                paint.shader = null
                paint.color = Color.WHITE
                path.reset()
                path.moveTo(w * 0.45f, h * 0.34f)
                path.lineTo(w * 0.72f, h * 0.50f)
                path.lineTo(w * 0.45f, h * 0.66f)
                path.close()
                cv.drawPath(path, paint)
            }
            NAVI -> {
                // Apple Maps 迷你地图图标
                val u = w / 62f
                cv.save()
                path.reset()
                path.addRoundRect(rect, r, r, Path.Direction.CW)
                cv.clipPath(path)
                paint.shader = null
                paint.color = 0xFFE9F3FF.toInt()
                cv.drawRect(rect, paint)
                paint.color = 0xFF52D67B.toInt()
                cv.drawRect(0f, 16f * u, w, 28f * u, paint)
                paint.color = 0xFFFFD166.toInt()
                cv.drawRect(36f * u, 0f, 50f * u, h, paint)
                stroke.color = Color.WHITE
                stroke.strokeWidth = 7f * u
                cv.drawLine(0f, 40f * u, w, 40f * u, stroke)
                stroke.color = 0xFF007AFF.toInt()
                stroke.strokeWidth = 7f * u
                cv.drawLine(22f * u, 0f, 22f * u, h, stroke)
                paint.color = 0xFF007AFF.toInt()
                cv.drawCircle(22f * u, 36f * u, 11f * u, paint)
                stroke.color = Color.WHITE
                stroke.strokeWidth = 2.5f * u
                cv.drawCircle(22f * u, 36f * u, 11f * u, stroke)
                paint.color = Color.WHITE
                path.reset()
                path.moveTo(22f * u, 29f * u)
                path.lineTo(27f * u, 40f * u)
                path.lineTo(22f * u, 37.5f * u)
                path.lineTo(17f * u, 40f * u)
                path.close()
                cv.drawPath(path, paint)
                cv.restore()
            }
            MEDIA, ALBUM -> {
                val (c1, c2) = if (kind == MEDIA) 0xFFFF5A79.toInt() to 0xFFFA233B.toInt()
                else 0xFFFF6482.toInt() to 0xFFE62445.toInt()
                fillGrad(cv, w, h, r, c1, c2)
                paint.shader = null
                paint.color = Color.WHITE
                path.reset()
                path.moveTo(w * 0.37f, h * 0.29f)
                path.lineTo(w * 0.72f, h * 0.21f)
                path.lineTo(w * 0.72f, h * 0.34f)
                path.lineTo(w * 0.37f, h * 0.42f)
                path.close()
                cv.drawPath(path, paint)
                cv.drawRect(w * 0.37f, h * 0.32f, w * 0.44f, h * 0.69f, paint)
                cv.drawRect(w * 0.65f, h * 0.24f, w * 0.72f, h * 0.63f, paint)
                rect.set(w * 0.24f, h * 0.61f, w * 0.44f, h * 0.77f)
                cv.drawOval(rect, paint)
                rect.set(w * 0.52f, h * 0.55f, w * 0.72f, h * 0.71f)
                cv.drawOval(rect, paint)
            }
            DISPLAY -> {
                fillGrad(cv, w, h, r, 0xFF5E6370.toInt(), 0xFF343844.toInt())
                stroke.color = Color.WHITE
                stroke.strokeWidth = w * 0.068f
                rect.set(w * 0.20f, h * 0.25f, w * 0.80f, h * 0.62f)
                cv.drawRoundRect(rect, w * 0.075f, w * 0.075f, stroke)
                cv.drawLine(w * 0.36f, h * 0.76f, w * 0.64f, h * 0.76f, stroke)
                cv.drawLine(w * 0.50f, h * 0.62f, w * 0.50f, h * 0.76f, stroke)
            }
            SYSTEM -> {
                // Apple 设置 App 同款金属拉丝 8 齿齿轮
                fillGrad(cv, w, h, r, 0xFF989DA8.toInt(), 0xFF636873.toInt())
                val cx = w * 0.5f
                val cy = h * 0.5f
                paint.shader = null
                paint.color = Color.WHITE
                for (i in 0 until 8) {
                    cv.save()
                    cv.rotate(i * 45f, cx, cy)
                    rect.set(cx - w * 0.065f, cy - h * 0.33f, cx + w * 0.065f, cy - h * 0.20f)
                    cv.drawRoundRect(rect, w * 0.03f, w * 0.03f, paint)
                    cv.restore()
                }
                stroke.color = Color.WHITE
                stroke.strokeWidth = w * 0.095f
                cv.drawCircle(cx, cy, w * 0.205f, stroke)
            }
            UPDATE -> {
                fillGrad(cv, w, h, r, 0xFF30D158.toInt(), 0xFF00A86B.toInt())
                stroke.color = Color.WHITE
                stroke.strokeWidth = w * 0.078f
                cv.drawLine(w * 0.50f, h * 0.24f, w * 0.50f, h * 0.61f, stroke)
                path.reset()
                path.moveTo(w * 0.34f, h * 0.47f)
                path.lineTo(w * 0.50f, h * 0.63f)
                path.lineTo(w * 0.66f, h * 0.47f)
                cv.drawPath(path, stroke)
                cv.drawLine(w * 0.27f, h * 0.75f, w * 0.73f, h * 0.75f, stroke)
            }
            else -> {
                // Siri / 诊断极光球
                paint.shader = RadialGradient(
                    w * 0.32f, h * 0.30f, w * 0.85f,
                    intArrayOf(0xFF64D2FF.toInt(), 0xFF0A84FF.toInt(), 0xFF5E5CE6.toInt(), 0xFF1A1038.toInt()),
                    floatArrayOf(0f, 0.35f, 0.70f, 1f),
                    Shader.TileMode.CLAMP,
                )
                cv.drawRoundRect(rect, r, r, paint)
                stroke.color = Color.WHITE
                stroke.strokeWidth = w * 0.078f
                path.reset()
                path.moveTo(w * 0.20f, h * 0.52f)
                path.lineTo(w * 0.34f, h * 0.52f)
                path.lineTo(w * 0.44f, h * 0.28f)
                path.lineTo(w * 0.56f, h * 0.74f)
                path.lineTo(w * 0.66f, h * 0.52f)
                path.lineTo(w * 0.80f, h * 0.52f)
                cv.drawPath(path, stroke)
            }
        }
    }

    private fun fillGrad(cv: Canvas, w: Float, h: Float, r: Float, c1: Int, c2: Int) {
        paint.shader = LinearGradient(0f, 0f, w * 0.55f, h, c1, c2, Shader.TileMode.CLAMP)
        cv.drawRoundRect(rect, r, r, paint)
    }

    companion object {
        const val CARPLAY_OK = 0
        const val CARPLAY_RUN = 1
        const val CARPLAY_IDLE = 2
        const val CARPLAY_FAIL = 3
        const val NAVI = 4
        const val MEDIA = 5
        const val DISPLAY = 6
        const val SYSTEM = 7
        const val UPDATE = 8
        const val DIAG = 9
        const val ALBUM = 10
    }
}

/**
 * 真实 iOS CarPlay 左侧窄 Dock 顶部居中状态组：
 * 大号时间 + 4 格信号 & 5G/2.4G/USB + 绿色电池图标。
 */
class DockHeaderView(ctx: Context) : LinearLayout(ctx) {
    private val clock: TextView
    private val signalIcon: View
    private val modeText: TextView
    private val batteryIcon: View
    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            postDelayed(this, 30_000L)
        }
    }

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        val c = Theme.c
        clock = ctx.label("", 21, c.tx, 600)
        add(clock, WRAP, WRAP, mb = 2)

        val sigRow = ctx.row(5, Gravity.CENTER)
        signalIcon = object : View(ctx) {
            private val p = Paint(Paint.ANTI_ALIAS_FLAG)
            private val r = RectF()
            override fun onDraw(cv: Canvas) {
                val w = width.toFloat()
                val h = height.toFloat()
                if (w <= 0f || h <= 0f) return
                p.color = Theme.c.tx
                val bw = w * 0.17f
                val gap = w * 0.09f
                val heights = floatArrayOf(0.36f, 0.56f, 0.78f, 1.0f)
                for (i in 0..3) {
                    val x = i * (bw + gap)
                    val bh = h * heights[i]
                    r.set(x, h - bh, x + bw, h)
                    cv.drawRoundRect(r, bw * 0.35f, bw * 0.35f, p)
                }
            }
        }
        sigRow.add(signalIcon, 18, 11)
        modeText = sigRow.add(ctx.label("", 13, c.tx, 600))
        add(sigRow, WRAP, WRAP, mb = 5)

        batteryIcon = object : View(ctx) {
            private val p = Paint(Paint.ANTI_ALIAS_FLAG)
            private val st = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
            private val r = RectF()
            override fun onDraw(cv: Canvas) {
                val w = width.toFloat()
                val h = height.toFloat()
                if (w <= 0f || h <= 0f) return
                val d = context.uiScale()
                val bodyW = w - 3.5f * d
                val sw = 1.5f * d
                st.color = Theme.c.tx
                st.strokeWidth = sw
                r.set(sw / 2f, sw / 2f, bodyW - sw / 2f, h - sw / 2f)
                cv.drawRoundRect(r, 4f * d, 4f * d, st)

                p.color = if (Session.state == Session.CONNECTED) Theme.c.ok else Theme.c.tx
                val pad = 2.8f * d
                r.set(pad, pad, pad + (bodyW - pad * 2f) * 0.76f, h - pad)
                cv.drawRoundRect(r, 2f * d, 2f * d, p)

                p.color = Theme.c.tx
                p.alpha = 180
                r.set(bodyW + 1f * d, h * 0.30f, w, h * 0.70f)
                cv.drawRoundRect(r, 1.2f * d, 1.2f * d, p)
                p.alpha = 255
            }
        }
        add(batteryIcon, 32, 14)
        refresh()
    }

    fun refresh() {
        val cal = Calendar.getInstance()
        val hh = cal.get(Calendar.HOUR_OF_DAY)
        val mm = cal.get(Calendar.MINUTE)
        clock.text = (if (hh < 10) "0" else "") + hh + ":" + (if (mm < 10) "0" else "") + mm
        modeText.text = if (Session.wired) "USB" else if (Prefs[Prefs.BAND] == 0) "5G" else "2.4G"
        signalIcon.invalidate()
        batteryIcon.invalidate()
    }

    private fun syncTicker() {
        removeCallbacks(ticker)
        if (isAttachedToWindow && windowVisibility == VISIBLE && isShown) {
            ticker.run()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncTicker()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncTicker()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        syncTicker()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(ticker)
        super.onDetachedFromWindow()
    }
}

/**
 * 真实 iOS CarPlay 左下角经典分屏 / 九宫格切换键：
 * 在首页时显示九宫格（点击进入全屏投屏）；在二级页时显示 CarPlay 分屏图标（点击返回首页仪表盘）。
 */
class CarPlayGridIcon(ctx: Context) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()
    var showSplit: Boolean = false
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
        }

    override fun onDraw(cv: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val s = minOf(w, h)
        p.color = Theme.c.tx
        if (showSplit) {
            // 经典 iOS CarPlay Dashboard 分屏图标（左大矩形 + 右上/右下两小矩形）
            val gap = s * 0.10f
            val rad = s * 0.13f
            val leftW = s * 0.48f
            val rightX = leftW + gap
            val rightW = s - rightX
            val halfH = (s - gap) / 2f
            r.set(0f, 0f, leftW, s)
            cv.drawRoundRect(r, rad, rad, p)
            r.set(rightX, 0f, s, halfH)
            cv.drawRoundRect(r, rad, rad, p)
            r.set(rightX, halfH + gap, s, s)
            cv.drawRoundRect(r, rad, rad, p)
        } else {
            val cell = s * 0.24f
            val gap = s * 0.12f
            val total = cell * 3f + gap * 2f
            val x0 = (w - total) / 2f
            val y0 = (h - total) / 2f
            val rad = cell * 0.30f
            for (row in 0..2) {
                for (col in 0..2) {
                    val x = x0 + col * (cell + gap)
                    val y = y0 + row * (cell + gap)
                    r.set(x, y, x + cell, y + cell)
                    cv.drawRoundRect(r, rad, rad, p)
                }
            }
        }
    }
}

/** 昼夜圆形切换图标（黑夜时显暖橙太阳，白天时显苹果蓝弯月）。 */
class LookModeIcon(ctx: Context) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val st = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val path = Path()

    override fun onDraw(cv: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w / 2f
        val cy = h / 2f
        val u = minOf(w, h) / 24f
        if (Theme.c.isNight) {
            st.color = 0xFFFFB340.toInt()
            st.strokeWidth = 2.1f * u
            cv.drawCircle(cx, cy, 4.2f * u, st)
            for (i in 0 until 8) {
                val rad = Math.toRadians(i * 45.0)
                val x1 = cx + (7.2f * u * cos(rad)).toFloat()
                val y1 = cy + (7.2f * u * sin(rad)).toFloat()
                val x2 = cx + (9.6f * u * cos(rad)).toFloat()
                val y2 = cy + (9.6f * u * sin(rad)).toFloat()
                cv.drawLine(x1, y1, x2, y2, st)
            }
        } else {
            p.color = Theme.c.ac
            path.reset()
            path.addCircle(cx, cy, 7.6f * u, Path.Direction.CW)
            val cut = Path()
            cut.addCircle(cx + 3.6f * u, cy - 2.6f * u, 6.4f * u, Path.Direction.CW)
            path.op(cut, Path.Op.DIFFERENCE)
            cv.drawPath(path, p)
        }
    }
}

/** 实心 Apple 风格媒体播放/暂停/切歌矢量图标。 */
class SolidMediaGlyph(ctx: Context, var kind: Int) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val r = RectF()

    override fun onDraw(cv: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val u = minOf(w, h) / 24f
        p.color = Theme.c.tx
        when (kind) {
            PREV -> {
                r.set(4.5f * u, 5.5f * u, 7.2f * u, 18.5f * u)
                cv.drawRoundRect(r, 1.2f * u, 1.2f * u, p)
                path.reset()
                path.moveTo(8.4f * u, 12f * u)
                path.lineTo(19f * u, 5.4f * u)
                path.lineTo(19f * u, 18.6f * u)
                path.close()
                cv.drawPath(path, p)
            }
            NEXT -> {
                path.reset()
                path.moveTo(15.6f * u, 12f * u)
                path.lineTo(5f * u, 5.4f * u)
                path.lineTo(5f * u, 18.6f * u)
                path.close()
                cv.drawPath(path, p)
                r.set(16.8f * u, 5.5f * u, 19.5f * u, 18.5f * u)
                cv.drawRoundRect(r, 1.2f * u, 1.2f * u, p)
            }
            PAUSE -> {
                r.set(6.2f * u, 4.8f * u, 10.4f * u, 19.2f * u)
                cv.drawRoundRect(r, 1.4f * u, 1.4f * u, p)
                r.set(13.6f * u, 4.8f * u, 17.8f * u, 19.2f * u)
                cv.drawRoundRect(r, 1.4f * u, 1.4f * u, p)
            }
            else -> {
                path.reset()
                path.moveTo(7.5f * u, 4.6f * u)
                path.lineTo(19.6f * u, 12f * u)
                path.lineTo(7.5f * u, 19.4f * u)
                path.close()
                cv.drawPath(path, p)
            }
        }
    }

    companion object {
        const val PREV = 0
        const val NEXT = 1
        const val PLAY = 2
        const val PAUSE = 3
    }
}

/** Now Playing 右上精致 4 条苹果律动频谱装饰。 */
class MiniEqBarsView(ctx: Context) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()
    var active: Boolean = false
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
        }

    override fun onDraw(cv: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val bars = if (active) floatArrayOf(0.55f, 1.0f, 0.72f, 0.42f) else floatArrayOf(0.28f, 0.36f, 0.28f, 0.24f)
        val bw = w * 0.16f
        val gap = (w - bw * 4f) / 3f
        p.color = if (active) 0xFFFF375F.toInt() else Theme.c.off
        for (i in bars.indices) {
            val x = i * (bw + gap)
            val bh = h * bars[i]
            r.set(x, h - bh, x + bw, h)
            cv.drawRoundRect(r, bw / 2f, bw / 2f, p)
        }
    }
}

/**
 * 显示页顶部：纯 Canvas 16:9 CarPlay 画面实时预览。
 */
class CarPlayPreviewView(ctx: Context) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val st = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val tx = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val r = RectF()

    override fun onDraw(cv: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val s = w / 680f
        val look = Prefs[Prefs.CAR_LOOK]
        val darkCar = look == 2 || (look == 0 && Theme.c.isNight)
        val dockBottom = Prefs.on(Prefs.DOCK)
        val uiScale = floatArrayOf(0.88f, 1.0f, 1.14f)[(Prefs[Prefs.UI_SIZE] - 1).coerceIn(0, 2)]
        val topPad = if (Prefs.on(Prefs.TOP_BAR)) 34f * s else 0f
        val botPad = if (Prefs.on(Prefs.BOTTOM_BAR)) 28f * s else 0f

        cv.save()
        r.set(0f, 0f, w, h)
        path.reset()
        path.addRoundRect(r, context.dpf(14f), context.dpf(14f), Path.Direction.CW)
        cv.clipPath(path)

        p.color = if (darkCar) 0xFF0C0E14.toInt() else 0xFFE9EDF3.toInt()
        cv.drawRect(0f, 0f, w, h, p)

        val dockW = if (dockBottom) 0f else 84f * s
        val dockH = if (dockBottom) 62f * s else 0f
        val x0 = dockW
        val y0 = topPad
        val cw = w - dockW
        val ch = h - topPad - botPad - dockH

        val mx = x0 + 18f * s
        val my = y0 + 18f * s
        val mw = cw * 0.56f - 24f * s
        val mh = ch - 36f * s
        val cardR = 18f * s
        p.color = if (darkCar) 0xFF1C1E26.toInt() else 0xFFF8F9FB.toInt()
        r.set(mx, my, mx + mw, my + mh)
        cv.drawRoundRect(r, cardR, cardR, p)

        cv.save()
        path.reset()
        path.addRoundRect(r, cardR, cardR, Path.Direction.CW)
        cv.clipPath(path)
        st.color = if (darkCar) 0xFF2B2E3B.toInt() else 0xFFDDE3EC.toInt()
        st.strokeWidth = 10f * s
        cv.drawLine(mx + mw * 0.25f, my, mx + mw * 0.25f, my + mh, st)
        cv.drawLine(mx, my + mh * 0.62f, mx + mw, my + mh * 0.62f, st)
        cv.drawLine(mx + mw * 0.72f, my, mx + mw * 0.72f, my + mh, st)

        st.color = 0xFF30D158.toInt()
        st.strokeWidth = 12f * s
        path.reset()
        path.moveTo(mx + mw * 0.25f, my + mh)
        path.lineTo(mx + mw * 0.25f, my + mh * 0.62f)
        path.lineTo(mx + mw * 0.72f, my + mh * 0.62f)
        path.lineTo(mx + mw * 0.72f, my)
        cv.drawPath(path, st)

        val cxp = mx + mw * 0.45f
        val cyp = my + mh * 0.62f
        p.color = 0xFF30D158.toInt()
        cv.drawCircle(cxp, cyp, 11f * s, p)
        st.color = Color.WHITE
        st.strokeWidth = 4f * s
        cv.drawCircle(cxp, cyp, 11f * s, st)
        cv.restore()

        val rx = mx + mw + 16f * s
        val rw = cw - mw - 52f * s
        val cardBg = if (darkCar) 0xFF1C1D22.toInt() else Color.WHITE
        val cardTx = if (darkCar) 0xFFF5F5F7.toInt() else 0xFF1C1C1E.toInt()
        val cardMu = if (darkCar) 0xFF98989F.toInt() else 0xFF636366.toInt()

        val topH = mh * 0.48f - 8f * s
        p.color = cardBg
        r.set(rx, my, rx + rw, my + topH)
        cv.drawRoundRect(r, cardR, cardR, p)
        p.color = 0xFF34C759.toInt()
        val badgeS = 44f * s * uiScale
        r.set(rx + 16f * s, my + 16f * s, rx + 16f * s + badgeS, my + 16f * s + badgeS)
        cv.drawRoundRect(r, 12f * s, 12f * s, p)
        tx.color = Color.WHITE
        tx.textSize = 24f * s * uiScale
        tx.typeface = weight(600)
        tx.textAlign = Paint.Align.CENTER
        cv.drawText("↱", r.centerX(), r.centerY() + 8f * s * uiScale, tx)
        tx.textAlign = Paint.Align.LEFT
        tx.color = cardTx
        tx.textSize = 25f * s * uiScale
        cv.drawText("300m", rx + 26f * s + badgeS, my + 46f * s * uiScale, tx)
        tx.color = cardMu
        tx.textSize = 16f * s * uiScale
        tx.typeface = weight(500)
        cv.drawText("天河路 · 12 分钟", rx + 16f * s, my + topH - 16f * s, tx)

        val by = my + mh * 0.48f + 8f * s
        val bh = mh * 0.52f - 8f * s
        p.color = cardBg
        r.set(rx, by, rx + rw, by + bh)
        cv.drawRoundRect(r, cardR, cardR, p)
        p.color = 0xFFFA233B.toInt()
        val artS = 40f * s * uiScale
        r.set(rx + 16f * s, by + 16f * s, rx + 16f * s + artS, by + 16f * s + artS)
        cv.drawRoundRect(r, 10f * s, 10f * s, p)
        tx.color = cardTx
        tx.textSize = 22f * s * uiScale
        tx.typeface = weight(600)
        cv.drawText("晴天", rx + 26f * s + artS, by + 37f * s * uiScale, tx)
        tx.color = cardMu
        tx.textSize = 15f * s * uiScale
        tx.typeface = weight(400)
        cv.drawText("周杰伦", rx + 26f * s + artS, by + 58f * s * uiScale, tx)
        p.color = if (darkCar) 0xFF2C2D35.toInt() else 0xFFE5E8EE.toInt()
        r.set(rx + 16f * s, by + bh - 22f * s, rx + rw - 16f * s, by + bh - 15f * s)
        cv.drawRoundRect(r, 4f * s, 4f * s, p)
        p.color = 0xFFFA233B.toInt()
        r.set(rx + 16f * s, by + bh - 22f * s, rx + 16f * s + (rw - 32f * s) * 0.45f, by + bh - 15f * s)
        cv.drawRoundRect(r, 4f * s, 4f * s, p)

        p.color = if (darkCar) 0xFF14151B.toInt() else 0xFFF5F6F8.toInt()
        val dockColors = intArrayOf(0xFF30D158.toInt(), 0xFFFA233B.toInt(), 0xFF636874.toInt(), 0xFF8E8E93.toInt())
        if (!dockBottom) {
            cv.drawRect(0f, topPad, dockW, h - botPad, p)
            tx.color = cardTx
            tx.textSize = 18f * s
            tx.typeface = weight(600)
            tx.textAlign = Paint.Align.CENTER
            cv.drawText("15:24", dockW / 2f, topPad + 30f * s, tx)
            for (i in dockColors.indices) {
                p.color = dockColors[i]
                r.set(dockW / 2f - 20f * s, topPad + 52f * s + i * 56f * s, dockW / 2f + 20f * s, topPad + 92f * s + i * 56f * s)
                cv.drawRoundRect(r, 10f * s, 10f * s, p)
            }
        } else {
            val dy = h - botPad - dockH
            cv.drawRect(0f, dy, w, h - botPad, p)
            for (i in dockColors.indices) {
                p.color = dockColors[i]
                val ix = w / 2f - 118f * s + i * 64f * s
                r.set(ix, dy + 11f * s, ix + 40f * s, dy + 51f * s)
                cv.drawRoundRect(r, 10f * s, 10f * s, p)
            }
        }

        if (Prefs.on(Prefs.TOP_BAR)) {
            p.color = 0xD1000000.toInt()
            cv.drawRect(0f, 0f, w, topPad, p)
            tx.color = Color.WHITE
            tx.textSize = 16f * s
            tx.textAlign = Paint.Align.LEFT
            cv.drawText("15:24  TOYOTA", 14f * s, 23f * s, tx)
            tx.textAlign = Paint.Align.RIGHT
            cv.drawText("A/C 23.5°C  5G", w - 14f * s, 23f * s, tx)
        }
        if (Prefs.on(Prefs.BOTTOM_BAR)) {
            p.color = 0xB8000000.toInt()
            cv.drawRect(0f, h - botPad, w, h, p)
            p.color = 0x99FFFFFF.toInt()
            r.set(w / 2f - 48f * s, h - botPad + 11f * s, w / 2f + 48f * s, h - botPad + 16f * s)
            cv.drawRoundRect(r, 3f * s, 3f * s, p)
        }
        cv.restore()
    }
}

/**
 * 导航页顶部：纯 Canvas 凯美瑞风挡 HUD + 原车仪表实时预览。
 */
class ClusterPreviewView(ctx: Context) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val st = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val tx = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val r = RectF()

    override fun onDraw(cv: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val s = w / 2064f
        val rad = context.dpf(22f)

        cv.save()
        r.set(0f, 0f, w, h)
        path.reset()
        path.addRoundRect(r, rad, rad, Path.Direction.CW)
        cv.clipPath(path)

        p.shader = LinearGradient(0f, 0f, w, h, intArrayOf(0xFF0E1016.toInt(), 0xFF171A24.toInt(), 0xFF0E1016.toInt()), null, Shader.TileMode.CLAMP)
        cv.drawRect(0f, 0f, w, h, p)
        p.shader = null

        val hudOn = Prefs.on(Prefs.HUD)
        val hudAlpha = if (hudOn) 255 else 72

        val roadCx = 186f * s
        val horizonY = 86f * s
        st.color = 0x5930D158
        st.alpha = (89 * hudAlpha) / 255
        st.strokeWidth = 3f * s
        cv.drawLine(roadCx - 28f * s, horizonY, roadCx - 122f * s, h - 18f * s, st)
        cv.drawLine(roadCx + 28f * s, horizonY, roadCx + 122f * s, h - 18f * s, st)

        st.color = 0xFFA7F3D0.toInt()
        st.alpha = hudAlpha
        st.strokeWidth = 4f * s
        for (k in 0..3) {
            val y1 = horizonY + (h - 18f * s - horizonY) * (k * 0.25f + 0.06f)
            val y2 = y1 + (h - 18f * s - horizonY) * 0.12f
            cv.drawLine(roadCx, y1, roadCx, y2, st)
        }

        st.color = 0xFF30D158.toInt()
        st.alpha = hudAlpha
        st.strokeWidth = 16f * s
        val ax = roadCx
        val ay = h * 0.52f
        path.reset()
        path.moveTo(ax - 18f * s, ay + 58f * s)
        path.lineTo(ax - 18f * s, ay - 10f * s)
        path.quadTo(ax - 18f * s, ay - 38f * s, ax + 16f * s, ay - 38f * s)
        path.lineTo(ax + 52f * s, ay - 38f * s)
        cv.drawPath(path, st)
        path.reset()
        path.moveTo(ax + 28f * s, ay - 60f * s)
        path.lineTo(ax + 56f * s, ay - 38f * s)
        path.lineTo(ax + 28f * s, ay - 16f * s)
        cv.drawPath(path, st)

        tx.textAlign = Paint.Align.LEFT
        tx.color = 0xFF30D158.toInt()
        tx.alpha = hudAlpha
        tx.textSize = 24f * s
        tx.typeface = weight(600)
        cv.drawText(if (Prefs.on(Prefs.HUD_ALWAYS)) "HUD 全程常驻" else "HUD 按车速动态提前", 350f * s, 52f * s, tx)

        tx.color = 0xFFF5F5F7.toInt()
        tx.alpha = hudAlpha
        tx.textSize = 64f * s
        tx.typeface = weight(600)
        cv.drawText("300 米", 350f * s, 130f * s, tx)

        tx.color = 0xFFA1A1AA.toInt()
        tx.alpha = hudAlpha
        tx.textSize = 28f * s
        tx.typeface = weight(500)
        cv.drawText("右转进入 天河路", 350f * s, 182f * s, tx)

        if (Prefs.on(Prefs.COMPASS)) {
            val bx = 350f * s
            val by = 228f * s
            val bw = 530f * s
            val bh = 52f * s
            p.color = 0xFF1F222C.toInt()
            p.alpha = hudAlpha
            r.set(bx, by, bx + bw, by + bh)
            cv.drawRoundRect(r, 14f * s, 14f * s, p)
            st.color = 0xFF323644.toInt()
            st.alpha = hudAlpha
            st.strokeWidth = 2f * s
            cv.drawRoundRect(r, 14f * s, 14f * s, st)

            val dirs = arrayOf("NW", "N", "NE", "E", "SE")
            tx.textAlign = Paint.Align.CENTER
            tx.textSize = 19f * s
            tx.typeface = weight(600)
            for (i in 0..16) {
                val px = bx + 28f * s + i * (bw - 56f * s) / 16f
                val major = i % 4 == 0
                p.color = if (major) 0xFFE5E7EB.toInt() else 0xFF5A5F72.toInt()
                p.alpha = hudAlpha
                cv.drawRect(px - 1f * s, by + (if (major) 6f else 14f) * s, px + 1f * s, by + (if (major) 20f else 22f) * s, p)
                if (major) {
                    tx.color = 0xFFE5E7EB.toInt()
                    tx.alpha = hudAlpha
                    cv.drawText(dirs[i / 4], px, by + 42f * s, tx)
                }
            }
            p.color = 0xFF30D158.toInt()
            p.alpha = hudAlpha
            path.reset()
            path.moveTo(bx + bw / 2f, by - 2f * s)
            path.lineTo(bx + bw / 2f - 8f * s, by - 12f * s)
            path.lineTo(bx + bw / 2f + 8f * s, by - 12f * s)
            path.close()
            cv.drawPath(path, p)
        }

        p.color = 0xFF2D303C.toInt()
        p.alpha = 255
        cv.drawRect(986f * s, 32f * s, 988f * s, h - 32f * s, p)

        val meterAlpha = if (Prefs.on(Prefs.METER_TRACK)) 255 else 72
        val rx = 1046f * s
        tx.textAlign = Paint.Align.LEFT
        tx.color = 0xFFD1D5DB.toInt()
        tx.alpha = meterAlpha
        tx.textSize = 24f * s
        tx.typeface = weight(600)
        cv.drawText(
            if (Prefs.on(Prefs.METER_NAME)) "CarPlay 音源 · 图标 #${Prefs[Prefs.METER_ICON]}" else "原厂爱趣听音源",
            rx,
            52f * s,
            tx,
        )

        val bars = floatArrayOf(0.45f, 0.82f, 0.60f, 0.96f, 0.72f, 0.50f, 0.88f, 0.64f, 0.40f, 0.76f)
        for (i in bars.indices) {
            val bh = bars[i] * 102f * s
            val yTop = 204f * s - bh
            p.shader = LinearGradient(0f, yTop, 0f, 204f * s, intArrayOf(0xFFFF6482.toInt(), 0xFFFA2D48.toInt(), 0xFF9F1239.toInt()), null, Shader.TileMode.CLAMP)
            p.alpha = meterAlpha
            r.set(rx + i * 20f * s, yTop, rx + i * 20f * s + 12f * s, 204f * s)
            cv.drawRoundRect(r, 6f * s, 6f * s, p)
        }
        p.shader = null

        val txX = rx + 236f * s
        val song = Car.title.ifEmpty { if (Prefs.on(Prefs.METER_LYRICS)) "刮风这天 我试过握着你手" else "晴天" }
        val singer = Car.artist.ifEmpty { "周杰伦" }
        tx.color = 0xFFF5F5F7.toInt()
        tx.alpha = meterAlpha
        tx.textSize = 36f * s
        tx.typeface = weight(600)
        cv.drawText(song, txX, 130f * s, tx)

        tx.color = 0xFFA1A1AA.toInt()
        tx.alpha = meterAlpha
        tx.textSize = 27f * s
        tx.typeface = weight(500)
        cv.drawText(singer, txX, 180f * s, tx)

        tx.color = if (Prefs.on(Prefs.METER_NAME)) 0xFF30D158.toInt() else 0xFF6E6E73.toInt()
        tx.alpha = meterAlpha
        tx.textSize = 22f * s
        tx.typeface = weight(600)
        cv.drawText(
            if (Prefs.on(Prefs.METER_NAME)) "专辑 · ${Car.album.ifEmpty { "叶惠美" }}（第三行已开启）" else "打开「仪表音源名」可解锁专辑行",
            txX,
            226f * s,
            tx,
        )

        p.color = 0xFF2D303C.toInt()
        p.alpha = meterAlpha
        r.set(rx, 266f * s, rx + 920f * s, 274f * s)
        cv.drawRoundRect(r, 4f * s, 4f * s, p)
        p.color = 0xFFF5F5F7.toInt()
        p.alpha = meterAlpha
        r.set(rx, 266f * s, rx + 360f * s, 274f * s)
        cv.drawRoundRect(r, 4f * s, 4f * s, p)
        cv.restore()
    }
}
