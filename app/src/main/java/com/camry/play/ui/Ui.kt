package com.camry.play.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.camry.play.Pref
import com.camry.play.Prefs
import com.camry.play.R

// 界面全部用代码搭原生 View，不走 XML 解析。尺寸按 1280×720、160 dpi 的稿子写，单位是 dp。

const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT

/**
 * 按 1280×720 车机设计基准自适应缩放系数：
 * 凯美瑞车机（1280×720 @ 160dpi）为精确 1.0；在模拟器（如 1280×720 @ 200dpi 或 1600×900 @ 240dpi）上
 * 也自动保持 1:1 构图，不会因系统高 DPI 导致文字截断或底栏被挤出屏幕。
 */
fun Context.uiScale(): Float {
    val dm = resources.displayMetrics
    return if (dm.widthPixels > dm.heightPixels && dm.widthPixels > 0) dm.widthPixels / 1280f else dm.density
}

/** dp 转像素（按 1280 设计基准缩放）。0、WRAP、MATCH 原样返回。 */
fun Context.dp(v: Int): Int = if (v <= 0) v else (v * uiScale() + 0.5f).toInt()

/** 跟随「界面大小」（小 / 中 / 大）的应用自身缩放系数。 */
fun uiZoom(): Float = when ((Prefs[Prefs.UI_SIZE] - 1).coerceIn(0, 2)) {
    0 -> 0.90f
    2 -> 1.12f
    else -> 1.00f
}

/** 跟随「界面大小」缩放的 dp 转像素（用于文字、图标、控件与可滚动行高）。0、WRAP、MATCH 原样返回。 */
fun Context.zdp(v: Int): Int = if (v <= 0) v else (v * uiScale() * uiZoom() + 0.5f).toInt()

/** 跟随「界面大小」缩放的 dp 转像素（支持小数，用于字号与精细描边）。 */
fun Context.zdpf(v: Float): Float = v * uiScale() * uiZoom()

fun box(color: Int, radius: Float = 0f, strokeW: Int = 0, stroke: Int = 0): GradientDrawable =
    GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius
        if (strokeW > 0) setStroke(strokeW, stroke)
    }

/** dp 转像素（支持小数，用于 1.5dp 精细描边与字号）。 */
fun Context.dpf(v: Float): Float = v * uiScale()

/** 通透圆角卡片（白天模式带极轻原生投影，黑夜模式用玻璃高光细边分层，零模糊开销）。 */
fun View.elevateCard(dpElev: Float = 2f) {
    outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
    clipToOutline = false
    elevation = if (Theme.c.isNight) 0f else context.dpf(dpElev)
}

/** 可按的底：圆角纯色（或 1dp 玻璃高光描边），按下有水波。 */
fun Context.pressable(color: Int, radius: Int = 14, strokeW: Int = 0, stroke: Int = 0): Drawable {
    val r = dp(radius).toFloat()
    val sw = if (strokeW == 1) maxOf(1, dp(1)) else dp(strokeW)
    return RippleDrawable(ColorStateList.valueOf(Theme.c.press), box(color, r, sw, stroke), box(Color.WHITE, r))
}

private val MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

fun weight(w: Int): Typeface = if (w >= 600) Typeface.DEFAULT_BOLD else if (w >= 500) MEDIUM else Typeface.DEFAULT

fun Context.label(text: CharSequence?, size: Int, color: Int = Theme.c.tx, weight: Int = 400): TextView =
    TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_PX, zdpf(size.toFloat()))
        setTextColor(color)
        typeface = weight(weight)
        includeFontPadding = true
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

fun Context.icon(res: Int, color: Int = Theme.c.tx): ImageView = ImageView(this).apply {
    setImageResource(res)
    setColorFilter(color)
}

private fun Context.linear(o: Int, gap: Int, g: Int): LinearLayout = LinearLayout(this).apply {
    orientation = o
    gravity = g
    if (gap > 0) {
        dividerDrawable = GradientDrawable().apply { setSize(dp(gap), dp(gap)) }
        showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
    }
}

/** 横排。[gap] 是相邻两项的间距。 */
fun Context.row(gap: Int = 0, gravity: Int = Gravity.CENTER_VERTICAL): LinearLayout = linear(LinearLayout.HORIZONTAL, gap, gravity)

