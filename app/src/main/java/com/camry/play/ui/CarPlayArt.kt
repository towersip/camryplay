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
import com.camry.play.Session
import java.util.Calendar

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
 * 首页 CarPlay Hero 横幅右侧的纯 Canvas 凯美瑞车头剪影 + 柔光斜带 + LED 日行大灯。
 * 零图片资源、零高斯模糊，按设计稿 2064×304 比例自适应绘制，i.MX6 流畅渲染。
 */
class HeroCarView(ctx: Context) : View(ctx) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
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
        val corner = 24f * resources.displayMetrics.density

        cv.save()
        rect.set(0f, 0f, w, h)
        path.reset()
        path.addRoundRect(rect, corner, corner, Path.Direction.CW)
        cv.clipPath(path)

        // 1) 右侧柔光流光斜带
        path.reset()
        path.moveTo(w * 0.50f, h)
        path.quadTo(w * 0.68f, h * 0.16f, w, h * 0.04f)
        path.lineTo(w, h)
        path.close()
        paint.shader = LinearGradient(
            w * 0.45f, 0f, w, h,
            intArrayOf(
                if (night) 0x001C82FF else 0x0082B8FF,
                if (night) 0x281C82FF else 0x4796C6FF,
                if (night) 0x385E5CE6 else 0x5CB0D4FF,
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        cv.drawPath(path, paint)

        // 2) 凯美瑞正面轮廓（以高度 h 为基准按设计稿比例缩放，锚定右侧）
        val s = h / 304f
        val cx = w - 310f * s

        // 后视镜
        paint.shader = null
        paint.color = if (night) 0xFF283F6B.toInt() else 0xFF96B3E0.toInt()
        rect.set(cx - 216f * s, 128f * s, cx - 174f * s, 150f * s)
        cv.drawRoundRect(rect, 10f * s, 10f * s, paint)
        rect.set(cx + 174f * s, 128f * s, cx + 216f * s, 150f * s)
        cv.drawRoundRect(rect, 10f * s, 10f * s, paint)

        // 车身上轮廓（流畅轿跑弧线）
        path.reset()
        path.moveTo(cx - 236f * s, h)
        path.lineTo(cx - 232f * s, 198f * s)
        path.quadTo(cx - 224f * s, 160f * s, cx - 178f * s, 148f * s)
        path.lineTo(cx - 144f * s, 86f * s)
        path.quadTo(cx - 120f * s, 56f * s, cx, 54f * s)
        path.quadTo(cx + 120f * s, 56f * s, cx + 144f * s, 86f * s)
        path.lineTo(cx + 178f * s, 148f * s)
        path.quadTo(cx + 224f * s, 160f * s, cx + 232f * s, 198f * s)
        path.lineTo(cx + 236f * s, h)
        path.close()
        paint.shader = LinearGradient(
            cx, 54f * s, cx, h,
            if (night) intArrayOf(0xFF304978.toInt(), 0xFF1D3056.toInt(), 0xFF12203B.toInt())
            else intArrayOf(0xFF9FBBE6.toInt(), 0xFFB4CCF0.toInt(), 0xFF8FAFE0.toInt()),
            floatArrayOf(0f, 0.48f, 1f),
            Shader.TileMode.CLAMP,
        )
        cv.drawPath(path, paint)

        // 前挡风玻璃反光面
        path.reset()
        path.moveTo(cx - 148f * s, 144f * s)
        path.lineTo(cx - 118f * s, 86f * s)
        path.quadTo(cx, 72f * s, cx + 118f * s, 86f * s)
        path.lineTo(cx + 148f * s, 144f * s)
        path.quadTo(cx, 134f * s, cx - 148f * s, 144f * s)
        path.close()
        paint.shader = LinearGradient(
            cx - 120f * s, 66f * s, cx + 120f * s, 146f * s,
            if (night) 0xFF0B1324.toInt() else 0xFF7393C7.toInt(),
            if (night) 0xFF162544.toInt() else 0xFF98B6E4.toInt(),
            Shader.TileMode.CLAMP,
        )
        cv.drawPath(path, paint)

        // 八代凯美瑞特征 V 形机盖筋线
        stroke.color = if (night) 0x4082B9FF else 0x8CFFFFFF.toInt()
        stroke.strokeWidth = maxOf(1.5f, 2.8f * s)
        path.reset()
        path.moveTo(cx - 142f * s, 154f * s)
        path.quadTo(cx - 86f * s, 190f * s, cx - 44f * s, 212f * s)
        path.moveTo(cx + 142f * s, 154f * s)
        path.quadTo(cx + 86f * s, 190f * s, cx + 44f * s, 212f * s)
        cv.drawPath(path, stroke)

        // 下进气格栅
        paint.shader = null
        paint.color = if (night) 0xB8070D1A.toInt() else 0x575A7AAF
        path.reset()
        path.moveTo(cx - 150f * s, 248f * s)
        path.quadTo(cx, 236f * s, cx + 150f * s, 248f * s)
        path.lineTo(cx + 168f * s, h)
        path.lineTo(cx - 168f * s, h)
        path.close()
        cv.drawPath(path, paint)

        // 犀利 LED 日行灯带 + 径向柔光晕
        val failed = connState == Session.FAILED
        val connected = connState == Session.CONNECTED
        val connecting = connState == Session.CONNECTING
        val haloCenter = when {
            failed -> 0x52FF453A
            connected -> if (night) 0x6B64D2FF else 0xC8FFFFFF.toInt()
            connecting -> 0x802684FF.toInt()
            else -> if (night) 0x3864D2FF else 0x70FFFFFF
        }
        val bladeColor = when {
            failed -> 0xE0FF524A.toInt()
            connected -> Color.WHITE
            connecting -> 0xFFEAF4FF.toInt()
            else -> if (night) 0x99DDEEFF.toInt() else 0xCCFFFFFF.toInt()
        }

        for (side in intArrayOf(-1, 1)) {
            val lx = cx + side * 158f * s
            val ly = 204f * s
            paint.shader = RadialGradient(lx, ly, 62f * s, haloCenter, 0x00FFFFFF, Shader.TileMode.CLAMP)
            cv.drawCircle(lx, ly, 62f * s, paint)

            paint.shader = null
            paint.color = bladeColor
            path.reset()
            path.moveTo(cx + side * 116f * s, 212f * s)
            path.quadTo(cx + side * 164f * s, 206f * s, cx + side * 206f * s, 188f * s)
            path.lineTo(cx + side * 200f * s, 206f * s)
            path.quadTo(cx + side * 156f * s, 222f * s, cx + side * 118f * s, 220f * s)
            path.close()
            cv.drawPath(path, paint)
        }
        cv.restore()
    }
}

