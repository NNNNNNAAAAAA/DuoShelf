package cn.duoshelf

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

internal const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
internal const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
internal fun Context.dp(n: Int) = (n * resources.displayMetrics.density).roundToInt()
internal fun View.pad(horizontal: Int, vertical: Int = horizontal) {
    val h = context.dp(horizontal)
    val v = context.dp(vertical)
    setPadding(h, v, h, v)
}
internal fun LinearLayout.put(view: View, w: Int = MATCH, h: Int = WRAP, weight: Float = 0f, top: Int = 0, left: Int = 0) {
    fun size(d: Int) = if (d > 0) context.dp(d) else d
    addView(view, LinearLayout.LayoutParams(size(w), size(h), weight).apply {
        topMargin = context.dp(top)
        marginStart = context.dp(left)
    })
}
internal fun LinearLayout.flex(view: View, left: Int = 0) = put(view, 0, WRAP, 1f, left = left)
internal fun LinearLayout.gap(height: Int) = put(View(context), MATCH, height)
internal fun TextView.singleLineEnd() {
    maxLines = 1
    ellipsize = TextUtils.TruncateAt.END
}

// Short captions share a row with other controls. Fit whole words before allowing ellipsis.
internal fun TextView.fitCaption(minSp: Int = 10) {
    singleLineEnd()
    val minimum = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, minSp.toFloat(),
        resources.displayMetrics).roundToInt().coerceAtLeast(1)
    val maximum = textSize.roundToInt()
    if (maximum > minimum) setAutoSizeTextTypeUniformWithConfiguration(
        minimum, maximum, 1, TypedValue.COMPLEX_UNIT_PX)
}

internal class Ui(val ctx: Context) {
    val dark = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    private fun tone(light: String, night: String) = Color.parseColor(if (dark) night else light)
    val bg = tone("#F1F5F5", "#0D181A")
    val card = tone("#FFFFFF", "#192729")
    val ink = tone("#112D32", "#EDF6F4")
    val muted = tone("#526A70", "#A7BEC0")
    val line = tone("#DFE8E8", "#304244")
    val field = tone("#F4F7F7", "#101E20")
    val accent = tone("#00685D", "#83E2C2")
    val primary = tone("#00685D", "#7DDEC0")
    val onPrimary = tone("#FFFFFF", "#003A32")
    val mint = tone("#E0F5EC", "#163E35")
    val error = tone("#B13C32", "#FF968F")
    val peach = tone("#FFF0EE", "#462929")
    val blue = tone("#2468BC", "#8CC8FF")
    val violet = tone("#7255C7", "#B6A1FF")
    val orange = tone("#AD6117", "#FFB967")
    val rose = tone("#BD435F", "#FF91B3")
    val sky = tone("#087998", "#72D7EE")
    val green = tone("#247A47", "#87DE9D")
    fun tint(color: Int) = (color and 0xffffff) or (if (dark) 0x26272727 and -0x1000000 else 0x17000000)
    val hero = tone("#073F40", "#0C4442")
    val pale = Color.rgb(182, 222, 214)
    val bright = Color.rgb(142, 245, 196)

    fun shape(color: Int, radius: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = ctx.dp(radius).toFloat()
        if (stroke != null) setStroke(ctx.dp(1), stroke)
    }

