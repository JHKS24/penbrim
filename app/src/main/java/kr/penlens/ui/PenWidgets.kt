package kr.penlens.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import kr.penlens.R
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

internal enum class Nib { BALLPOINT, FOUNTAIN, PENCIL, BRUSH, CALLIGRAPHY, CHISEL, ROUND }

@SuppressLint("ViewConstructor")
internal class PenShelf(context: Context, private val nibs: List<Pair<Nib, String>>, private var chosen: Int,
                        private val color: () -> Int, private val sample: (Canvas, RectF) -> Unit,
                        private val pick: (Int) -> Unit) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private fun dp(v: Float) = v * resources.displayMetrics.density

    init {
        isClickable = true
        contentDescription = context.getString(R.string.pen_tip_kind, nibs.getOrNull(chosen)?.second.orEmpty())
    }

    fun choose(i: Int) { chosen = i; contentDescription = context.getString(R.string.pen_tip_kind, nibs.getOrNull(i)?.second.orEmpty()); invalidate() }

    override fun onDraw(canvas: Canvas) {
        if (nibs.isEmpty() || width == 0) return
        val slot = width / nibs.size.toFloat()
        nibs.forEachIndexed { i, (nib, _) -> drawPen(canvas, slot * (i + .5f), i == chosen, nib) }
    }

    private fun drawPen(canvas: Canvas, cx: Float, raised: Boolean, nib: Nib) {
        val c = color()
        val ink = if (nib == Nib.CHISEL || nib == Nib.ROUND) (c and 0xFFFFFF) or 0xC8000000.toInt() else c or 0xFF000000.toInt()
        val wide = nib == Nib.CHISEL || nib == Nib.ROUND
        val bw = dp(if (wide) 26f else 21f)
        val nibH = dp(if (wide) 22f else 34f)
        val top = height - dp(50f) - if (raised) dp(16f) else 0f
        paint.style = Paint.Style.FILL
        paint.color = if (raised) Palette.neutral else if (Palette.dark) 0xFF2E3239.toInt() else 0xFFE7E9EE.toInt()
        val body = RectF(cx - bw / 2, top, cx + bw / 2, height + dp(12f))
        canvas.drawRoundRect(body, dp(4f), dp(4f), paint)
        paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(1f); paint.color = if (Palette.dark) 0xFF454B56.toInt() else 0xFFC6CBD5.toInt()
        canvas.drawRoundRect(body, dp(4f), dp(4f), paint)
        paint.style = Paint.Style.FILL; paint.color = ink
        canvas.drawRect(cx - bw / 2, top + dp(7f), cx + bw / 2, top + dp(15f), paint)
        val tipY = top - nibH
        path.reset()
        when (nib) {
            Nib.BALLPOINT -> {
                cone(cx, top, bw / 2, bw * .16f, top - nibH * .82f, 0xFFB8BEC9.toInt(), canvas)
                path.moveTo(cx - bw * .16f, top - nibH * .82f); path.lineTo(cx + bw * .16f, top - nibH * .82f); path.lineTo(cx, tipY); path.close()
                paint.color = ink; canvas.drawPath(path, paint)
            }
            Nib.FOUNTAIN -> {
                cone(cx, top, bw / 2, bw * .34f, top - nibH * .3f, 0xFF5B6272.toInt(), canvas)
                path.moveTo(cx - bw * .34f, top - nibH * .3f)
                path.quadTo(cx - bw * .36f, top - nibH * .75f, cx, tipY)
                path.quadTo(cx + bw * .36f, top - nibH * .75f, cx + bw * .34f, top - nibH * .3f); path.close()
                paint.color = 0xFFCFD4DD.toInt(); canvas.drawPath(path, paint)
                paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(1.2f); paint.color = 0xFF8B93A3.toInt()
                canvas.drawLine(cx, top - nibH * .52f, cx, tipY + dp(2f), paint)
                paint.style = Paint.Style.FILL; canvas.drawCircle(cx, top - nibH * .5f, dp(1.8f), paint)
                paint.color = ink; canvas.drawCircle(cx, tipY + dp(1.2f), dp(1.6f), paint)
            }
            Nib.PENCIL -> {
                cone(cx, top, bw / 2, bw * .17f, top - nibH * .7f, 0xFFF0D6AE.toInt(), canvas)
                path.moveTo(cx - bw * .17f, top - nibH * .7f); path.lineTo(cx + bw * .17f, top - nibH * .7f); path.lineTo(cx, tipY); path.close()
                paint.color = ink; canvas.drawPath(path, paint)
            }
            Nib.BRUSH -> {
                paint.color = 0xFFAEB4BF.toInt(); canvas.drawRect(cx - bw * .42f, top - dp(7f), cx + bw * .42f, top, paint)
                path.moveTo(cx - bw * .42f, top - dp(7f))
                path.cubicTo(cx - bw * .55f, top - nibH * .6f, cx - bw * .1f, tipY + dp(4f), cx, tipY - dp(2f))
                path.cubicTo(cx + bw * .1f, tipY + dp(4f), cx + bw * .55f, top - nibH * .6f, cx + bw * .42f, top - dp(7f)); path.close()
                paint.color = ink; canvas.drawPath(path, paint)
            }
            Nib.CALLIGRAPHY -> {
                cone(cx, top, bw / 2, bw * .3f, top - nibH * .55f, 0xFF5B6272.toInt(), canvas)
                path.moveTo(cx - bw * .3f, top - nibH * .55f); path.lineTo(cx + bw * .3f, top - nibH * .55f)
                path.lineTo(cx + bw * .3f, top - nibH * .86f); path.lineTo(cx - bw * .3f, tipY); path.close()
                paint.color = ink; canvas.drawPath(path, paint)
            }
            Nib.CHISEL -> {
                cone(cx, top, bw / 2, bw * .3f, top - nibH * .45f, 0xFFB8BEC9.toInt(), canvas)
                path.moveTo(cx - bw * .3f, top - nibH * .45f); path.lineTo(cx + bw * .3f, top - nibH * .45f)
                path.lineTo(cx + bw * .3f, top - nibH * .7f); path.lineTo(cx - bw * .3f, tipY); path.close()
                paint.color = ink; canvas.drawPath(path, paint)
            }
            Nib.ROUND -> {
                cone(cx, top, bw / 2, bw * .32f, top - nibH * .45f, 0xFFB8BEC9.toInt(), canvas)
                paint.color = ink
                canvas.drawArc(RectF(cx - bw * .32f, tipY, cx + bw * .32f, top - nibH * .45f + bw * .32f), 180f, 180f, true, paint)
            }
        }
        if (raised) sample(canvas, RectF(cx - dp(30f), tipY - dp(30f), cx + dp(34f), tipY - dp(6f)))
    }

    private fun cone(cx: Float, base: Float, halfBase: Float, halfTop: Float, topY: Float, fill: Int, canvas: Canvas) {
        val p = Path()
        p.moveTo(cx - halfBase, base); p.lineTo(cx - halfTop, topY); p.lineTo(cx + halfTop, topY); p.lineTo(cx + halfBase, base); p.close()
        paint.style = Paint.Style.FILL; paint.color = fill
        canvas.drawPath(p, paint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_UP && nibs.isNotEmpty()) {
            val i = (event.x / (width / nibs.size.toFloat())).toInt().coerceIn(0, nibs.lastIndex)
            if (i != chosen) { choose(i); pick(i) }
            performClick()
        }
        return true
    }
}

