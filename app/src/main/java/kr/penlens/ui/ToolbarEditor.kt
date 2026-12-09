package kr.penlens.ui

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kr.penlens.R
import kotlin.math.abs

internal class ToolbarEditor(private val ui: Ui, private val prefs: ToolbarPrefs, private val changed: () -> Unit) {
    private val context get() = ui.context
    private var dialog: Dialog? = null
    private lateinit var list: ToolOrderList
    private lateinit var preview: LinearLayout
    private lateinit var reset: TextView
    private lateinit var dockRow: LinearLayout

    fun show() = with(ui) {
        val page = stack().apply { setBackgroundColor(Palette.bg) }
        val head = row().apply { setBackgroundColor(Palette.bg); pad(this, 6, 0, 12, 0) }
        add(head, icon(R.drawable.ic_arrow_left, ui.context.getString(R.string.toolbar_down)) { dialog?.dismiss() }, 48, 48)
        add(head, text(ui.context.getString(R.string.tool_edit), 20, bold = true), 0, 56, 1f, left = 4)
        reset = text(ui.context.getString(R.string.label_reset), 16, Palette.ink, true).apply {
            gravity = Gravity.CENTER; pad(this, 14, 0)
            background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(Palette.inkA(0x1A)), null, shape(Palette.paper, 20))
            setOnClickListener { restoreDefaults() }
        }
        add(head, reset, WRAP, 44)
        add(page, head, FILL, 56)

        val scroll = ScrollView(context).apply { isVerticalScrollBarEnabled = false; clipToPadding = false }
        val body = stack().apply { pad(this, 20, 8, 20, 32) }
        val column = FrameLayout(context)
        column.addView(body, FrameLayout.LayoutParams(dp(880).coerceAtMost(context.resources.displayMetrics.widthPixels), WRAP, Gravity.CENTER_HORIZONTAL))
        scroll.addView(column)
        add(page, scroll, FILL, 0, 1f)

