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
import kotlin.math.roundToInt

internal class FloatPosition(private val target: View, private val key: String) : View.OnTouchListener {
    private val prefs = target.context.getSharedPreferences(FloatCard.PREFS, Context.MODE_PRIVATE)
    private val margin = 8 * target.resources.displayMetrics.density
    private val slop = ViewConfiguration.get(target.context).scaledTouchSlop
    private var downX = 0f; private var downY = 0f
    private var startX = 0f; private var startY = 0f
    private var moving = false
    var resizing = false
    var placed = prefs.getBoolean("$key.placed", false); private set
    private var shareX = prefs.getFloat("$key.x", .5f)
    private var shareY = prefs.getFloat("$key.y", .5f)
    var autoPlacer: ((Int, Int, Int, Int) -> android.graphics.PointF?)? = null
    var onChanged: (() -> Unit)? = null
    var onPlaced: (() -> Unit)? = null

    init {
        val layout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> place() }
        target.addOnLayoutChangeListener(layout)
        target.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { (v.parent as? View)?.addOnLayoutChangeListener(layout) }
            override fun onViewDetachedFromWindow(v: View) { (v.parent as? View)?.removeOnLayoutChangeListener(layout) }
        })
    }

    fun follow() {
        placed = false
        target.translationX = 0f; target.translationY = 0f
        prefs.edit().putBoolean("$key.placed", false).apply()
        place()
        onChanged?.invoke()
    }

    fun place() {
        val parent = target.parent as? View ?: return
        if (moving || resizing || target.width == 0 || target.visibility == View.GONE) return
        val roomX = (parent.width - target.width - 2 * margin).coerceAtLeast(0f)
        val roomY = (parent.height - target.height - 2 * margin).coerceAtLeast(0f)
        if (placed) {
            target.x = margin + shareX * roomX
            target.y = margin + shareY * roomY
        } else {
            val at = autoPlacer?.invoke(parent.width, parent.height, target.width, target.height) ?: return
            target.x = at.x.coerceIn(margin, margin + roomX)
            target.y = at.y.coerceIn(margin, margin + roomY)
        }
    }

    fun save() {
        val parent = target.parent as? View ?: return
        val roomX = parent.width - target.width - 2 * margin
        val roomY = parent.height - target.height - 2 * margin
        if (roomX > 0) shareX = ((target.x - margin) / roomX).coerceIn(0f, 1f)
        if (roomY > 0) shareY = ((target.y - margin) / roomY).coerceIn(0f, 1f)
        prefs.edit().putBoolean("$key.placed", true).putFloat("$key.x", shareX).putFloat("$key.y", shareY).apply()
        if (!placed) { placed = true; onPlaced?.invoke() }
        onChanged?.invoke()
    }

    fun bind(grip: View) {
        grip.isClickable = true
        grip.setOnTouchListener(this)
    }

    override fun onTouch(v: View, e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.rawX; downY = e.rawY; startX = target.x; startY = target.y
                moving = false
                v.parent.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                val dx = e.rawX - downX; val dy = e.rawY - downY
                if (!moving && kotlin.math.hypot(dx, dy) > slop) {
                    moving = true
                    v.cancelLongPress()
                    v.isPressed = false
                }
                if (moving) {
                    val parent = target.parent as View
                    target.x = (startX + dx).coerceIn(margin, maxOf(margin, parent.width - target.width - margin))
                    target.y = (startY + dy).coerceIn(margin, maxOf(margin, parent.height - target.height - margin))
                    if (e.actionMasked == MotionEvent.ACTION_UP) {
                        moving = false
                        save()
                        return true
                    }
                    onChanged?.invoke()
                }
            }
            MotionEvent.ACTION_CANCEL -> if (moving) {
                moving = false
                target.x = startX; target.y = startY
                return true
            }
        }
        return moving
    }
}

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
    var onFoldChanged: (() -> Unit)? = null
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

    val position = FloatPosition(this, key).apply {
        autoPlacer = { pw, ph, w, h -> android.graphics.PointF((pw - w) / 2f, (ph - h - ui.dp(60)).toFloat()) }
    }
    var folded = prefs.getBoolean("$key.fold", false); private set
    var paper = prefs.getFloat("$key.paper", 1f).coerceIn(MIN_PAPER, 1f); private set
    private var widthDp = prefs.getInt("$key.w", 0)
    private var heightDp = prefs.getInt("$key.h", 0)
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
        listOf(header, title, pill, grabber).forEach(position::bind)
        listOf(header, title, pill).forEach { it.setOnClickListener { setFolded(!folded) } }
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
        onFoldChanged?.invoke()
        requestLayout()
        post { position.place(); position.onChanged?.invoke() }
    }

    private fun applyFold() {
        body.visibility = if (folded) View.GONE else View.VISIBLE
        footer.visibility = if (folded) View.GONE else View.VISIBLE
        grip.visibility = if (folded) View.GONE else View.VISIBLE
        title.visibility = if (folded) View.GONE else View.VISIBLE
        pill.visibility = if (folded) View.VISIBLE else View.GONE
        pill.text = title.text
        actions.visibility = if (folded) View.GONE else View.VISIBLE
        glassButton.visibility = if (folded) View.GONE else View.VISIBLE
        foldButton.setImageResource(if (folded) R.drawable.ic_chevron_down else R.drawable.ic_chevron_up)
        val words = context.getString(if (folded) R.string.float_unfold else R.string.float_fold)
        foldButton.contentDescription = words; foldButton.tooltipText = words
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val pw = (MeasureSpec.getSize(widthMeasureSpec) - ui.dp(16)).coerceAtLeast(1)
        val ph = (MeasureSpec.getSize(heightMeasureSpec) - ui.dp(16)).coerceAtLeast(1)
        val w = ui.dp(if (widthDp > 0) widthDp else startWidth).coerceIn(minOf(ui.dp(minWidth), pw), pw)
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
            val h = ui.dp(fixed).coerceIn(minOf(ui.dp(minHeight), ph), ph)
            super.onMeasure(wSpec, MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
        } else {
            val cap = (ph * maxShare).toInt().coerceIn(minOf(ui.dp(minHeight), ph), ph)
            column.measure(wSpec, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST))
            val bodyNatural = run {
                body.measure(wSpec, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST))
                body.measuredHeight
            }
            val chrome = ui.dp(10) + header.measuredHeight + footer.measuredHeight
            val h = (chrome + bodyNatural).coerceIn(minOf(ui.dp(minHeight), cap), cap)
            super.onMeasure(wSpec, MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
        }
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
        position.onChanged?.invoke()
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
                    position.resizing = true
                    parent.parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val m = ui.dp(8)
                    val w = (startW + (e.rawX - downX)).toInt().coerceIn(ui.dp(minWidth), (parent.width - translationXInt() - m).coerceAtLeast(ui.dp(minWidth)))
                    val h = (startH + (e.rawY - downY)).toInt().coerceIn(ui.dp(minHeight), (parent.height - translationYInt() - m).coerceAtLeast(ui.dp(minHeight)))
                    widthDp = (w / density).roundToInt(); heightDp = (h / density).roundToInt()
                    this@FloatCard.requestLayout()
                    position.onChanged?.invoke()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    prefs.edit().putInt("$key.w", widthDp).putInt("$key.h", heightDp).apply()
                    post { position.resizing = false; position.save() }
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
        if (e.actionMasked == MotionEvent.ACTION_DOWN)
            isMotionEventSplittingEnabled = findFocus() !is PageTextEditor.PageEditText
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