/** 竖排。 */
fun Context.col(gap: Int = 0, gravity: Int = Gravity.NO_GRAVITY): LinearLayout = linear(LinearLayout.VERTICAL, gap, gravity)

/** 给设置页容器套上通透圆角卡片底（不增加上下内边距，保持行高与滚动契约一致）。 */
fun LinearLayout.cardSurface(borderColor: Int = Theme.c.cardBd): LinearLayout = apply {
    val c = Theme.c
    val sw = maxOf(1, context.dp(1))
    background = box(c.card, context.dp(20).toFloat(), sw, borderColor)
    setPadding(context.dp(24), 0, context.dp(24), 0)
    elevateCard(1.5f)
}

/** 带浅色标题栏的 iOS 分组玻璃卡片。 */
fun Context.sectionCard(
    title: String,
    badge: View? = null,
    borderColor: Int = Theme.c.cardBd,
    fill: LinearLayout.() -> Unit,
): LinearLayout {
    val c = Theme.c
    val sw = maxOf(1, dp(1))
    val outer = col()
    outer.background = box(c.card, dp(20).toFloat(), sw, borderColor)
    outer.outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
    outer.clipToOutline = true
    outer.elevation = if (c.isNight) 0f else dpf(1.5f)
    if (title.isNotEmpty()) {
        val ri = (dp(20) - sw).coerceAtLeast(0).toFloat()
        val hdr = row(12)
        hdr.background = GradientDrawable().apply {
            setColor(c.cardSub)
            cornerRadii = floatArrayOf(ri, ri, ri, ri, 0f, 0f, 0f, 0f)
        }
        hdr.setPadding(dp(24), dp(12), dp(24), dp(12))
        hdr.add(label(title, 18, c.mu, 600), 0, WRAP, 1f)
        if (badge != null) hdr.add(badge)
        outer.addView(
            hdr,
            LinearLayout.LayoutParams(MATCH, WRAP).apply { setMargins(sw, sw, sw, 0) },
        )
        outer.line()
    }
    val inner = col()
    inner.setPadding(dp(24), 0, dp(24), 0)
    inner.fill()
    outer.add(inner, MATCH, WRAP)
    return outer
}

fun <T : View> LinearLayout.add(
    v: T, w: Int = WRAP, h: Int = WRAP, weight: Float = 0f, ml: Int = 0, mt: Int = 0, mr: Int = 0, mb: Int = 0, gravity: Int = -1,
): T {
    val c = context
    val lp = LinearLayout.LayoutParams(c.dp(w), c.dp(h), weight)
    lp.setMargins(c.dp(ml), c.dp(mt), c.dp(mr), c.dp(mb))
    lp.gravity = gravity
    addView(v, lp)
    return v
}

/** 添加子 View：宽高跟随「界面大小」缩放，外边距仍按屏幕基准 dp。 */
fun <T : View> LinearLayout.addZ(
    v: T, w: Int = WRAP, h: Int = WRAP, weight: Float = 0f, ml: Int = 0, mt: Int = 0, mr: Int = 0, mb: Int = 0, gravity: Int = -1,
): T {
    val c = context
    val lp = LinearLayout.LayoutParams(c.zdp(w), c.zdp(h), weight)
    lp.setMargins(c.dp(ml), c.dp(mt), c.dp(mr), c.dp(mb))
    lp.gravity = gravity
    addView(v, lp)
    return v
}

/** 占掉剩下的空间。 */
fun LinearLayout.space() {
    addView(View(context), LinearLayout.LayoutParams(0, 0, 1f))
}

fun <T : View> FrameLayout.put(
    v: T, w: Int = MATCH, h: Int = MATCH, gravity: Int = Gravity.NO_GRAVITY, ml: Int = 0, mt: Int = 0, mr: Int = 0, mb: Int = 0,
): T {
    val c = context
    val lp = FrameLayout.LayoutParams(c.dp(w), c.dp(h), gravity)
    lp.setMargins(c.dp(ml), c.dp(mt), c.dp(mr), c.dp(mb))
    addView(v, lp)
    return v
}

/** 放入 FrameLayout：宽高跟随「界面大小」缩放，外边距仍按屏幕基准 dp。 */
fun <T : View> FrameLayout.putZ(
    v: T, w: Int = MATCH, h: Int = MATCH, gravity: Int = Gravity.NO_GRAVITY, ml: Int = 0, mt: Int = 0, mr: Int = 0, mb: Int = 0,
): T {
    val c = context
    val lp = FrameLayout.LayoutParams(c.zdp(w), c.zdp(h), gravity)
    lp.setMargins(c.dp(ml), c.dp(mt), c.dp(mr), c.dp(mb))
    addView(v, lp)
    return v
}