    fun ripple(color: Int, radius: Int, focus: Int = accent) = RippleDrawable(
        ColorStateList.valueOf(0x3008B598),
        android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), shape(color, radius).apply {
                setStroke(ctx.dp(3), if (color == primary || color == hero) Color.rgb(254,202,99) else focus)
            })
            addState(intArrayOf(), shape(color, radius))
        }, shape(Color.WHITE, radius)
    )

    fun column() = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    fun row() = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    fun panel(color: Int = card) = column().apply { background = shape(color, 22); pad(18) }

    private fun face(bold: Boolean): Typeface =
        if (android.os.Build.VERSION.SDK_INT >= 28) Typeface.create(Typeface.SANS_SERIF, if (bold) 650 else 400, false)
        else Typeface.create(Typeface.SANS_SERIF, if (bold) Typeface.BOLD else Typeface.NORMAL)

    fun label(value: String, sp: Int = 14, color: Int = ink, bold: Boolean = false) = TextView(ctx).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp.toFloat())
        setTextColor(color)
        typeface = face(bold)
        includeFontPadding = false
        setLineSpacing(ctx.dp(2).toFloat(), 1f)
        gravity = Gravity.CENTER_VERTICAL
    }

    fun badge(value: String, alert: Boolean = false) = label(value, 12, if (alert) error else accent, true).apply {
        background = shape(if (alert) peach else mint, 10)
        pad(10, 5)
    }

    fun button(value: String, solid: Boolean = true, danger: Boolean = false, action: () -> Unit) =
        Button(ctx).apply {
            isAllCaps = false
            stateListAnimator = null
            minWidth = 0
            minHeight = ctx.dp(48)
            setPadding(ctx.dp(9), ctx.dp(10), ctx.dp(9), ctx.dp(10))
            background = ripple(if (danger) peach else if (solid) primary else mint, 15)
            setTextColor(if (danger) this@Ui.error else if (solid) onPrimary else accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = face(true)
            text = value
            setOnClickListener { action() }
        }

    fun link(value: String, color: Int = accent, action: () -> Unit) = label(value, 14, color, true).apply {
        background = ripple(Color.TRANSPARENT, 12)
        minHeight = ctx.dp(46)
        gravity = Gravity.CENTER
        pad(8, 4)
        isFocusable = true
        setOnClickListener { action() }
    }

    fun input(title: String, value: String = "", placeholder: String = "", type: Int = android.text.InputType.TYPE_CLASS_TEXT) =
        EditText(ctx).apply {
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            contentDescription = title
            setSingleLine(true)
            inputType = type
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(ink)
            setHintTextColor(muted)
            setText(value)
            hint = placeholder
            setSelectAllOnFocus(value.isNotEmpty())
            minHeight = ctx.dp(48)
            pad(13, 9)
            background = shape(field, 12)
            setOnFocusChangeListener { _, focused -> background = shape(field, 12, if (focused) accent else null) }
        }

    fun icon(kind: Glyph, color: Int = accent) = Symbol(ctx, kind, color)
    fun iconButton(kind: Glyph, title: String, action: () -> Unit) = icon(kind, ink).apply {
        contentDescription = title
        background = ripple(card, 15)
        isFocusable = true
        setOnClickListener { action() }
    }
}

internal enum class Glyph { BACK, NEXT, FOLDER, FILE, SERVER, REFRESH, CHECK, LOCK, CLOSE, CANCEL, TUNE, DOWNLOAD, CLOCK,
    HOME, DRIVE, WEB, PLUS, MINUS, TABS, SPLIT, MORE, STAR, TRASH, IMAGE, MOVIE, MUSIC, ARCHIVE, APPS, CAMERA,
    SEARCH, SORT, GRID, LIST, COPY, MOVE, PASTE, EDIT, SHARE, EJECT, ARROW, INFO, OPEN, SEND, MOUNT, UP, MULTI, TASKS
}