@SuppressLint("ViewConstructor")
internal class LevelSlider(context: Context, var position: Float, private val label: (Float) -> String,
                           var gradient: Int? = null, private val change: (Float, Boolean) -> Unit) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private fun dp(v: Float) = v * resources.displayMetrics.density
    private val checker: Shader by lazy {
        val n = dp(5f).toInt().coerceAtLeast(2)
        val b = Bitmap.createBitmap(n * 2, n * 2, Bitmap.Config.ARGB_8888)
        val c = Canvas(b); val p = Paint()
        p.color = 0xFFFFFFFF.toInt(); c.drawRect(0f, 0f, n * 2f, n * 2f, p)
        p.color = 0xFFD5D9E0.toInt(); c.drawRect(0f, 0f, n.toFloat(), n.toFloat(), p); c.drawRect(n.toFloat(), n.toFloat(), n * 2f, n * 2f, p)
        BitmapShader(b, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
    }

    init { isClickable = true; isFocusable = true; contentDescription = label(position) }

    fun set(value: Float) { position = value.coerceIn(0f, 1f); contentDescription = label(position); invalidate() }

    override fun onDraw(canvas: Canvas) {
        val r = dp(15f)
        val trackH = dp(26f)
        val track = RectF(r - dp(4f), (height - trackH) / 2, width - r + dp(4f), (height + trackH) / 2)
        paint.style = Paint.Style.FILL
        val g = gradient
        if (g != null) {
            paint.shader = checker; canvas.drawRoundRect(track, trackH / 2, trackH / 2, paint)
            paint.shader = LinearGradient(track.left, 0f, track.right, 0f, g and 0x00FFFFFF, g or 0xFF000000.toInt(), Shader.TileMode.CLAMP)
            canvas.drawRoundRect(track, trackH / 2, trackH / 2, paint)
            paint.shader = null
        } else {
            paint.color = if (Palette.dark) 0xFF2E3239.toInt() else 0xFFE9ECF1.toInt(); canvas.drawRoundRect(track, trackH / 2, trackH / 2, paint)
            paint.color = 0xFFA3AAB7.toInt()
            for (i in 0..9) canvas.drawCircle(r + (width - 2 * r) * i / 9f, height / 2f, dp(1.8f), paint)
        }
        val x = r + (width - 2 * r) * position
        paint.color = 0x22000000; canvas.drawCircle(x, height / 2f + dp(1f), r + dp(1f), paint)
        paint.color = if (g != null) g or 0xFF000000.toInt() else 0xFF3E4656.toInt()
        canvas.drawCircle(x, height / 2f, r, paint)
        paint.color = 0xFFFFFFFF.toInt(); paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(2f)
        canvas.drawCircle(x, height / 2f, r, paint)
        paint.style = Paint.Style.FILL; paint.textAlign = Paint.Align.CENTER; paint.textSize = dp(12f)
        paint.isFakeBoldText = true
        val c = paint.color
        paint.color = 0xFFFFFFFF.toInt()
        canvas.drawText(label(position), x, height / 2f + dp(4.2f), paint)
        paint.color = c; paint.isFakeBoldText = false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val r = dp(15f)
        val p = ((event.x - r) / (width - 2 * r)).coerceIn(0f, 1f)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { parent?.requestDisallowInterceptTouchEvent(true); set(p); change(position, false) }
            MotionEvent.ACTION_MOVE -> { set(p); change(position, false) }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { set(p); change(position, true); performClick() }
        }
        return true
    }
}

