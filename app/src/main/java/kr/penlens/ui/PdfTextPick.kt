package kr.penlens.ui

import kr.penlens.R

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import kr.penlens.domain.Point
import kr.penlens.domain.Region
import kr.penlens.render.PdfPages
import kotlin.math.hypot

@SuppressLint("ViewConstructor")
internal class PdfTextPick(private val ui: Ui, private val host: Host) : FrameLayout(ui.context) {
    interface Host {
        fun pageRect(slot: Int): RectF?
        fun select(slot: Int, start: PointF, stop: PointF, whole: Boolean, done: (PdfPages.Pick?) -> Unit)
        fun copy(text: String)
        fun quote(text: String)
        fun ask(text: String)
        fun editAsk()
        fun translate(text: String, line: String?, at: RectF) {}
        fun webSearch(text: String) {}
        fun share(text: String) {}
        fun find(text: String) {}
    }

    private var slot = -1
    private var pick: PdfPages.Pick? = null
    private var start = PointF()
    private var stop = PointF()
    private var heldWord: Region? = null
    private var heldStart = PointF()
    private var heldStop = PointF()
    private var reach: PointF? = null
    private var widening = false
    private var widenAgain = false
    private var dragging = 0
    private var lift = 0f
    private var asking = false
    private var askAgain = false
    private var token = 0
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bar: LinearLayout

    val active get() = pick != null