internal class Symbol(ctx: Context, private val kind: Glyph, symbolColor: Int) : View(ctx) {
    constructor(ctx: Context) : this(ctx, Glyph.FOLDER, Color.GRAY)
    private val outline = Path()
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = symbolColor
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        style = Paint.Style.STROKE
        strokeWidth = 1.8f
    }

    fun setGlyphColor(color: Int) {
        pen.color = color
        invalidate()
    }

    fun starState(saved: Boolean, color: Int) {
        isActivated = saved
        pen.color = color
        pen.style = if (saved) Paint.Style.FILL_AND_STROKE else Paint.Style.STROKE
        invalidate()
    }

    override fun onDraw(canvas: Canvas) = with(canvas) {
        val dim = minOf(this@Symbol.width, this@Symbol.height)
        val scale = (if (dim <= context.dp(24)) dim else context.dp(23)) / 24f
        translate((this@Symbol.width - scale * 24) / 2, (this@Symbol.height - scale * 24) / 2)
        scale(scale, scale)
        fun path(vararg points: Int) {
            val p = outline
            p.rewind()
            p.moveTo(points[0].toFloat(), points[1].toFloat())
            for (i in 2 until points.size step 2) p.lineTo(points[i].toFloat(), points[i + 1].toFloat())
            drawPath(p, pen)
        }
        fun box(l: Int, t: Int, r: Int, b: Int) =
            drawRoundRect(l.toFloat(), t.toFloat(), r.toFloat(), b.toFloat(), 2f, 2f, pen)
        when (kind) {
            Glyph.BACK -> { path(10,5,3,12,10,19); path(4,12,21,12) }
            Glyph.NEXT -> path(9,6,15,12,9,18)
            Glyph.FOLDER -> { path(3,10,3,5,9,5,12,8,19,8,20,10); box(3,10,21,20) }
            Glyph.SERVER -> { box(3,3,21,10); box(3,14,21,21); path(7,6,8,6); path(7,17,8,17) }
            Glyph.FILE -> { path(5,3,14,3,19,8,19,21,5,21,5,3); path(13,3,13,9,19,9); path(9,14,15,14); path(9,17,13,17) }
            Glyph.REFRESH -> { drawArc(4f,4f,20f,20f,-35f,307f,false,pen); path(20,3,20,8,15,8) }
            Glyph.CHECK -> path(4,12,10,18,20,6)
            Glyph.LOCK -> { box(4,10,20,21); drawArc(7f,3f,17f,17f,180f,180f,false,pen); path(12,14,12,16) }
            Glyph.CLOSE -> { path(6,6,18,18); path(6,18,18,6) }
            Glyph.CANCEL -> { drawCircle(12f,12f,9f,pen); path(8,8,16,16); path(8,16,16,8) }
            Glyph.TUNE -> { path(4,7,9,7); path(15,7,20,7); drawCircle(12f,7f,3f,pen); path(4,17,6,17); drawCircle(9f,17f,3f,pen); path(12,17,20,17) }
            Glyph.DOWNLOAD -> { path(12,3,12,15); path(6,10,12,16,18,10); path(3,17,3,21,21,21,21,17) }
            Glyph.CLOCK -> { drawCircle(12f,12f,9f,pen); path(12,7,12,12,16,14) }
            Glyph.HOME -> { path(3,10,12,3,21,10,21,20,15,20,15,14,9,14,9,20,3,20,3,10) }
            Glyph.DRIVE -> { box(3,14,21,21); path(3,16,6,4,18,4,21,16); path(7,18,9,18); path(17,18,17,18) }
            Glyph.WEB -> { drawCircle(12f,12f,9f,pen); drawOval(8f,3f,16f,21f,pen); path(3,12,21,12) }
            Glyph.PLUS -> { path(4,12,20,12); path(12,4,12,20) }
            Glyph.MINUS -> path(4,12,20,12)
            Glyph.TABS -> { box(7,7,21,21); path(4,16,3,16,3,3,16,3,16,4) }
            Glyph.SPLIT -> { box(2,4,22,20); path(12,4,12,20) }
            Glyph.MORE -> { for (x in listOf(5f,12f,19f)) drawCircle(x,12f,1f,pen) }
            Glyph.STAR -> path(12,2,15,9,22,10,17,15,18,22,12,18,6,22,7,15,2,10,9,9,12,2)
            Glyph.TRASH -> { path(3,6,21,6); path(5,6,6,21,18,21,19,6); path(9,6,9,3,15,3,15,6); path(10,10,10,17); path(14,10,14,17) }
            Glyph.IMAGE -> { box(3,4,21,20); drawCircle(9f,9f,1.7f,pen); path(4,18,9,14,12,16,17,11,21,15) }
            Glyph.MOVIE -> { box(2,5,22,19); path(10,9,15,12,10,15,10,9) }
            Glyph.MUSIC -> { path(9,17,9,6,20,3,20,15); drawOval(3f,15f,9f,20f,pen); drawOval(14f,13f,20f,18f,pen) }
            Glyph.ARCHIVE -> { box(4,3,20,21); path(10,4,12,4,12,7,14,7,14,10,12,10,12,13); box(10,13,14,17) }
            Glyph.APPS -> { box(3,3,10,10); box(3,14,10,21); box(14,14,21,21); path(14,6,21,6); path(18,3,18,10) }
            Glyph.CAMERA -> { path(2,7,7,7,9,4,15,4,17,7,22,7,22,20,2,20,2,7); drawCircle(12f,13f,4f,pen) }
            Glyph.SEARCH -> { drawCircle(10f,10f,7f,pen); path(15,15,21,21) }
            Glyph.SORT -> { path(3,6,21,6); path(3,12,16,12); path(3,18,11,18) }
            Glyph.GRID -> { box(3,3,10,10); box(3,14,10,21); box(14,3,21,10); box(14,14,21,21) }
            Glyph.LIST -> { for (i in 0..2) {path(3,6+i*6,5,6+i*6);path(9,6+i*6,21,6+i*6)} }
            Glyph.COPY -> { box(8,8,21,21); path(4,16,3,16,3,3,16,3,16,5) }
            Glyph.MOVE -> { path(3,12,21,12); path(15,6,21,12,15,18); path(4,5,6,5); path(4,19,6,19) }
            Glyph.PASTE -> { box(8,2,16,7);path(8,4,4,4,4,21,20,21,20,4,16,4); path(9,12,15,12); path(9,16,14,16) }
            Glyph.EDIT -> { path(4,16,17,3,21,7,8,20,3,21,4,16); path(14,6,18,10) }
            Glyph.SHARE -> { drawCircle(6f,12f,3f,pen);drawCircle(18f,5f,3f,pen);drawCircle(18f,19f,3f,pen);path(9,10,15,6);path(9,14,15,18) }
            Glyph.EJECT -> { path(3,15,12,4,21,15,3,15); path(3,20,21,20) }
            Glyph.ARROW -> { path(4,12,20,12); path(14,6,20,12,14,18) }
            Glyph.INFO -> { drawCircle(12f,12f,9f,pen);path(12,11,12,17);drawCircle(12f,7f,.5f,pen) }
            Glyph.OPEN -> { path(10,4,4,4,4,20,20,20,20,14);path(14,3,21,3,21,10);path(21,3,10,14) }
            Glyph.SEND -> { path(3,10,21,3,14,21,10,14,3,10);path(10,14,21,3) }
            Glyph.MOUNT -> { box(3,13,21,21); path(12,15,12,3); path(7,8,12,3,17,8);path(6,17,8,17) }
            Glyph.UP -> { path(12,21,12,4);path(5,11,12,4,19,11) }
            Glyph.MULTI -> { box(3,3,21,21);path(7,12,11,16,17,8) }
            Glyph.TASKS -> { path(3,8,21,8,16,3); path(21,16,3,16,8,21) }
        }
    }
}