internal fun colorPages(ui: Ui, recent: List<Int>, sets: List<ColorSets.Set>, current: Int, myColor: Int,
                        pick: (Int) -> Unit, spectrum: () -> Unit, eyedropper: () -> Unit,
                        chooseSets: () -> Unit, recentPage: Boolean = true, checkMark: Boolean = false,
                        gradient: Int = 0, pickGradient: ((Int) -> Unit)? = null): LinearLayout = with(ui) {
    val col = stack()
    val swatches = SwipeRow(context).apply { gravity = Gravity.CENTER_VERTICAL }
    val dotsRow = row().apply { gravity = Gravity.CENTER }
    val first = if (recentPage) 0 else 1
    val gradientPage = if (pickGradient != null) sets.size + 1 else -1
    val pages = sets.size + 1 + (if (pickGradient != null) 1 else 0)
    var chosenGradient = if (pickGradient != null) gradient else 0
    var page = if (chosenGradient != 0) gradientPage
        else sets.indexOfFirst { set -> current in set.colors }.let { if (it >= 0) it + 1 else if (sets.isEmpty()) 0 else 1 }
            .coerceAtLeast(first)
    var chosen = if (chosenGradient != 0) 0 else current
    lateinit var render: () -> Unit
    fun ring(selected: Boolean): View = View(context).apply {
        background = shape(0, 20).apply { setStroke(dp(2), Palette.accent) }
        visibility = if (selected) View.VISIBLE else View.INVISIBLE
    }
    fun cell(c: Int, name: String?): View {
        val frame = FrameLayout(context).apply {
            contentDescription = (name ?: ui.context.getString(R.string.ui_color)) + " #" + Integer.toHexString(c and 0xFFFFFF).padStart(6, '0').uppercase()
            setOnClickListener { chosen = c; chosenGradient = 0; pick(c); render() }
        }
        if (!checkMark) frame.addView(ring(c == chosen), FrameLayout.LayoutParams(dp(34), dp(34), Gravity.CENTER))
        frame.addView(View(context).apply {
            background = shape(c, 20, Palette.swatchEdge(c))
        }, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))
        if (checkMark && c == chosen) frame.addView(swatchCheck(ui, c), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
        return frame
    }
    fun tool(description: String, draw: ((Canvas, Float, Float, Paint) -> Unit)?, symbol: Int, run: () -> Unit): View {
        val frame = FrameLayout(context).apply { contentDescription = description; tooltipText = description; setOnClickListener { run() } }
        val face = object : View(context) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(canvas: Canvas) {
                val cx = width / 2f; val cy = height / 2f
                paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(1).toFloat(); paint.color = Palette.border
                canvas.drawCircle(cx, cy, width / 2f - dp(1), paint)
                paint.style = Paint.Style.FILL
                draw?.invoke(canvas, cx, cy, paint)
            }
        }
        frame.addView(face, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER))
        if (symbol != 0) frame.addView(iconMark(symbol, Palette.ink).apply { pad(this, 0, 0) }, FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
        return frame
    }
    val setDots = intArrayOf(0xFFFF3636.toInt(), 0xFFFFCB30.toInt(), 0xFFF7EB00.toInt(), 0xFF2FEBD2.toInt(), 0xFF3396FF.toInt(), 0xFF9933FF.toInt())
    fun gradientCell(id: Int, name: String): View {
        val frame = FrameLayout(context).apply {
            contentDescription = name + if (id == chosenGradient) ui.context.getString(R.string.ui_selected_2) else ""
            tooltipText = name
            setOnClickListener { chosenGradient = id; chosen = 0; pickGradient?.invoke(id); render() }
        }
        if (!checkMark) frame.addView(ring(id == chosenGradient), FrameLayout.LayoutParams(dp(34), dp(34), Gravity.CENTER))
        frame.addView(object : View(context) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(canvas: Canvas) {
                val stops = kr.penlens.domain.InkGradients.stops(id)
                val r = minOf(width, height) / 2f
                paint.shader = LinearGradient(width / 2f - r, 0f, width / 2f + r, 0f, stops, null, Shader.TileMode.CLAMP)
                canvas.drawCircle(width / 2f, height / 2f, r, paint)
            }
        }, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))
        return frame
    }
    render = {
        swatches.removeAllViews()
        if (page == gradientPage) {
            val names = context.resources.getStringArray(R.array.pen_gradients)
            kr.penlens.domain.InkGradients.ids.forEachIndexed { i, id -> add(swatches, gradientCell(id, names.getOrElse(i) { "" }), 0, 40, 1f) }
            add(swatches, View(context), 0, 40, 1f)
        } else if (page == 0) {
            val shown = recent.take(7)
            shown.forEach { add(swatches, cell(it, ColorSets.nameOf(context, it)), 0, 40, 1f) }
            repeat(7 - shown.size) { add(swatches, View(context), 0, 40, 1f) }
            add(swatches, tool(ui.context.getString(R.string.ui_eyedropper), null, R.drawable.ic_pipette) { eyedropper() }, 0, 40, 1f)
            add(swatches, tool(ui.context.getString(R.string.ui_choose_color_set), { canvas, cx, cy, paint ->
                val r = dp(2).toFloat() + .5f; val gx = dp(5).toFloat(); val gy = dp(4).toFloat()
                setDots.forEachIndexed { i, c ->
                    paint.color = c
                    canvas.drawCircle(cx + (i % 3 - 1) * gx, cy + (if (i < 3) -gy / 2 - r / 2 else gy / 2 + r / 2), r, paint)
                }
            }, 0) { chooseSets() }, 0, 40, 1f)
        } else {
            val set = sets[page - 1]
            val names = context.resources.getStringArray(set.namesRes)
            set.colors.forEachIndexed { i, c -> add(swatches, cell(c, names[i]), 0, 40, 1f) }
            val mine = object : View(context) {
                private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                override fun onDraw(canvas: Canvas) {
                    val cx = width / 2f; val cy = height / 2f; val r = dp(12).toFloat()
                    if (chosen == myColor && chosen !in set.colors) {
                        paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(2).toFloat(); paint.color = Palette.accent
                        canvas.drawCircle(cx, cy, dp(16).toFloat(), paint)
                    }
                    paint.shader = SweepGradient(cx, cy, intArrayOf(0xFFFF3B30.toInt(), 0xFFFFCC00.toInt(), 0xFF34C759.toInt(),
                        0xFF32ADE6.toInt(), 0xFF5856D6.toInt(), 0xFFFF2D55.toInt(), 0xFFFF3B30.toInt()), null)
                    paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(4).toFloat()
                    canvas.drawCircle(cx, cy, r, paint)
                    paint.shader = null; paint.style = Paint.Style.FILL; paint.color = myColor or 0xFF000000.toInt()
                    canvas.drawCircle(cx, cy, r - dp(4), paint)
                }
            }.apply {
                contentDescription = ui.context.getString(R.string.ui_my_colors); tooltipText = ui.context.getString(R.string.ui_my_colors)
                setOnClickListener { spectrum() }
            }
            add(swatches, mine, 0, 40, 1f)
        }
        dotsRow.removeAllViews()
        for (i in first until pages) {
            val on = i == page
            val dot: View = if (i == 0) iconMark(R.drawable.ic_history, if (on) Palette.accent else Palette.quiet).apply { pad(this, 4, 4) }
                else View(context).apply { background = shape(if (on) Palette.accent else if (Palette.dark) 0xFF4A505B.toInt() else 0xFFC3C8D2.toInt(), 6) }
            val box = FrameLayout(context).apply {
                contentDescription = if (i == 0) ui.context.getString(R.string.ui_recent)
                    else if (i == gradientPage) ui.context.getString(R.string.pen_gradient_page) else context.getString(R.string.palette_number, i)
                setOnClickListener { page = i; render() }
            }
            box.addView(dot, if (i == 0) FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
                else FrameLayout.LayoutParams(dp(if (on) 9 else 7), dp(if (on) 9 else 7), Gravity.CENTER))
            add(dotsRow, box, 24, 26)
        }
    }
    swatches.swiped = { step -> page = (page + step).coerceIn(first, pages - 1); render() }
    render()
    add(col, swatches, FILL, 44)
    add(col, dotsRow, FILL, 30, top = 2)
    col
}