/** 一条细分隔线，加进竖排里。 */
fun LinearLayout.line() {
    addView(View(context).apply { setBackgroundColor(Theme.c.ln) }, LinearLayout.LayoutParams(MATCH, maxOf(1, context.dp(1))))
}

/** 按钮：圆润胶囊风格，可带图标，文字和样式可以随时换。 */
class Btn(ctx: Context) : LinearLayout(ctx) {
    private val icon = ImageView(ctx)
    private val text = ctx.label("", 22)

    init {
        gravity = Gravity.CENTER
        addView(icon, LayoutParams(ctx.zdp(22), ctx.zdp(22)).apply { rightMargin = ctx.dp(10) })
        addView(text)
    }

    fun set(label: String, iconRes: Int = 0, kind: Int = CTL): Btn {
        val c = Theme.c
        val fg = when (kind) {
            PRI -> c.acTx
            DANGER -> c.bad
            DANGER_ON -> c.badTx
            OFF -> c.mu
            else -> c.tx
        }
        background = when (kind) {
            PRI -> context.pressable(c.ac, 16)
            CTL2 -> context.pressable(c.ctl2, 16, 1, c.cardBd)
            DANGER -> context.pressable(c.badBg, 16, 2, c.bad)
            DANGER_ON -> context.pressable(c.bad, 16)
            OFF -> box(c.ctl, context.dp(16).toFloat())
            else -> context.pressable(c.card, 16, 1, c.cardBd)
        }
        val pad = context.dp(if (kind == PRI) 26 else 20)
        setPadding(pad, 0, pad, 0)
        text.text = label
        text.setTextColor(fg)
        text.setTextSize(TypedValue.COMPLEX_UNIT_PX, context.zdpf(if (kind == PRI || kind == OFF) 22f else 20f))
        text.typeface = weight(if (kind == CTL || kind == CTL2) 500 else 600)
        icon.visibility = if (iconRes == 0) GONE else VISIBLE
        if (iconRes != 0) {
            icon.setImageResource(iconRes)
            icon.setColorFilter(fg)
        }
        isEnabled = kind != OFF
        return this
    }

    companion object {
        const val CTL = 0        // 通透卡片底，普通操作
        const val CTL2 = 1       // 弹出面板上的灰蓝底
        const val PRI = 2        // CarPlay 主蓝操作
        const val DANGER = 3     // 危险操作，红描边 + 浅红底
        const val DANGER_ON = 4  // 危险操作等待确认，实红底
        const val OFF = 5        // 不可用
    }
}

fun Context.btn(label: String, icon: Int = 0, kind: Int = Btn.CTL, onClick: (() -> Unit)? = null): Btn =
    Btn(this).apply {
        set(label, icon, kind)
        if (onClick != null) setOnClickListener { onClick() }
    }

/** 开关：采用 iOS CarPlay 经典苹果绿开启态。 */
class Toggle(ctx: Context, on: Boolean, private val onChange: (Boolean) -> Unit) : View(ctx) {
    var on = on
        set(v) {
            field = v
            invalidate()
        }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val d = ctx.uiScale() * uiZoom()

    init {
        setOnClickListener {
            this.on = !this.on
            onChange(this.on)
        }
    }

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension((80 * d).toInt(), (44 * d).toInt())

    override fun onDraw(c: Canvas) {
        val h = height.toFloat()
        paint.color = if (on) Theme.c.ok else Theme.c.off
        c.drawRoundRect(0f, 0f, width.toFloat(), h, h / 2, h / 2, paint)
        paint.color = Color.WHITE
        val r = 17.5f * d
        c.drawCircle(if (on) width - 4.5f * d - r else 4.5f * d + r, h / 2, r, paint)
    }
}

/** 几选一：圆润胶囊轨道 + CarPlay 亮蓝激活态。 */
class Segmented(ctx: Context, labels: Array<String>, sel: Int, itemW: Int = 0, private val onSel: (Int) -> Unit) : LinearLayout(ctx) {
    var sel = sel
        set(v) {
            field = v
            paint()
        }