    init {
        setWillNotDraw(false)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        bar = ui.row().apply {
            background = ui.shape(Palette.paper, 22, Palette.border)
            elevation = ui.dp(8).toFloat()
            ui.pad(this, 8, 2)
            visibility = GONE
        }
        fun word(label: String, run: () -> Unit) = ui.button(label, size = 15) { run() }.apply { setTextColor(Palette.ink) }
        ui.add(bar, word(ui.context.getString(R.string.tool_copy)) { pick?.let { host.copy(it.text) }; clear() }, WRAP, 42)
        ui.add(bar, word(ui.context.getString(R.string.quick_translate)) { translate() }, WRAP, 42)
        ui.add(bar, word(ui.context.getString(R.string.select_all)) { pickWhole() }, WRAP, 42)
        ui.add(bar, word(ui.context.getString(R.string.quote_action)) { pick?.let { host.quote(it.text) }; clear() }, WRAP, 42)
        ui.add(bar, word(ui.context.getString(R.string.menu_ask_ai)) { pick?.let { host.ask(it.text) }; clear() }.apply {
            setOnLongClickListener { host.editAsk(); true }
            tooltipText = ui.context.getString(R.string.pdf_ask_tip)
        }, WRAP, 42)
        lateinit var more: View
        more = ui.icon(R.drawable.ic_ellipsis_vertical, ui.context.getString(R.string.c_more)) {
            val text = pick?.text ?: return@icon
            ui.menuCard(more, listOf(listOf(
                MenuEntry(ui.context.getString(R.string.ui_search_the_web), R.drawable.ic_globe) { clear(); host.webSearch(text) },
                MenuEntry(ui.context.getString(R.string.obj_share), R.drawable.ic_share) { clear(); host.share(text) },
                MenuEntry(ui.context.getString(R.string.ui_find_in_this_note), R.drawable.ic_search) { clear(); host.find(text) },
            )), width = 220)
        }
        ui.add(bar, more, 42, 42)
        addView(bar, LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.START))
    }

    fun wordAt(slot: Int, at: Point, done: (Boolean) -> Unit) {
        val asked = ++token
        val p = PointF(at.x, at.y)
        host.select(slot, p, p, false) { found ->
            if (asked != token) return@select
            if (found == null || found.rects.isEmpty()) { done(false); return@select }
            show(slot, found)
            val first = found.rects.first(); val last = found.rects.last()
            heldWord = first
            heldStart = PointF(first.left + INTO_START, (first.top + first.bottom) / 2)
            heldStop = PointF(last.right + PAST_END, (last.top + last.bottom) / 2)
            done(true)
        }
    }

    fun clear() {
        if (pick == null && slot < 0) return
        token++
        pick = null; slot = -1; dragging = 0; asking = false; askAgain = false
        heldWord = null; reach = null; widening = false; widenAgain = false
        bar.visibility = GONE
        invalidate()
    }

    fun place() {
        if (pick == null) return
        invalidate()
        placeBar()
    }

    private fun show(slot: Int, found: PdfPages.Pick) {
        this.slot = slot
        pick = found
        val first = found.rects.first(); val last = found.rects.last()
        start = PointF(first.left + INTO_START, (first.top + first.bottom) / 2)
        stop = PointF(last.right + PAST_END, (last.top + last.bottom) / 2)
        invalidate()
        placeBar()
    }

    fun holdMove(x: Float, y: Float) {
        if (pick == null || heldWord == null) return
        val page = host.pageRect(slot) ?: return
        reach = PointF(((x - page.left) / page.width()).coerceIn(0f, 1f), ((y - page.top) / page.height()).coerceIn(0f, 1f))
        bar.visibility = GONE
        widen()
    }

    fun holdEnd() {
        if (heldWord == null) return
        heldWord = null; reach = null
        if (pick != null && !widening) placeBar()
    }

    private fun widen() {
        if (widening) { widenAgain = true; return }
        val to = reach
        val held = heldWord
        if (to == null || held == null) { if (heldWord == null && pick != null) placeBar(); return }
        widening = true
        val asked = token
        val at = slot
        val anchorStart = heldStart; val anchorStop = heldStop
        val before = to.y < held.top || (to.y <= held.bottom && to.x < (held.left + held.right) / 2)
        host.select(at, to, to, false) { word ->
            if (asked != token) { widening = false; return@select }
            val rects = word?.rects.orEmpty()
            val edge = when {
                rects.isEmpty() -> to
                before -> rects.first().let { PointF(it.left + INTO_START, (it.top + it.bottom) / 2) }
                else -> rects.last().let { PointF(it.right + PAST_END, (it.top + it.bottom) / 2) }
            }
            val from = if (before) edge else anchorStart
            val until = if (before) anchorStop else edge
            host.select(at, from, until, false) { found ->
                if (asked != token) { widening = false; return@select }
                widening = false
                if (found != null && found.rects.isNotEmpty()) { pick = found; start = from; stop = until; invalidate() }
                when {
                    widenAgain -> { widenAgain = false; widen() }
                    heldWord == null && pick != null -> placeBar()
                }
            }
        }
    }

    private fun pickWhole() {
        val at = slot.takeIf { it >= 0 } ?: return
        val asked = ++token
        host.select(at, PointF(), PointF(), true) { found ->
            if (asked != token || found == null || found.rects.isEmpty()) return@select
            show(at, found)
        }
    }

    private fun screen(r: Region, page: RectF) = RectF(page.left + r.left * page.width(), page.top + r.top * page.height(),
        page.left + r.right * page.width(), page.top + r.bottom * page.height())

    private fun handles(page: RectF): Pair<PointF, PointF>? {
        val rects = pick?.rects ?: return null
        val a = screen(rects.first(), page); val b = screen(rects.last(), page)
        return PointF(a.left, a.bottom) to PointF(b.right, b.bottom)
    }

    override fun onDraw(canvas: Canvas) {
        val found = pick ?: return
        val page = host.pageRect(slot) ?: return
        paint.style = Paint.Style.FILL
        paint.color = Palette.accentA(0x45)
        val pad = ui.dp(1).toFloat()
        for (r in found.rects) canvas.drawRect(screen(r, page).apply { inset(-pad, -pad) }, paint)
        val (a, b) = handles(page) ?: return
        val radius = ui.dp(9).toFloat()
        for ((p, top) in listOf(a to screen(found.rects.first(), page).top, b to screen(found.rects.last(), page).top)) {
            paint.color = Palette.accent
            paint.strokeWidth = ui.dp(2).toFloat()
            canvas.drawLine(p.x, top, p.x, p.y, paint)
            canvas.drawCircle(p.x, p.y + radius, radius, paint)
        }
    }

    private fun placeBar() {
        val found = pick ?: return
        val page = host.pageRect(slot)
        if (page == null || width == 0) { bar.visibility = GONE; return }
        bar.visibility = VISIBLE
        bar.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val w = bar.measuredWidth; val h = bar.measuredHeight
        val a = screen(found.rects.first(), page); val b = screen(found.rects.last(), page)
        val gap = ui.dp(14)
        val x = ((a.left + b.right) / 2 - w / 2f).coerceIn(ui.dp(8).toFloat(), (width - w - ui.dp(8)).toFloat().coerceAtLeast(ui.dp(8).toFloat()))
        val y = if (a.top - h - gap > ui.dp(4)) a.top - h - gap
            else (b.bottom + ui.dp(28)).coerceAtMost((height - h - ui.dp(8)).toFloat().coerceAtLeast(0f))
        bar.translationX = x; bar.translationY = y
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val found = pick ?: return false
        val page = host.pageRect(slot) ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val (a, b) = handles(page) ?: return false
                val reach = ui.dp(30).toFloat()
                val radius = ui.dp(9).toFloat()
                val toA = hypot(event.x - a.x, event.y - (a.y + radius)); val toB = hypot(event.x - b.x, event.y - (b.y + radius))
                dragging = when {
                    toA < reach && toA <= toB -> 1
                    toB < reach -> 2
                    else -> 0
                }
                if (dragging == 0) {
                    clear()
                    return false
                }
                val line = screen(if (dragging == 1) found.rects.first() else found.rects.last(), page)
                lift = line.centerY() - event.y
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragging == 0) return false
                val p = PointF(((event.x - page.left) / page.width()).coerceIn(0f, 1f),
                    ((event.y + lift - page.top) / page.height()).coerceIn(0f, 1f))
                if (dragging == 1) start = p else stop = p
                ask()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging == 0) return false
                dragging = 0
                placeBar()
                return true
            }
        }
        return dragging != 0
    }

    private fun translate() {
        val found = pick ?: return
        val page = host.pageRect(slot) ?: return
        val first = found.rects.first(); val last = found.rects.last()
        val at = RectF(screen(first, page)).apply { union(screen(last, page)) }
        val text = found.text.trim()
        val y = (first.top + first.bottom) / 2
        val asked = ++token
        host.select(slot, PointF(INTO_START, y), PointF(1f - PAST_END, y), false) { line ->
            if (asked != token) return@select
            clear()
            host.translate(text, line?.text?.trim()?.takeIf { it.isNotEmpty() && it != text }, at)
        }
    }

    private fun ask() {
        if (asking) { askAgain = true; return }
        asking = true
        val asked = token
        val at = slot
        host.select(at, PointF(start.x, start.y), PointF(stop.x, stop.y), false) { found ->
            if (asked != token) return@select
            asking = false
            if (found != null && found.rects.isNotEmpty()) { pick = found; invalidate(); if (dragging == 0) placeBar() }
            if (askAgain) { askAgain = false; ask() }
        }
    }

    private companion object {
        const val INTO_START = .001f
        const val PAST_END = .0015f
    }
}