private class SwipeRow(context: Context) : LinearLayout(context) {
    var swiped: (Int) -> Unit = {}
    private val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var dragging = false

    private fun sideways(e: MotionEvent): Boolean {
        val dx = e.x - downX
        return abs(dx) > slop && abs(dx) > abs(e.y - downY) * 1.2f
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; dragging = false }
            MotionEvent.ACTION_MOVE -> if (!dragging && sideways(e)) {
                dragging = true
                parent?.requestDisallowInterceptTouchEvent(true)
            }
        }
        return dragging
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; dragging = false }
            MotionEvent.ACTION_MOVE -> if (!dragging && sideways(e)) dragging = true
            MotionEvent.ACTION_UP -> {
                if (dragging && abs(e.x - downX) > 2 * slop) swiped(if (e.x < downX) 1 else -1)
                dragging = false
            }
            MotionEvent.ACTION_CANCEL -> dragging = false
        }
        return true
    }
}

internal fun swatchCheck(ui: Ui, color: Int?): View = with(ui) {
    val light = color == null || (color ushr 24) < 0x80 || Color.luminance(color) > .5f
    iconMark(R.drawable.ic_check, if (light) Palette.ink else Color.WHITE).apply { pad(this, 0, 0) }
}

internal fun colorSetsButton(ui: Ui, run: () -> Unit): View = with(ui) {
    val dots = intArrayOf(0xFFFF3636.toInt(), 0xFFFFCB30.toInt(), 0xFFF7EB00.toInt(), 0xFF2FEBD2.toInt(), 0xFF3396FF.toInt(), 0xFF9933FF.toInt())
    object : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f; val cy = height / 2f
            val r = dp(3).toFloat(); val gx = dp(8).toFloat(); val gy = dp(7).toFloat()
            dots.forEachIndexed { i, c ->
                paint.color = c
                canvas.drawCircle(cx + (i % 3 - 1) * gx, cy + (if (i < 3) -gy / 2 else gy / 2), r, paint)
            }
        }
    }.apply {
        contentDescription = ui.context.getString(R.string.ui_choose_color_set); tooltipText = ui.context.getString(R.string.ui_choose_color_set)
        background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(Palette.accentA(0x24)), null, shape(Palette.paper, 20))
        setOnClickListener { run() }
    }
}