    init {
        val c = Theme.c
        background = box(c.ctl, ctx.dp(14).toFloat())
        setPadding(ctx.dp(4), ctx.dp(4), ctx.dp(4), ctx.dp(4))
        dividerDrawable = GradientDrawable().apply { setSize(ctx.dp(4), 0) }
        showDividers = SHOW_DIVIDER_MIDDLE
        for (i in labels.indices) {
            val t = ctx.label(labels[i], 20)
            t.gravity = Gravity.CENTER
            if (itemW == 0) {
                t.minWidth = ctx.zdp(86)
                t.setPadding(ctx.dp(16), 0, ctx.dp(16), 0)
            }
            t.setOnClickListener {
                if (!isEnabled) return@setOnClickListener
                if (this.sel != i) {
                    this.sel = i
                    onSel(i)
                }
            }
            addView(t, LayoutParams(if (itemW == 0) WRAP else ctx.zdp(itemW), ctx.zdp(48)))
        }
        paint()
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        for (i in 0 until childCount) getChildAt(i).isEnabled = enabled
    }

    private fun paint() {
        val c = Theme.c
        for (i in 0 until childCount) {
            val t = getChildAt(i) as TextView
            val on = i == sel
            t.background = if (on) context.pressable(c.ac, 11) else context.pressable(Color.TRANSPARENT, 11)
            t.setTextColor(if (on) c.acTx else c.tx)
            t.typeface = weight(if (on) 600 else 500)
        }
    }
}

/** 加减一个数。 */
class Stepper(
    ctx: Context, value: Int, private val unit: String, private val min: Int, private val max: Int, private val step: Int,
    private val onChange: (Int) -> Unit,
) : LinearLayout(ctx) {
    var value = value
        private set
    private val text = ctx.label("", 26, weight = 600)

    init {
        gravity = Gravity.CENTER_VERTICAL
        addView(key(R.drawable.ic_minus, -step), LayoutParams(ctx.zdp(56), ctx.zdp(48)))
        text.gravity = Gravity.CENTER
        addView(text, LayoutParams(ctx.zdp(146), WRAP))
        addView(key(R.drawable.ic_plus, step), LayoutParams(ctx.zdp(56), ctx.zdp(48)))
        show()
    }

    private fun key(icon: Int, by: Int): View = FrameLayout(context).apply {
        background = context.pressable(Theme.c.ctl, 13)
        putZ(context.icon(icon), 24, 24, Gravity.CENTER)
        setOnClickListener {
            val v = (value + by).coerceIn(min, max)
            if (v != value) {
                value = v
                show()
                onChange(v)
            }
        }
    }

    private fun show() {
        val n = value.toString()
        val s = SpannableString("$n $unit")
        s.setSpan(AbsoluteSizeSpan(context.zdp(20), false), n.length, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        s.setSpan(ForegroundColorSpan(Theme.c.mu), n.length, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.text = s
    }
}

/** 设置项左边的名字和说明：名字是短名词，说明是下面的灰色小字。 */
fun Context.caption(title: String, sub: String): LinearLayout = col(2).apply {
    add(label(title, 24, weight = 500))
    add(label(sub, 18, Theme.c.mu))
}

/** 一行设置：左边名字和说明，右边控件。[first] 为假时上面带分隔线。右边是开关时点整行都能切换。 */
fun LinearLayout.setting(title: String, sub: String, control: View, first: Boolean = false, h: Int = 84) {
    if (!first) line()
    val r = context.row()
    r.add(context.caption(title, sub), 0, WRAP, 1f)
    r.add(control, ml = 16)
    if (control is Toggle) r.setOnClickListener { control.performClick() }
    addZ(r, MATCH, h)
}

fun Context.toggle(p: Pref): Toggle = Toggle(this, Prefs.on(p)) { Prefs[p] = if (it) 1 else 0 }

fun Context.choice(p: Pref, labels: Array<String>, itemW: Int = 0): Segmented =
    Segmented(this, labels, Prefs[p], itemW) { Prefs[p] = it }

/** View 在窗口上时订阅，离开时退订。 */
fun View.whileAttached(on: () -> Unit, off: () -> Unit) {
    addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = on()
        override fun onViewDetachedFromWindow(v: View) = off()
    })
}

/** 一页：内容，加上标题右边可选的一块，以及可选副标题。 */
class Page(val content: View, val right: View? = null, val subtitle: String = "")