/**
 * iOS CarPlay 风格圆润 Squircle 图标徽章（纯 Canvas 矢量绘制，零外部图片依赖）。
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
        val r = minOf(w, h) * 0.25f
        rect.set(0f, 0f, w, h)

        when (kind) {
            CARPLAY_OK, CARPLAY_RUN, CARPLAY_IDLE, CARPLAY_FAIL -> {
                val (c1, c2) = when (kind) {
                    CARPLAY_OK -> 0xFF38E56B.toInt() to 0xFF14BD46.toInt()
                    CARPLAY_RUN -> 0xFF4FA8FF.toInt() to 0xFF156BFF.toInt()
                    CARPLAY_FAIL -> 0xFFFF655C.toInt() to 0xFFE62E25.toInt()
                    else -> 0xFF94A3B8.toInt() to 0xFF64748B.toInt()
                }
                fillGrad(cv, w, h, r, c1, c2)
                // CarPlay 标志性 C 弧 + 播放三角
                stroke.color = Color.WHITE
                stroke.strokeWidth = w * 0.088f
                val arc = RectF(w * 0.21f, h * 0.21f, w * 0.79f, h * 0.79f)
                cv.drawArc(arc, 42f, 276f, false, stroke)
                paint.shader = null
                paint.color = Color.WHITE
                path.reset()
                path.moveTo(w * 0.45f, h * 0.35f)
                path.lineTo(w * 0.71f, h * 0.50f)
                path.lineTo(w * 0.45f, h * 0.65f)
                path.close()
                cv.drawPath(path, paint)
            }
            NAVI -> {
                // Apple Maps 迷你地图圆角块
                cv.save()
                path.reset()
                path.addRoundRect(rect, r, r, Path.Direction.CW)
                cv.clipPath(path)
                paint.shader = null
                paint.color = 0xFFE9F3FF.toInt()
                cv.drawRect(rect, paint)
                paint.color = 0xFF52D67B.toInt()
                cv.drawRect(0f, h * 0.24f, w, h * 0.44f, paint)
                paint.color = 0xFFFFD166.toInt()
                cv.drawRect(w * 0.58f, 0f, w * 0.80f, h, paint)
                stroke.color = Color.WHITE
                stroke.strokeWidth = h * 0.11f
                cv.drawLine(0f, h * 0.64f, w, h * 0.64f, stroke)
                stroke.color = 0xFF2684FF.toInt()
                stroke.strokeWidth = w * 0.11f
                cv.drawLine(w * 0.35f, 0f, w * 0.35f, h, stroke)
                paint.color = 0xFF2684FF.toInt()
                cv.drawCircle(w * 0.35f, h * 0.58f, w * 0.20f, paint)
                stroke.color = Color.WHITE
                stroke.strokeWidth = w * 0.045f
                cv.drawCircle(w * 0.35f, h * 0.58f, w * 0.20f, stroke)
                paint.color = Color.WHITE
                path.reset()
                path.moveTo(w * 0.35f, h * 0.46f)
                path.lineTo(w * 0.44f, h * 0.65f)
                path.lineTo(w * 0.35f, h * 0.60f)
                path.lineTo(w * 0.26f, h * 0.65f)
                path.close()
                cv.drawPath(path, paint)
                cv.restore()
            }
            MEDIA, ALBUM -> {
                val (c1, c2) = if (kind == MEDIA) 0xFFFF5A79.toInt() to 0xFFFA233B.toInt()
                else 0xFF2B6CB0.toInt() to 0xFF63B3ED.toInt()
                fillGrad(cv, w, h, r, c1, c2)
                paint.shader = null
                paint.color = Color.WHITE
                stroke.color = Color.WHITE
                stroke.strokeWidth = w * 0.085f
                cv.drawLine(w * 0.39f, h * 0.68f, w * 0.39f, h * 0.30f, stroke)
                cv.drawLine(w * 0.68f, h * 0.62f, w * 0.68f, h * 0.25f, stroke)
                cv.drawLine(w * 0.39f, h * 0.31f, w * 0.68f, h * 0.25f, stroke)
                cv.drawCircle(w * 0.32f, h * 0.69f, w * 0.095f, paint)
                cv.drawCircle(w * 0.61f, h * 0.63f, w * 0.095f, paint)
            }
            DISPLAY -> {
                fillGrad(cv, w, h, r, 0xFF38A2FF.toInt(), 0xFF156BFF.toInt())
                stroke.color = Color.WHITE
                stroke.strokeWidth = w * 0.075f
                rect.set(w * 0.21f, h * 0.25f, w * 0.79f, h * 0.63f)
                cv.drawRoundRect(rect, w * 0.08f, w * 0.08f, stroke)
                cv.drawLine(w * 0.36f, h * 0.76f, w * 0.64f, h * 0.76f, stroke)
                cv.drawLine(w * 0.50f, h * 0.63f, w * 0.50f, h * 0.76f, stroke)
            }
            SYSTEM -> {
                fillGrad(cv, w, h, r, 0xFFA4ABB8.toInt(), 0xFF6E7685.toInt())
                stroke.color = Color.WHITE
                stroke.strokeWidth = w * 0.075f
                cv.drawCircle(w * 0.50f, h * 0.50f, w * 0.14f, stroke)
                cv.drawCircle(w * 0.50f, h * 0.50f, w * 0.28f, stroke)
            }
            UPDATE -> {
                fillGrad(cv, w, h, r, 0xFF2DD4BF.toInt(), 0xFF0284C7.toInt())
                stroke.color = Color.WHITE
                stroke.strokeWidth = w * 0.085f
                cv.drawLine(w * 0.50f, h * 0.24f, w * 0.50f, h * 0.62f, stroke)
                path.reset()
                path.moveTo(w * 0.34f, h * 0.48f)
                path.lineTo(w * 0.50f, h * 0.64f)
                path.lineTo(w * 0.66f, h * 0.48f)
                cv.drawPath(path, stroke)
                cv.drawLine(w * 0.28f, h * 0.76f, w * 0.72f, h * 0.76f, stroke)
            }
            else -> {
                // DIAG：极光球脉冲图标
                paint.shader = RadialGradient(
                    w * 0.32f, h * 0.30f, w * 0.85f,
                    intArrayOf(0xFF64D2FF.toInt(), 0xFF2684FF.toInt(), 0xFF6E48FF.toInt(), 0xFF131836.toInt()),
                    floatArrayOf(0f, 0.35f, 0.70f, 1f),
                    Shader.TileMode.CLAMP,
                )
                cv.drawRoundRect(rect, r, r, paint)
                stroke.color = Color.WHITE
                stroke.strokeWidth = w * 0.085f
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
        paint.shader = LinearGradient(0f, 0f, w * 0.6f, h, c1, c2, Shader.TileMode.CLAMP)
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
 * 左侧 CarPlay 窄 Dock 顶部时钟 + 信号/通道状态条（纯原生 View，无定时泄漏）。
 */
class DockHeaderView(ctx: Context) : LinearLayout(ctx) {
    private val clock: TextView
    private val modeBadge: TextView
    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            postDelayed(this, 30_000L)
        }
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val c = Theme.c
        clock = ctx.label("", 26, c.tx, 600)
        modeBadge = ctx.label("", 15, c.selTx, 600).apply {
            background = box(c.sel, ctx.dp(10).toFloat())
            setPadding(ctx.dp(10), ctx.dp(4), ctx.dp(10), ctx.dp(4))
        }
        add(clock, 0, WRAP, 1f)
        add(modeBadge)
        refresh()
    }

    fun refresh() {
        val cal = Calendar.getInstance()
        val hh = cal.get(Calendar.HOUR_OF_DAY)
        val mm = cal.get(Calendar.MINUTE)
        clock.text = (if (hh < 10) "0" else "") + hh + ":" + (if (mm < 10) "0" else "") + mm
        modeBadge.text = if (Session.wired) "USB" else "5G"
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ticker.run()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(ticker)
        super.onDetachedFromWindow()
    }
}