internal fun colorSetDialog(ui: Ui, chosen: List<Int>, done: (List<Int>) -> Unit) = with(ui) {
    val picked = chosen.toMutableSet()
    val list = stack().apply { pad(this, 12, 0, 12, 4) }
    ColorSets.all.forEach { set ->
        val line = row().apply {
            pad(this, 12, 0, 12, 0)
            background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(Palette.inkA(0x1A)), null, shape(Palette.paper, 0))
        }
        val check = object : View(context) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(canvas: Canvas) {
                val cx = width / 2f; val cy = height / 2f; val r = dp(11).toFloat()
                if (set.id in picked) {
                    paint.style = Paint.Style.FILL; paint.color = Palette.accent; canvas.drawCircle(cx, cy, r, paint)
                    paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(2).toFloat(); paint.color = 0xFFFFFFFF.toInt()
                    paint.strokeCap = Paint.Cap.ROUND; paint.strokeJoin = Paint.Join.ROUND
                    val p = Path(); p.moveTo(cx - r * .45f, cy + r * .02f); p.lineTo(cx - r * .1f, cy + r * .36f); p.lineTo(cx + r * .48f, cy - r * .3f)
                    canvas.drawPath(p, paint)
                } else {
                    paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(2).toFloat(); paint.color = 0xFF9AA1AD.toInt()
                    canvas.drawCircle(cx, cy, r - dp(1), paint)
                }
            }
        }
        add(line, check, 28, 28, right = 18)
        set.colors.forEach { c ->
            val cell = android.widget.FrameLayout(context)
            cell.addView(View(context).apply {
                background = shape(c, 13, Palette.swatchEdge(c))
            }, android.widget.FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))
            add(line, cell, 0, 26, 1f)
        }
        fun describe() { line.contentDescription = context.getString(R.string.palette_color_names, ColorSets.all.indexOf(set) + 1, context.resources.getStringArray(set.namesRes).joinToString(" ")) +
            if (set.id in picked) ui.context.getString(R.string.ui_selected) else "" }
        describe()
        line.setOnClickListener {
            if (set.id in picked) picked -= set.id else picked += set.id
            check.invalidate(); describe()
        }
        add(list, line, FILL, 60)
    }
    var dialog: PenDialog? = null
    dialog = PenDialog.Builder(context).setTitle(ui.context.getString(R.string.ui_choose_color_set)).setView(list)
        .setNegativeButton(ui.context.getString(R.string.c_cancel), null)
        .setPositiveButton(ui.context.getString(R.string.c_done), null)
        .show()
    dialog.getButton(PenDialog.BUTTON_POSITIVE).setOnClickListener {
        if (picked.isEmpty()) { android.widget.Toast.makeText(context, ui.context.getString(R.string.ui_choose_at_least_one_color_set), android.widget.Toast.LENGTH_SHORT).show(); return@setOnClickListener }
        dialog?.dismiss()
        done(ColorSets.all.map { it.id }.filter { it in picked })
    }
}