        add(body, text(ui.context.getString(R.string.ui_preview), 14, Palette.muted, true), FILL, 22, left = 4)
        val strip = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            background = shape(Palette.paper, 14, Palette.border)
        }
        preview = row().apply { pad(this, 8, 0) }
        strip.addView(preview)
        add(body, strip, FILL, 56, top = 6, bottom = 22)

        add(body, text(ui.context.getString(R.string.toolbar_dock), 17, bold = true), FILL, 26, left = 4)
        dockRow = row().apply { background = shape(Palette.neutral, 24); pad(this, 4, 4) }
        add(body, dockRow, FILL, 52, top = 8)
        add(body, text(ui.context.getString(R.string.ui_touch_and_hold_a_blank_part_of_the_toolbar_to_drag_it_to_another), 14, Palette.muted).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
        }, FILL, WRAP, left = 4, top = 8, bottom = 24)

        add(body, text(ui.context.getString(R.string.ui_toolbar), 17, bold = true), FILL, 26, left = 4)
        add(body, text(ui.context.getString(R.string.ui_reorder_tools_or_remove_them_from_the_toolbar), 14, Palette.muted).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            contentDescription = ui.context.getString(R.string.ui_reorder_tools_or_remove_them_from_the_toolbar_double_tap_and_drag)
        }, FILL, WRAP, left = 4, top = 4, bottom = 12)
        list = ToolOrderList(ui, prefs.items, prefs.removed, scroll, ::countChip) { items, removed ->
            prefs.save(items, removed); refresh(); changed()
        }
        add(body, list, FILL, WRAP)

        refresh()
        dialog = object : Dialog(context, android.R.style.Theme_DeviceDefault_Light_NoActionBar) {
            override fun onCreate(savedInstanceState: Bundle?) {
                super.onCreate(savedInstanceState)
                window?.let { w ->
                    w.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Palette.bg))
                    w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
                    w.statusBarColor = Palette.bg; w.navigationBarColor = Palette.bg
                    @Suppress("DEPRECATION")
                    w.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                }
            }
        }.apply {
            page.fitsSystemWindows = true
            setContentView(page)
            show()
        }
    }

    private fun countChip(item: ToolItem): View? = with(ui) {
        val (now, options, unit) = when (item) {
            ToolItem.QUICK_COLOR -> Triple(prefs.quickColorCount, listOf(3, 4, 5), R.plurals.toolbar_color_count)
            ToolItem.QUICK_SIZE -> Triple(prefs.quickSizeCount, listOf(1, 2, 3), R.plurals.toolbar_width_count)
            else -> return null
        }
        val chip = text(context.getString(R.string.picker_option_count, now), 14, Palette.accent, true).apply {
            gravity = Gravity.CENTER; pad(this, 12, 0)
            background = shape(Palette.active, 16)
            contentDescription = ui.context.getString(R.string.toolbar_change_count, ui.context.getString(item.labelRes), now)
        }
        chip.setOnClickListener {
            val current = if (item == ToolItem.QUICK_COLOR) prefs.quickColorCount else prefs.quickSizeCount
            menuCard(chip, listOf(options.map { n ->
                MenuEntry(context.resources.getQuantityString(unit, n, n), chosen = n == current) {
                    if (item == ToolItem.QUICK_COLOR) prefs.quickColorCount = n else prefs.quickSizeCount = n
                    chip.text = context.getString(R.string.picker_option_count, n); chip.contentDescription = ui.context.getString(R.string.toolbar_change_count, ui.context.getString(item.labelRes), n)
                    refresh(); changed()
                }
            }), width = 160)
        }
        chip
    }

    private fun restoreDefaults() {
        if (prefs.isDefault(list.items) && prefs.quickColorCount == 5 && prefs.quickSizeCount == 3) return
        prefs.quickColorCount = 5; prefs.quickSizeCount = 3
        val removed = ToolItem.entries.filter { it !in ToolItem.DEFAULT }
        prefs.save(ToolItem.DEFAULT, removed)
        list.reset(ToolItem.DEFAULT, removed)
        refresh(); changed()
    }

    private fun refresh(): Unit = with(ui) {
        val isDefault = prefs.isDefault(list.items) && prefs.quickColorCount == 5 && prefs.quickSizeCount == 3
        reset.isEnabled = !isDefault
        reset.setTextColor(if (isDefault) Palette.inkA(0x66) else Palette.ink)
        preview.removeAllViews()
        fun mark(symbol: Int, label: String, tint: Int = Palette.ink) =
            add(preview, iconMark(symbol, tint).apply { pad(this, 0, 0); contentDescription = label; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES }, 24, 24, left = 9, right = 9)
        mark(R.drawable.ic_keyboard, ui.context.getString(R.string.tool_text)); mark(R.drawable.ic_pen_line, ui.context.getString(R.string.ui_pen_mode)); mark(R.drawable.ic_highlighter, ui.context.getString(R.string.tool_highlighter))
        mark(R.drawable.ic_eraser, ui.context.getString(R.string.ui_eraser_mode)); mark(R.drawable.ic_lasso, ui.context.getString(R.string.select_title))
        list.items.forEach { item ->
            when (item) {
                ToolItem.QUICK_COLOR -> prefs.quickColors.take(prefs.quickColorCount).forEach { c ->
                    add(preview, View(context).apply { background = shape(c, 10, Palette.swatchEdge(c)) }, 18, 18, left = 5, right = 5)
                }
                ToolItem.QUICK_SIZE -> prefs.quickSizes.take(prefs.quickSizeCount).forEach { s ->
                    val d = (4 + s * 5).toInt().coerceIn(4, 14)
                    val box = FrameLayout(context)
                    box.addView(View(context).apply { background = shape(Palette.ink, 10) }, FrameLayout.LayoutParams(dp(d), dp(d), Gravity.CENTER))
                    add(preview, box, 22, 24, left = 4, right = 4)
                }
                else -> mark(item.icon, ui.context.getString(item.labelRes))
            }
        }
        add(preview, View(context).apply { setBackgroundColor(Palette.border) }, 1, 22, left = 8, right = 8)
        mark(R.drawable.ic_toolbar_edit, ui.context.getString(R.string.tool_edit))

        dockRow.removeAllViews()
        val current = prefs.dock
        listOf(Dock.TOP to ui.context.getString(R.string.toolbar_top), Dock.BOTTOM to ui.context.getString(R.string.toolbar_bottom), Dock.LEFT to ui.context.getString(R.string.ui_left), Dock.RIGHT to ui.context.getString(R.string.ui_right), Dock.FLOAT to ui.context.getString(R.string.ui_floating)).forEach { (d, label) ->
            val on = d == current
            val ok = !d.upright || prefs.sideRoom
            add(dockRow, button(label, size = 15) {
                prefs.dock = d; if (d == Dock.FLOAT) prefs.collapsed = false
                refresh(); changed()
            }.apply {
                isEnabled = ok; alpha = if (ok) 1f else .4f
                background = shape(if (on) Palette.paper else 0, 20, if (on) Palette.border else null)
                setTextColor(if (on) Palette.ink else Palette.muted)
                contentDescription = ui.context.getString(R.string.toolbar_position, label) + if (on) ui.context.getString(R.string.ui_selected) else ""
            }, 0, 44, 1f)
        }
    }
}