internal class SpeedPlot(ctx: Context, private val color: Int) : View(ctx) {
    constructor(ctx: Context) : this(ctx, Color.GRAY)
    private val curve = Path()
    private var fade: LinearGradient? = null
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (h > 0) fade = LinearGradient(0f,0f,0f,h.toFloat(),0x6694F8C6,0x0094F8C6,Shader.TileMode.CLAMP)
    }
    private val samples = ArrayDeque<Float>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    fun push(rate: Double) {
        if (samples.size >= 45) samples.removeFirst()
        samples.addLast(rate.toFloat())
        invalidate()
    }
    override fun onDraw(canvas: Canvas) {
        if (samples.isEmpty()) return
        val peak = maxOf(5f, (samples.maxOrNull() ?: 0f) * 1.12f)
        val p = curve
        p.rewind()
        val h = height - context.dp(5).toFloat()
        val step = width / 44f
        var px = 0f
        var py = h
        samples.forEachIndexed { index, value ->
            val x = index * step
            val y = h * (1 - value / peak)
            if (index == 0) p.moveTo(x, y)
            else p.cubicTo(px + step / 2, py, x - step / 2, y, x, y)
            px = x
            py = y
        }
        paint.color = color
        paint.strokeWidth = context.dp(2).toFloat()
        paint.style = Paint.Style.STROKE
        paint.shader = null
        canvas.drawPath(p, paint)
        paint.style = Paint.Style.FILL
        canvas.drawCircle(px, py, context.dp(3).toFloat(), paint)
        p.lineTo(px, height.toFloat())
        p.lineTo(0f, height.toFloat())
        p.close()
        paint.shader = fade
        canvas.drawPath(p, paint)
    }
}