internal fun switchRow(ui: Ui, col: LinearLayout, label: String, on: Boolean, change: (Boolean) -> Unit) = with(ui) {
    val line = row()
    val sw = android.widget.Switch(context).apply { isChecked = on; contentDescription = label }
    add(line, text(label, 15).apply { setOnClickListener { sw.toggle() } }, 0, 44, 1f)
    sw.setOnCheckedChangeListener { _, value -> change(value) }
    add(line, sw, WRAP, WRAP)
    add(col, line, FILL, 44)
    sw
}

internal fun radioRows(ui: Ui, col: LinearLayout, options: List<Pair<String, Int>>, chosen: Int, change: (Int) -> Unit) = with(ui) {
    val group = android.widget.RadioGroup(context)
    options.forEachIndexed { i, (label, symbol) ->
        val line = row()
        val radio = android.widget.RadioButton(context).apply { id = View.generateViewId(); isChecked = i == chosen; contentDescription = label }
        add(line, radio, WRAP, WRAP, right = 6)
        if (symbol != 0) add(line, iconMark(symbol, Palette.ink).apply { pad(this, 0, 0) }, 22, 22, right = 10)
        add(line, text(label, 16), 0, 46, 1f)
        line.setOnClickListener { radio.isChecked = true }
        radio.setOnCheckedChangeListener { _, on ->
            if (!on) return@setOnCheckedChangeListener
            for (k in 0 until group.childCount) ((group.getChildAt(k) as LinearLayout).getChildAt(0) as android.widget.RadioButton).let {
                if (it !== radio) it.isChecked = false
            }
            change(i)
        }
        group.addView(line, android.widget.RadioGroup.LayoutParams(FILL, dp(46)))
    }
    add(col, group, FILL, WRAP)
}