@SuppressLint("ViewConstructor")
internal class ToolOrderList(
    private val ui: Ui,
    items: List<ToolItem>, removed: List<ToolItem>,
    private val scroller: ScrollView,
    private val trailing: (ToolItem) -> View?,
    private val commit: (List<ToolItem>, List<ToolItem>) -> Unit,
) : ViewGroup(ui.context) {
    private val entries = mutableListOf<ToolItem?>()
    private val rows = HashMap<ToolItem, View>()
    private val divider: View
    private val rowH = ui.dp(56)
    private val inset = ui.dp(8)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var dragged: ToolItem? = null
    private var dragOffset = 0f
    private var lastRawY = 0f
    private val moveUp = View.generateViewId()
    private val moveDown = View.generateViewId()
    private val toggle = View.generateViewId()

    val items: List<ToolItem> get() = entries.takeWhile { it != null }.filterNotNull()
    private val removedNow: List<ToolItem> get() = entries.dropWhile { it != null }.drop(1).filterNotNull()

    init {
        clipChildren = false
        setWillNotDraw(false)
        divider = with(ui) {
            val line = row().apply { gravity = Gravity.CENTER; pad(this, 4, 0) }
            add(line, View(context).apply { setBackgroundColor(Palette.border) }, 0, 1, 1f, right = 10)
            add(line, text(ui.context.getString(R.string.ui_drag_tools_here_to_remove_them_from_the_toolbar), 14, Palette.muted, true), WRAP, WRAP)
            add(line, View(context).apply { setBackgroundColor(Palette.border) }, 0, 1, 1f, left = 10)
            line
        }
        addView(divider)
        reset(items, removed)
    }

    fun reset(items: List<ToolItem>, removed: List<ToolItem>) {
        entries.clear(); entries += items; entries += null; entries += removed
        rows.values.forEach { removeView(it) }
        rows.clear()
        (items + removed).forEach { item -> rows[item] = makeRow(item).also { addView(it) } }
        placed = false
        requestLayout(); invalidate()
    }

    private fun place(animated: Boolean) {
        val (tops, _) = slots(entries)
        entries.forEachIndexed { i, e ->
            if (e != null && e == dragged) return@forEachIndexed
            val v = if (e == null) divider else rows.getValue(e)
            if (animated) v.animate().translationY(tops[i].toFloat()).setDuration(140).start()
            else { v.animate().cancel(); v.translationY = tops[i].toFloat() }
        }
    }
    private var placed = false

    private fun makeRow(item: ToolItem): View = with(ui) {
        val line = row().apply {
            pad(this, 20, 0, 6, 0)
            contentDescription = ui.context.getString(item.labelRes)
            isLongClickable = true
        }
        add(line, iconMark(item.icon, Palette.ink).apply { pad(this, 0, 0) }, 24, 24, right = 18)
        add(line, text(ui.context.getString(item.labelRes), 17), 0, 56, 1f)
        trailing(item)?.let { add(line, it, WRAP, 32, right = 4) }
        val handle = iconMark(R.drawable.ic_chevrons_up_down, Palette.quiet).apply {
            pad(this, 12, 12)
            contentDescription = ui.context.getString(R.string.toolbar_reorder, ui.context.getString(item.labelRes))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        add(line, handle, 48, 48)
        handle.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) { pickUp(item, e.rawY); true } else false
        }
        line.setOnLongClickListener { pickUp(item, lastRawY); true }
        line.setOnTouchListener { _, e -> lastRawY = e.rawY; false }
        line.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                val i = entries.indexOf(item)
                val on = i < entries.indexOf(null)
                info.contentDescription = ui.context.getString(item.labelRes) + if (on) "" else ui.context.getString(R.string.ui_removed_from_toolbar)
                if (i > 0) info.addAction(AccessibilityNodeInfo.AccessibilityAction(moveUp, ui.context.getString(R.string.ui_move_up)))
                if (i < entries.lastIndex) info.addAction(AccessibilityNodeInfo.AccessibilityAction(moveDown, ui.context.getString(R.string.ui_move_down)))
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(toggle, if (on) ui.context.getString(R.string.ui_remove_from_toolbar) else ui.context.getString(R.string.ui_add_to_toolbar)))
            }
            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                val i = entries.indexOf(item)
                when (action) {
                    moveUp -> { entries.removeAt(i); entries.add((i - 1).coerceAtLeast(0), item) }
                    moveDown -> { entries.removeAt(i); entries.add((i + 1).coerceAtMost(entries.size), item) }
                    toggle -> {
                        entries.removeAt(i)
                        val line = entries.indexOf(null)
                        if (i <= line) entries.add(line + 1, item) else entries.add(line, item)
                    }
                    else -> return super.performAccessibilityAction(host, action, args)
                }
                place(true); requestLayout(); invalidate(); commit(items, removedNow); return true
            }
        }
        line
    }

    private fun slots(order: List<ToolItem?>): Pair<IntArray, IntArray> {
        val tops = IntArray(order.size)
        val line = order.indexOf(null)
        var y = inset
        val firstCardEmpty = line == 0
        if (firstCardEmpty) y += rowH
        for (i in 0 until line) { tops[i] = y; y += rowH }
        val card1Bottom = y + inset
        tops[line] = card1Bottom
        val card2Top = card1Bottom + rowH
        y = card2Top + inset
        for (i in line + 1 until order.size) { tops[i] = y; y += rowH }
        if (line == order.lastIndex) y += rowH
        val card2Bottom = y + inset
        return tops to intArrayOf(card1Bottom, card2Top, card2Bottom)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val (_, cards) = slots(entries)
        val exact = MeasureSpec.makeMeasureSpec(rowH, MeasureSpec.EXACTLY)
        divider.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), exact)
        rows.values.forEach { it.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), exact) }
        setMeasuredDimension(w, cards[2])
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        divider.layout(0, 0, r - l, rowH)
        rows.values.forEach { it.layout(0, 0, r - l, rowH) }
        if (!placed) { place(false); placed = true }
    }

    override fun onDraw(canvas: Canvas) {
        val (_, cards) = slots(entries)
        val r = ui.dp(26).toFloat()
        paint.style = Paint.Style.FILL; paint.color = Palette.paper
        val one = RectF(0f, 0f, width.toFloat(), cards[0].toFloat())
        val two = RectF(0f, cards[1].toFloat(), width.toFloat(), cards[2].toFloat())
        canvas.drawRoundRect(one, r, r, paint); canvas.drawRoundRect(two, r, r, paint)
        paint.style = Paint.Style.STROKE; paint.strokeWidth = ui.dp(1).toFloat(); paint.color = Palette.border
        canvas.drawRoundRect(one, r, r, paint); canvas.drawRoundRect(two, r, r, paint)
        paint.style = Paint.Style.FILL; paint.color = Palette.quiet; paint.textSize = ui.dp(14).toFloat(); paint.textAlign = Paint.Align.CENTER
        val line = entries.indexOf(null)
        if (line == 0) canvas.drawText(ui.context.getString(R.string.ui_drag_tools_here_to_add_them_to_the_toolbar), width / 2f, ui.dp(8 + 33).toFloat(), paint)
        if (line == entries.lastIndex) canvas.drawText(ui.context.getString(R.string.ui_all_tools_are_on_the_toolbar), width / 2f, cards[1] + ui.dp(8 + 33).toFloat(), paint)
    }

    private fun pickUp(item: ToolItem, rawY: Float) {
        if (dragged != null) return
        val v = rows[item] ?: return
        dragged = item
        val at = IntArray(2).also { getLocationOnScreen(it) }
        dragOffset = rawY - at[1] - v.translationY
        lastRawY = rawY
        parent.requestDisallowInterceptTouchEvent(true)
        v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        v.background = ui.shape(Palette.paper, 28).apply { setStroke(ui.dp(2), 0xFF3E7BFA.toInt()) }
        v.elevation = ui.dp(6).toFloat()
        v.bringToFront()
        post(autoScroll)
    }

    private val autoScroll = object : Runnable {
        override fun run() {
            if (dragged == null) return
            val at = IntArray(2).also { scroller.getLocationOnScreen(it) }
            val edge = ui.dp(72)
            val step = when {
                lastRawY < at[1] + edge -> -ui.dp(10)
                lastRawY > at[1] + scroller.height - edge -> ui.dp(10)
                else -> 0
            }
            if (step != 0) { scroller.scrollBy(0, step); follow(lastRawY) }
            postOnAnimation(this)
        }
    }

    private fun follow(rawY: Float) {
        val item = dragged ?: return
        val v = rows[item] ?: return
        val at = IntArray(2).also { getLocationOnScreen(it) }
        val y = (rawY - at[1] - dragOffset).coerceIn(0f, (height - rowH).toFloat().coerceAtLeast(0f))
        v.translationY = y
        val rest = entries.filter { it != item }.toMutableList()
        val middle = y + rowH / 2f
        var place = rest.size
        val (tops, _) = slots(rest + listOf(item))
        for (i in rest.indices) if (middle < tops[i] + rowH / 2f) { place = i; break }
        rest.add(place, item)
        if (rest != entries) {
            entries.clear(); entries += rest
            place(true)
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            requestLayout(); invalidate()
        }
    }

    private fun drop() {
        val item = dragged ?: return
        dragged = null
        val v = rows[item] ?: return
        val (tops, _) = slots(entries)
        v.animate().translationY(tops[entries.indexOf(item)].toFloat()).setDuration(160).withEndAction {
            v.background = null; v.elevation = 0f
        }.start()
        invalidate()
        commit(items, removedNow)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) lastRawY = ev.rawY
        return dragged != null
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (dragged == null) return false
        lastRawY = event.rawY
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> follow(event.rawY)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> drop()
        }
        return true
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (dragged != null) {
            lastRawY = ev.rawY
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> follow(ev.rawY)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> drop()
            }
            return true
        }
        val handled = super.dispatchTouchEvent(ev)
        return handled || dragged != null
    }

    @Suppress("unused")
    private fun near(a: Float, b: Float) = abs(a - b) < ViewConfiguration.get(context).scaledTouchSlop
}
