package kr.penlens.ui

import android.app.Dialog
import android.content.Context
import android.content.DialogInterface
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Looper
import android.text.InputType
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView

private const val RADIUS = 26
private const val INSET_H = 10
private const val INSET_V = 8
private val RIPPLE get() = Palette.inkA(0x1F)
private const val MEDIUM = "sans-serif-medium"

private fun ripple(ui: Ui, radius: Int) =
    RippleDrawable(ColorStateList.valueOf(RIPPLE), null, ui.shape(Palette.paper, radius))

private fun windowWidth(ui: Ui, cardDp: Int): Int =
    minOf(ui.context.resources.displayMetrics.widthPixels, ui.dp(cardDp + 2 * INSET_H))

private fun placeWindow(dialog: Dialog, ui: Ui, cardDp: Int) {
    val win = dialog.window ?: return
    val config = ui.context.resources.configuration
    val centred = config.smallestScreenWidthDp >= 600 || config.orientation == Configuration.ORIENTATION_LANDSCAPE
    win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
    win.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
    win.setDimAmount(.18f)
    win.setLayout(windowWidth(ui, cardDp), ViewGroup.LayoutParams.WRAP_CONTENT)
    win.setGravity(if (centred) Gravity.CENTER else Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
    @Suppress("DEPRECATION")
    win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
}

private fun framed(ui: Ui, card: View): FrameLayout {
    card.background = ui.shape(Palette.paper, RADIUS)
    card.elevation = ui.dp(8).toFloat()
    card.clipToOutline = true
    return FrameLayout(ui.context).apply {
        ui.pad(this, INSET_H, INSET_V)
        clipToPadding = false
        addView(card, FrameLayout.LayoutParams(FILL, WRAP))
    }
}

internal class PenDialog private constructor(context: Context) : Dialog(context) {

    companion object {
        const val BUTTON_POSITIVE = DialogInterface.BUTTON_POSITIVE
        const val BUTTON_NEGATIVE = DialogInterface.BUTTON_NEGATIVE
        const val BUTTON_NEUTRAL = DialogInterface.BUTTON_NEUTRAL
        const val ALERT = 400
        const val ROOMY = 600
    }

    private val ui = Ui(context)
    private val buttons = HashMap<Int, Button>()
    private var field: EditText? = null

    fun getButton(which: Int): Button = buttons.getOrPut(which) { actionButton("", 17, 12) }

    private fun build(b: Builder) {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setCancelable(b.cancelable)
        b.onCancel?.let { setOnCancelListener(it) }
        b.onDismiss?.let { setOnDismissListener(it) }

        val hasTitle = !b.title.isNullOrEmpty()
        val hasMessage = !b.message.isNullOrEmpty()
        val hasList = b.items != null || b.choices != null
        val buttonSpecs = listOfNotNull(
            b.neutral?.let { Triple(BUTTON_NEUTRAL, it, b.neutralClick) },
            b.negative?.let { Triple(BUTTON_NEGATIVE, it, b.negativeClick) },
            b.positive?.let { Triple(BUTTON_POSITIVE, it, b.positiveClick) },
        )
        val hasButtons = buttonSpecs.isNotEmpty()
        val bare = !hasTitle && !hasMessage && !hasList && !hasButtons
        val card = CardColumn(context, if (bare) CardColumn.ANY else (context.resources.displayMetrics.heightPixels * .8f).toInt())

        if (hasTitle) {
            val row = ui.row()
            ui.pad(row, 24, 24, 24, 12)
            b.icon?.let { icon ->
                ui.add(row, ImageView(context).apply { setImageDrawable(icon); scaleType = ImageView.ScaleType.FIT_CENTER }, 32, 32, right = 8)
            }
            val title = ui.text("", 17, Palette.ink, bold = true).apply {
                text = b.title
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
            }
            ui.add(row, title, 0, WRAP, 1f)
            ui.add(card, row, FILL, WRAP)
        }

        val body = ui.stack()
        if (hasMessage) {
            val message = ui.text("", 14, Palette.muted).apply {
                text = b.message
                gravity = Gravity.START
                setLineSpacing(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 4f, resources.displayMetrics), 1f)
            }
            ui.pad(message, 24, if (hasTitle) 0 else 24, 24, 16)
            ui.add(body, message, FILL, WRAP)
        }
        val listTop = if (hasTitle || hasMessage) 0 else 24
        val listBottom = if (hasButtons) 16 else 20
        b.items?.let { labels ->
            val list = ui.stack()
            ui.pad(list, 0, listTop, 0, listBottom)
            labels.forEachIndexed { index, label ->
                val row = ui.text("", 17, Palette.ink).apply {
                    text = label
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    minHeight = ui.dp(48)
                    background = ripple(ui, 0)
                    setOnClickListener { b.itemsClick?.onClick(this@PenDialog, index); dismiss() }
                }
                ui.pad(row, 24, 14)
                ui.add(list, row, FILL, WRAP)
            }
            ui.add(body, list, FILL, WRAP)
        }
        b.choices?.let { labels ->
            val list = ui.stack()
            ui.pad(list, 0, listTop, 0, listBottom)
            val dots = ArrayList<RadioDot>()
            labels.forEachIndexed { index, label ->
                val row = ui.row().apply { minimumHeight = ui.dp(48); background = ripple(ui, 0) }
                ui.pad(row, 22, 14, 24, 14)
                val dot = RadioDot(context, ui).apply { checked(index == b.checked) }
                ui.add(row, dot, 20, 20, right = 14)
                ui.add(row, ui.text("", 17, Palette.ink).apply { text = label; gravity = Gravity.START }, 0, WRAP, 1f)
                dots += dot
                row.setOnClickListener {
                    dots.forEachIndexed { i, d -> d.checked(i == index) }
                    b.choicesClick?.onClick(this@PenDialog, index)
                }
                ui.add(list, row, FILL, WRAP)
            }
            ui.add(body, list, FILL, WRAP)
        }
        b.view?.let { view ->
            (view.parent as? ViewGroup)?.removeView(view)
            val holder = FrameLayout(context)
            val side = if (bare || ownInset(view) >= ui.dp(12)) 0 else 24
            ui.pad(holder, side, if (bare || hasTitle || hasMessage || hasList) 0 else 24, side, if (bare) 0 else 16)
            holder.addView(view, FrameLayout.LayoutParams(FILL, WRAP))
            ui.add(body, holder, FILL, WRAP)
        }
        if (body.childCount > 0) {
            val scroll = CappedScroll(context).apply {
                overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                isVerticalScrollBarEnabled = true
                isScrollbarFadingEnabled = true
                addView(body, FrameLayout.LayoutParams(FILL, WRAP))
            }
            ui.add(card, scroll, FILL, WRAP, bottom = if (bare || hasButtons) 0 else 4)
            card.body = scroll
        }

        if (hasButtons) {
            val three = buttonSpecs.size == 3
            val size = if (three) 16 else 17
            val side = if (three) 15 else 12
            val stacked = !fitsInRow(buttonSpecs.map { it.second }, size, side, b.width)
            val bar = if (stacked) ui.stack() else ui.row()
            ui.pad(bar, 24, 0, 24, 20)
            val order = if (stacked) buttonSpecs.reversed() else buttonSpecs
            order.forEachIndexed { i, (which, label, click) ->
                if (i > 0 && !stacked) {
                    ui.add(bar, View(context).apply { setBackgroundColor((Palette.ink and 0x00FFFFFF) or 0x3B000000) }, 1, 16)
                }
                val button = actionButton(label, size, side).apply {
                    setOnClickListener { click?.onClick(this@PenDialog, which); dismiss() }
                }
                buttons[which] = button
                if (stacked) ui.add(bar, button, FILL, WRAP) else ui.add(bar, button, WRAP, WRAP, 1f)
            }
            ui.add(card, bar, FILL, WRAP)
        }
        setContentView(framed(ui, card))
        placeWindow(this, ui, b.width)
        field = b.view?.let(::firstField)
        if (field != null) {
            @Suppress("DEPRECATION")
            window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
    }

    override fun show() {
        super.show()
        field?.let {
            if (it.hasFocus()) return@let
            it.requestFocus()
            if (it.inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE == 0) it.selectAll() else it.setSelection(it.length())
        }
    }

    private fun firstField(view: View): EditText? = when (view) {
        is EditText -> view.takeIf { it.isEnabled && it.visibility == View.VISIBLE }
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { firstField(view.getChildAt(it)) }
        else -> null
    }

    private fun ownInset(view: View): Int {
        val child = (view as? ScrollView)?.getChildAt(0)
        return maxOf(view.paddingLeft, if (view is ViewGroup && view !is TextView) child?.paddingLeft ?: 0 else 0)
    }

    private fun fitsInRow(labels: List<CharSequence>, size: Int, side: Int, cardDp: Int): Boolean {
        val paint = TextPaint().apply {
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, size.toFloat(), context.resources.displayMetrics)
            typeface = Typeface.create(MEDIUM, Typeface.NORMAL)
        }
        val room = windowWidth(ui, cardDp) - ui.dp(2 * INSET_H) - ui.dp(48) - (labels.size - 1) * ui.dp(1)
        return labels.sumOf { (paint.measureText(it.toString()) + ui.dp(2 * side)).toDouble() } <= room
    }

    private fun actionButton(label: CharSequence, size: Int, side: Int): Button = Button(context).apply {
        text = label
        textSize = size.toFloat()
        setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf((Palette.ink and 0x00FFFFFF) or 0x66000000, Palette.ink)))
        typeface = Typeface.create(MEDIUM, Typeface.NORMAL)
        isAllCaps = false
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER
        minWidth = ui.dp(42); minimumWidth = ui.dp(42)
        minHeight = ui.dp(36); minimumHeight = ui.dp(36)
        stateListAnimator = null
        ui.pad(this, side, 4)
        background = ripple(ui, 12)
    }

    private class RadioDot(context: Context, private val ui: Ui) : FrameLayout(context) {
        private val ring = GradientDrawable().apply { shape = GradientDrawable.OVAL }
        private val inner = View(context).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Palette.accent) }
        }
        init {
            background = ring
            addView(inner, LayoutParams(ui.dp(10), ui.dp(10), Gravity.CENTER))
            checked(false)
        }
        fun checked(on: Boolean) {
            ring.setColor(Color.TRANSPARENT)
            ring.setStroke(ui.dp(2), if (on) Palette.accent else Palette.quiet)
            inner.visibility = if (on) View.VISIBLE else View.INVISIBLE
        }
    }

    private class CappedScroll(context: Context) : ScrollView(context) {
        var most = CardColumn.ANY
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val limit = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) most
                else minOf(MeasureSpec.getSize(heightMeasureSpec), most)
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
        }
    }

    private class CardColumn(context: Context, private val most: Int) : LinearLayout(context) {
        companion object { const val ANY = 1 shl 29 }
        var body: CappedScroll? = null
        init { orientation = VERTICAL }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val limit = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) most
                else minOf(MeasureSpec.getSize(heightMeasureSpec), most)
            body?.let { body ->
                var fixed = paddingTop + paddingBottom
                val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                for (i in 0 until childCount) {
                    val child = getChildAt(i)
                    val lp = child.layoutParams as LayoutParams
                    fixed += lp.topMargin + lp.bottomMargin
                    if (child === body || child.visibility == GONE) continue
                    measureChildWithMargins(child, widthMeasureSpec, 0, free, 0)
                    fixed += child.measuredHeight
                }
                body.most = maxOf(0, limit - fixed)
            }
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
        }
    }

    class Builder(private val context: Context) {
        internal var title: CharSequence? = null
        internal var message: CharSequence? = null
        internal var icon: Drawable? = null
        internal var view: View? = null
        internal var items: Array<out CharSequence>? = null
        internal var itemsClick: DialogInterface.OnClickListener? = null
        internal var choices: Array<out CharSequence>? = null
        internal var checked = -1
        internal var choicesClick: DialogInterface.OnClickListener? = null
        internal var positive: CharSequence? = null
        internal var positiveClick: DialogInterface.OnClickListener? = null
        internal var negative: CharSequence? = null
        internal var negativeClick: DialogInterface.OnClickListener? = null
        internal var neutral: CharSequence? = null
        internal var neutralClick: DialogInterface.OnClickListener? = null
        internal var width = ALERT
        internal var cancelable = true
        internal var onCancel: DialogInterface.OnCancelListener? = null
        internal var onDismiss: DialogInterface.OnDismissListener? = null

        fun setTitle(title: CharSequence?) = apply { this.title = title }
        fun setMessage(message: CharSequence?) = apply { this.message = message }
        fun setIcon(id: Int) = apply { icon = context.getDrawable(id) }
        fun setIcon(icon: Drawable?) = apply { this.icon = icon }
        fun setView(view: View?) = apply { this.view = view }
        fun setItems(items: Array<out CharSequence>?, click: DialogInterface.OnClickListener?) =
            apply { this.items = items; itemsClick = click; choices = null }
        fun setSingleChoiceItems(items: Array<out CharSequence>?, checked: Int, click: DialogInterface.OnClickListener?) =
            apply { choices = items; this.checked = checked; choicesClick = click; this.items = null }
        fun setPositiveButton(text: CharSequence?, click: DialogInterface.OnClickListener?) = apply { positive = text; positiveClick = click }
        fun setNegativeButton(text: CharSequence?, click: DialogInterface.OnClickListener?) = apply { negative = text; negativeClick = click }
        fun setNeutralButton(text: CharSequence?, click: DialogInterface.OnClickListener?) = apply { neutral = text; neutralClick = click }
        fun setCancelable(cancelable: Boolean) = apply { this.cancelable = cancelable }
        fun setWidth(maxDp: Int) = apply { width = maxDp }
        fun setOnCancelListener(listener: DialogInterface.OnCancelListener?) = apply { onCancel = listener }
        fun setOnDismissListener(listener: DialogInterface.OnDismissListener?) = apply { onDismiss = listener }

        fun create(): PenDialog = PenDialog(context).also { it.build(this) }
        fun show(): PenDialog = create().also { it.show() }
    }
}

internal class ProgressPenDialog(context: Context) : Dialog(context) {
    private val ui = Ui(context)
    private val line: TextView

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        val card = ui.row()
        ui.pad(card, 24, 24)
        val ring = ProgressBar(context).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(Palette.accent)
        }
        line = ui.text("", 14, Palette.ink).apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL }
        ui.add(card, ring, 32, 32, right = 16)
        ui.add(card, line, 0, WRAP, 1f)
        setContentView(framed(ui, card))
        placeWindow(this, ui, PenDialog.ALERT)
    }

    fun setMessage(message: CharSequence?) {
        if (Looper.myLooper() == Looper.getMainLooper()) line.text = message ?: ""
        else line.post { line.text = message ?: "" }
    }
}