internal fun cardHead(ui: Ui, col: LinearLayout, title: String?, lead: View? = null, actions: List<View> = emptyList(), close: () -> Unit) = with(ui) {
    val head = row()
    if (lead != null) add(head, lead, 40, 40)
    if (title != null) add(head, text(title, 18, bold = true), 0, 40, 1f, left = 4) else flex(head)
    actions.forEach { add(head, it, 40, 40, left = 2) }
    add(head, icon(R.drawable.ic_x, ui.context.getString(R.string.c_close)) { close() }.apply { background = shape(Palette.neutral, 20) }, 36, 36, left = 6)
    add(col, head, FILL, 44, bottom = 4)
}

internal fun levelOf(value: Float, lo: Float, hi: Float, curve: Float) =
    (((value - lo) / (hi - lo)).coerceIn(0f, 1f).toDouble().let { Math.pow(it, 1.0 / curve) }).toFloat()

internal fun valueAt(position: Float, lo: Float, hi: Float, curve: Float, step: Float): Float {
    val raw = lo + (hi - lo) * Math.pow(position.toDouble(), curve.toDouble()).toFloat()
    return (((raw - lo) / step).roundToInt() * step + lo).coerceIn(lo, min(hi, Float.MAX_VALUE))
}

internal data class NewNoteShape(val size: kr.penlens.domain.PaperSize, val layout: kr.penlens.domain.NoteLayout)

