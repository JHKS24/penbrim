package kr.penlens.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import kr.penlens.R
import kotlin.math.abs
import kotlin.math.roundToInt

@SuppressLint("ViewConstructor")
internal class FloatCard(
    private val ui: Ui,
    val key: String,
    private val startWidth: Int,
    private val startHeight: Int = 0,
    private val minWidth: Int = 260,
    private val minHeight: Int = 96,
    private val maxShare: Float = .5f,
) : FrameLayout(ui.context) {
    private val prefs = ui.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    val header: LinearLayout = ui.row()
    val title: TextView = ui.text("", 13, Palette.muted, bold = true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
    var pillText: CharSequence? = null
        set(value) { field = value; if (folded) pill.text = value ?: title.text }
    private val pill: TextView = ui.text("", 13, Palette.ink, bold = true).apply {
        maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; maxWidth = ui.dp(300)
    }
    val actions: LinearLayout = ui.row()
    val body = FrameLayout(ui.context)
    val footer: LinearLayout = ui.stack()

    private val column = ui.stack()
    private val grip = Grip()
    private val foldButton = ui.icon(R.drawable.ic_chevron_up, ui.context.getString(R.string.float_fold), tint = Palette.muted) { setFolded(!folded) }
    private val glassButton: android.widget.ImageButton = ui.icon(R.drawable.ic_blend, ui.context.getString(R.string.float_glass), tint = Palette.muted) { openGlass(glassAnchor()) }
    private var closeButton: View? = null

    var placed = prefs.getBoolean("$key.placed", false); private set
    var folded = prefs.getBoolean("$key.fold", false); private set
    var paper = prefs.getFloat("$key.paper", 1f).coerceIn(MIN_PAPER, 1f); private set
    private var widthDp = prefs.getInt("$key.w", 0)
    private var heightDp = prefs.getInt("$key.h", 0)
    private var resizing = false
    private var shareX = prefs.getFloat("$key.x", .5f)
    private var shareY = prefs.getFloat("$key.y", .5f)
    var autoPlacer: ((parentWidth: Int, parentHeight: Int, width: Int, height: Int) -> android.graphics.PointF?)? = null

    var onChanged: (() -> Unit)? = null
    var onPlaced: (() -> Unit)? = null

    private fun glassAnchor(): View = glassButton

    var dimmed = false
        private set

    fun setDimmed(dim: Boolean) {
        if (dimmed == dim) return
        dimmed = dim
        animate().alpha(if (dim) DIM_ALPHA else 1f).setDuration(Motion.ms(if (dim) 120L else 220L)).start()
    }

    override fun dispatchTouchEvent(e: MotionEvent): Boolean = if (dimmed) false else super.dispatchTouchEvent(e)

    fun hit(x: Float, y: Float) = visibility == View.VISIBLE &&
        x >= left + translationX && x < left + translationX + width && y >= top + translationY && y < top + translationY + height

    init {
        clipChildren = false
        elevation = ui.dp(8).toFloat()
        isClickable = true
        isFocusable = false
        ui.pad(column, 0, 0, 0, 0)
        val grabber = object : View(ui.context) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(canvas: Canvas) {
                paint.color = Palette.inkA(0x40)
                val w = ui.dp(32).toFloat(); val h = ui.dp(4).toFloat()
                canvas.drawRoundRect((width - w) / 2f, (height - h) / 2f, (width + w) / 2f, (height + h) / 2f, h / 2f, h / 2f, paint)
            }
        }.apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        column.addView(grabber, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ui.dp(10)))
        ui.pad(header, 14, 0, 4, 0)
        ui.add(header, title, 0, 40, 1f)
        ui.add(header, pill, WRAP, 40, right = 4)
        ui.add(header, actions, WRAP, 40)
        ui.add(header, glassButton, 40, 40)
        ui.add(header, foldButton, 40, 40)
        column.addView(header, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        column.addView(body, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        column.addView(footer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(column, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(grip, LayoutParams(ui.dp(28), ui.dp(28), Gravity.BOTTOM or Gravity.END))
        val mover = Mover()
        header.setOnTouchListener(mover)
        title.setOnTouchListener(mover)
        pill.setOnTouchListener(mover)
        grabber.setOnTouchListener(mover)
        paint()
        applyFold()
    }

    fun closable(description: String, close: () -> Unit) {
        closeButton?.let { header.removeView(it) }
        val x = ui.icon(R.drawable.ic_x, description, tint = Palette.muted) { close() }
        closeButton = x
        ui.add(header, x, 40, 40)
    }

    fun paint() {
        background = ui.shape(Palette.glass((paper * 255).roundToInt().coerceIn(0, 255)), 16, Palette.border)
        title.setTextColor(Palette.muted)
        grip.invalidate()
    }

    fun setFolded(fold: Boolean) {
        if (folded == fold) return
        folded = fold
        prefs.edit().putBoolean("$key.fold", fold).apply()
        applyFold()
        requestLayout()
        post { place(); onChanged?.invoke() }
    }

    private fun applyFold() {
        body.visibility = if (folded) View.GONE else View.VISIBLE
        footer.visibility = if (folded) View.GONE else View.VISIBLE
        grip.visibility = if (folded) View.GONE else View.VISIBLE
        title.visibility = if (folded) View.GONE else View.VISIBLE
        pill.visibility = if (folded) View.VISIBLE else View.GONE
        pill.text = pillText ?: title.text
        actions.visibility = if (folded) View.GONE else View.VISIBLE
        glassButton.visibility = if (folded) View.GONE else View.VISIBLE
        foldButton.setImageResource(if (folded) R.drawable.ic_chevron_down else R.drawable.ic_chevron_up)
        val words = context.getString(if (folded) R.string.float_unfold else R.string.float_fold)
        foldButton.contentDescription = words; foldButton.tooltipText = words
    }

    fun follow() {
        placed = false
        prefs.edit().putBoolean("$key.placed", false).apply()
        place()
        onChanged?.invoke()
    }

    fun place() {
        val parent = parent as? View ?: return
        if (parent.width == 0 || width == 0 || resizing) return
        val m = ui.dp(8).toFloat()
        val roomX = (parent.width - width - 2 * m).coerceAtLeast(0f)
        val roomY = (parent.height - height - 2 * m).coerceAtLeast(0f)
        val x: Float; val y: Float
        if (placed) { x = m + shareX * roomX; y = m + shareY * roomY }
        else {
            val auto = autoPlacer?.invoke(parent.width, parent.height, width, height)
            x = (auto?.x ?: (parent.width - width) / 2f).coerceIn(m, m + roomX)
            y = (auto?.y ?: (parent.height - height - ui.dp(60).toFloat())).coerceIn(m, m + roomY)
        }
        translationX = x; translationY = y
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val parent = parent as? View
        val pw = parent?.width?.takeIf { it > 0 } ?: MeasureSpec.getSize(widthMeasureSpec)
        val ph = parent?.height?.takeIf { it > 0 } ?: MeasureSpec.getSize(heightMeasureSpec)
        val m = ui.dp(16)
        val w = ui.dp(if (widthDp > 0) widthDp else startWidth).coerceIn(minOf(ui.dp(minWidth), pw - m), maxOf(ui.dp(minWidth), pw - m))
        val wSpec = MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY)
        if (folded) {
            header.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(ph, MeasureSpec.AT_MOST))
            val pw2 = header.measuredWidth.coerceIn(minOf(ui.dp(140), w), w)
            val top = ui.dp(10) + header.measuredHeight.coerceAtLeast(ui.dp(40))
            super.onMeasure(MeasureSpec.makeMeasureSpec(pw2, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(top, MeasureSpec.EXACTLY))
            return
        }
        val fixed = if (heightDp > 0) heightDp else startHeight
        if (fixed > 0) {
            val h = ui.dp(fixed).coerceIn(minOf(ui.dp(minHeight), ph - m), maxOf(ui.dp(minHeight), ph - m))
            super.onMeasure(wSpec, MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
        } else {
            val cap = (ph * maxShare).toInt().coerceAtLeast(ui.dp(minHeight))
            column.measure(wSpec, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST))
            val bodyNatural = run {
                body.measure(wSpec, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST))
                body.measuredHeight
            }
            val chrome = ui.dp(10) + header.measuredHeight + footer.measuredHeight
            val h = (chrome + bodyNatural).coerceIn(ui.dp(minHeight), cap)
            super.onMeasure(wSpec, MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (changed) post { place() }
    }

    private fun openGlass(anchor: View) {
        val box = ui.stack()
        val row = ui.row()
        val label = ui.text(context.getString(R.string.float_glass_value, (paper * 100).roundToInt()), 14, Palette.ink)
        ui.add(row, label, WRAP, 32)
        box.addView(row)
        val bar = SeekBar(context).apply {
            max = 100 - (MIN_PAPER * 100).roundToInt()
            progress = ((paper - MIN_PAPER) * 100).roundToInt()
            contentDescription = context.getString(R.string.float_glass)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, value: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    setPaper(MIN_PAPER + value / 100f)
                    label.text = context.getString(R.string.float_glass_value, (paper * 100).roundToInt())
                }
                override fun onStartTrackingTouch(s: SeekBar?) = Unit
                override fun onStopTrackingTouch(s: SeekBar?) = Unit
            })
        }
        ui.add(box, bar, 240, 40)
        val quick = ui.row()
        for (v in listOf(100, 80, 60, 40)) ui.add(quick, ui.button("$v%", style = "outline", size = 13) {
            setPaper(v / 100f)
            bar.progress = ((paper - MIN_PAPER) * 100).roundToInt()
            label.text = context.getString(R.string.float_glass_value, v)
        }, WRAP, 34, right = 6)
        ui.add(box, quick, WRAP, WRAP, top = 4)
        val fade = android.widget.CheckBox(context).apply {
            text = context.getString(R.string.float_dim_writing); textSize = 14f; setTextColor(Palette.ink)
            isChecked = dimWhileWriting(context)
            setOnCheckedChangeListener { _, on -> context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(DIM_KEY, on).apply() }
        }
        ui.add(box, fade, WRAP, 40, top = 6)
        ui.popover(anchor, box, focusable = true)
    }

    fun setPaper(value: Float) {
        paper = value.coerceIn(MIN_PAPER, 1f)
        prefs.edit().putFloat("$key.paper", paper).apply()
        paint()
        onChanged?.invoke()
    }

    private fun savePlace() {
        val parent = parent as? View ?: return
        val m = ui.dp(8).toFloat()
        val roomX = (parent.width - width - 2 * m)
        val roomY = (parent.height - height - 2 * m)
        shareX = if (roomX > 0f) ((translationX - m) / roomX).coerceIn(0f, 1f) else .5f
        shareY = if (roomY > 0f) ((translationY - m) / roomY).coerceIn(0f, 1f) else .5f
        prefs.edit().putBoolean("$key.placed", true).putFloat("$key.x", shareX).putFloat("$key.y", shareY).apply()
    }

    private inner class Mover : OnTouchListener {
        private var downX = 0f; private var downY = 0f
        private var startX = 0f; private var startY = 0f
        private var moving = false
        private val slop = ViewConfiguration.get(context).scaledTouchSlop

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(v: View, e: MotionEvent): Boolean {
            val parent = parent as? View ?: return false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = translationX; startY = translationY; moving = false
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (!moving && abs(dx) + abs(dy) > slop) moving = true
                    if (moving) {
                        val m = ui.dp(8).toFloat()
                        translationX = (startX + dx).coerceIn(m, maxOf(m, parent.width - width - m))
                        translationY = (startY + dy).coerceIn(m, maxOf(m, parent.height - height - m))
                        onChanged?.invoke()
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (moving) {
                        val was = placed
                        placed = true
                        savePlace()
                        if (!was) onPlaced?.invoke()
                        onChanged?.invoke()
                    } else if (v === header || v === title) {
                        setFolded(!folded)
                    }
                    moving = false
                    return true
                }
                MotionEvent.ACTION_CANCEL -> { if (moving) { placed = true; savePlace() }; moving = false; return true }
            }
            return false
        }
    }

    private inner class Grip : View(ui.context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
        private var downX = 0f; private var downY = 0f
        private var startW = 0; private var startH = 0

        init {
            contentDescription = context.getString(R.string.float_resize)
            isClickable = true
        }

        override fun onDraw(canvas: Canvas) {
            paint.color = Palette.inkA(0x55); paint.strokeWidth = ui.dp(1).toFloat() * 1.6f
            val e = width - ui.dp(7).toFloat(); val b = height - ui.dp(7).toFloat()
            for (i in 1..3) {
                val d = ui.dp(4).toFloat() * i
                canvas.drawLine(e - d, b, e, b - d, paint)
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            val parent = this@FloatCard.parent as? View ?: return false
            val density = resources.displayMetrics.density
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startW = this@FloatCard.width; startH = this@FloatCard.height
                    resizing = true
                    parent.parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val m = ui.dp(8)
                    val w = (startW + (e.rawX - downX)).toInt().coerceIn(ui.dp(minWidth), (parent.width - translationXInt() - m).coerceAtLeast(ui.dp(minWidth)))
                    val h = (startH + (e.rawY - downY)).toInt().coerceIn(ui.dp(minHeight), (parent.height - translationYInt() - m).coerceAtLeast(ui.dp(minHeight)))
                    widthDp = (w / density).roundToInt(); heightDp = (h / density).roundToInt()
                    this@FloatCard.requestLayout()
                    onChanged?.invoke()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    prefs.edit().putInt("$key.w", widthDp).putInt("$key.h", heightDp).apply()
                    if (!placed) { placed = true; onPlaced?.invoke() }
                    post { savePlace(); resizing = false }
                    onChanged?.invoke()
                    return true
                }
            }
            return false
        }

        private fun translationXInt() = this@FloatCard.translationX.toInt()
        private fun translationYInt() = this@FloatCard.translationY.toInt()
    }

    companion object {
        const val PREFS = "penlens-float"
        const val MIN_PAPER = .3f
        const val DIM_ALPHA = .28f
        private const val DIM_KEY = "dimWhileWriting"

        fun dimWhileWriting(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(DIM_KEY, true)
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}

internal class WritingFrame(context: Context) : FrameLayout(context) {
    private var writing = false
    private val undim = Runnable { cards().forEach { it.setDimmed(false) } }

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        if (e.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS) when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val cards = cards()
                if (cards.isNotEmpty() && FloatCard.dimWhileWriting(context) && cards.none { !it.dimmed && it.hitIn(this, e.x, e.y) }) {
                    removeCallbacks(undim)
                    cards.forEach { it.setDimmed(true) }
                    writing = true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (writing) { writing = false; postDelayed(undim, 900) }
        }
        return super.dispatchTouchEvent(e)
    }

    private fun cards(): List<FloatCard> {
        val found = mutableListOf<FloatCard>()
        for (i in 0 until childCount) when (val child = getChildAt(i)) {
            is FloatCard -> found += child
            is ViewGroup -> if (child.visibility == View.VISIBLE) for (j in 0 until child.childCount) (child.getChildAt(j) as? FloatCard)?.let { found += it }
        }
        return found.filter { it.visibility == View.VISIBLE }
    }

    private fun FloatCard.hitIn(frame: View, x: Float, y: Float): Boolean {
        val layer = parent as? View ?: return false
        return if (layer === frame) hit(x, y) else hit(x - layer.left, y - layer.top)
    }
}