internal fun templateDialog(ui: Ui, title: String, current: kr.penlens.render.PaperTemplate, aspect: Float, sameForNew: Boolean,
                            action: String, startShape: NewNoteShape? = null,
                            apply: (kr.penlens.render.PaperTemplate, Boolean, NewNoteShape?) -> Unit) = with(ui) {
    val templates = kr.penlens.render.PaperTemplate.entries
    var picked = current
    var group = picked.group
    val col = stack().apply { pad(this, 20, 16, 20, 8) }
    var dialog: PenDialog? = null
    cardHead(ui, col, title) { dialog?.dismiss() }
    val tabs = row().apply { background = shape(Palette.neutral, 22); pad(this, 4, 4) }
    add(col, tabs, FILL, 48, top = 4, bottom = 10)
    val roomy = context.resources.configuration.screenWidthDp >= 700
    val grid = android.widget.GridView(context).apply {
        numColumns = if (roomy) 4 else 3
        verticalSpacing = dp(14); horizontalSpacing = dp(14); stretchMode = android.widget.GridView.STRETCH_COLUMN_WIDTH
        selector = android.graphics.drawable.ColorDrawable(0)
    }
    val tile = if (roomy) 132 else 96
    var chosenShape = startShape
    fun sheetHeight() = (tile / (chosenShape?.size?.aspect ?: aspect)).toInt().coerceIn(70, 190)
    var sheetH = sheetHeight()
    fun gridHeight() = if (startShape != null && sheetH > 120) ((sheetH + 44) * 1.45f).toInt() + 20 else (sheetH + 44) * 2 + 20
    var items = templates.filter { it.group == group }
    val adapter = object : android.widget.BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(i: Int) = items[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, convert: View?, parent: android.view.ViewGroup): View = with(ui) {
            val t = items[i]
            val cell = stack().apply { gravity = Gravity.CENTER_HORIZONTAL }
            val sheet = object : View(context) {
                private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                override fun onDraw(canvas: Canvas) {
                    val r = RectF(dp(3).toFloat(), dp(3).toFloat(), width - dp(3).toFloat(), height - dp(3).toFloat())
                    paint.style = Paint.Style.FILL; paint.color = 0xFFFFFFFF.toInt()
                    canvas.drawRoundRect(r, dp(6).toFloat(), dp(6).toFloat(), paint)
                    canvas.save(); canvas.clipRect(r); t.draw(canvas, r, paint); canvas.restore()
                    paint.style = Paint.Style.STROKE; paint.strokeWidth = dp(if (t == picked) 3 else 1).toFloat()
                    paint.color = if (t == picked) Palette.accent else Palette.border
                    canvas.drawRoundRect(r, dp(6).toFloat(), dp(6).toFloat(), paint)
                }
            }
            add(cell, sheet, FILL, sheetH)
            add(cell, text(context.templateName(t), 14, if (t == picked) Palette.accent else Palette.ink, t == picked).apply {
                gravity = Gravity.CENTER }, FILL, 24, top = 6)
            cell.contentDescription = context.templateName(t) + if (t == picked) ui.context.getString(R.string.ui_selected_2) else ""
            cell
        }
    }
    grid.adapter = adapter
    fun paintTabs() {
        tabs.removeAllViews()
        kr.penlens.render.PaperTemplate.GROUPS.forEach { g ->
            val on = g == group
            add(tabs, button(context.getString(when (g) { "기본" -> R.string.paper_group_basic; "학업" -> R.string.paper_group_study; else -> R.string.paper_group_plan }), size = 15) { group = g; items = templates.filter { it.group == g }; paintTabs(); adapter.notifyDataSetChanged() }.apply {
                background = shape(if (on) Palette.paper else 0, 20, if (on) Palette.border else null)
                setTextColor(if (on) Palette.ink else Palette.muted)
            }, 0, 40, 1f)
        }
    }
    paintTabs()
    grid.setOnItemClickListener { _, _, i, _ -> picked = items[i]; adapter.notifyDataSetChanged() }
    add(col, grid, FILL, gridHeight())
    if (startShape != null) {
        fun choice(label: String, options: List<String>, chosen: () -> Int, pick: (Int) -> Unit) {
            val line = row().apply { gravity = Gravity.CENTER_VERTICAL }
            add(line, text(label, 14, Palette.muted, true), 0, WRAP, 1f)
            val pills = row().apply { background = shape(Palette.neutral, 20); pad(this, 3, 3) }
            fun paint() {
                pills.removeAllViews()
                options.forEachIndexed { i, name ->
                    val on = i == chosen()
                    add(pills, button(name, size = 14) { pick(i); paint() }.apply {
                        background = shape(if (on) Palette.paper else 0, 18, if (on) Palette.border else null)
                        setTextColor(if (on) Palette.ink else Palette.muted)
                        contentDescription = label + ", " + name + if (on) ui.context.getString(R.string.ui_selected_2) else ""
                    }, WRAP, 38)
                }
            }
            paint()
            add(line, pills, WRAP, 44)
            add(col, line, FILL, 48, top = 2)
        }
        val sizes = listOf(kr.penlens.domain.PaperSize.PORTRAIT, kr.penlens.domain.PaperSize.LANDSCAPE)
        choice(ui.context.getString(R.string.ui_paper_orientation),
            listOf(ui.context.getString(R.string.paper_portrait), ui.context.getString(R.string.paper_landscape)),
            { sizes.indexOf(chosenShape!!.size).coerceAtLeast(0) }) { i ->
            chosenShape = chosenShape!!.copy(size = sizes[i])
            sheetH = sheetHeight()
            grid.layoutParams = grid.layoutParams.apply { height = dp(gridHeight()) }
            adapter.notifyDataSetChanged()
        }
        val layouts = listOf(kr.penlens.domain.NoteLayout.CONTINUOUS, kr.penlens.domain.NoteLayout.SINGLE)
        choice(ui.context.getString(R.string.psettings_turn),
            listOf(ui.context.getString(R.string.psettings_vertical), ui.context.getString(R.string.psettings_horizontal)),
            { layouts.indexOf(chosenShape!!.layout).coerceAtLeast(0) }) { i -> chosenShape = chosenShape!!.copy(layout = layouts[i]) }
    }
    val same = android.widget.CheckBox(context).apply { text = ui.context.getString(R.string.ui_use_this_style_for_new_notes); isChecked = sameForNew; textSize = 15f }
    add(col, same, FILL, 44, top = 4)
    add(col, button(action, style = "primary", size = 16) {
        dialog?.dismiss()
        apply(picked, same.isChecked, chosenShape)
    }, FILL, 48, top = 6)
    dialog = PenDialog.Builder(context).setView(col).setWidth(if (roomy) 640 else PenDialog.ALERT).show()
}
