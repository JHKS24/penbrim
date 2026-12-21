package kr.penlens.ui

import android.annotation.SuppressLint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.PathInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kr.penlens.R
import kr.penlens.storage.PageNote
import kr.penlens.storage.PageNotes
import kotlin.math.abs

@SuppressLint("ViewConstructor")
internal class PageNotesLayer(private val ui: Ui, private val host: Host) : FrameLayout(ui.context) {
    interface Host {
        fun pageRect(slot: Int): RectF?
        fun slotAt(y: Float): Int?
        fun save(notes: List<PageNote>): Boolean
        fun removed(note: PageNote, undo: () -> Unit)
    }

    private var notes: List<PageNote> = emptyList()
    private val tabs = LinkedHashMap<String, TextView>()
    private var openId: String? = null
    private var card: LinearLayout? = null
    private var cardPosition: FloatPosition? = null
    private var titleField: EditText? = null
    private var bodyField: EditText? = null
    private var dirty = false
    private val ease = PathInterpolator(0f, 0f, .58f, 1f)
    private val saveSoon = Runnable { flush() }

    val isOpen get() = card != null

    fun load(next: List<PageNote>) {
        val open = openId
        val mine = if (open != null && dirty) current() else null
        notes = if (mine != null) next.filter { it.id != mine.id } + mine else next
        if (open != null && notes.none { it.id == open }) dropCard()
        rebuildTabs()
        place()
    }

    fun notesOn(slot: Int) = notes.filter { it.slot == slot }
    val all: List<PageNote> get() = notes

    fun tabCenters(slot: Int): List<Pair<String, kr.penlens.domain.Point>> {
        val r = host.pageRect(slot) ?: return emptyList()
        if (r.width() <= 0f) return emptyList()
        return notesOn(slot).map { n ->
            val tab = tabs[n.id]
            val x = if (tab == null || tab.measuredWidth == 0) 1f else (tab.x + tab.measuredWidth / 2f - r.left) / r.width()
            n.id to kr.penlens.domain.Point(x, n.y)
        }
    }

    fun relocate(moves: List<Triple<String, Int, Float>>): ((Boolean) -> Unit)? {
        flush()
        val before = notes.filter { n -> moves.any { it.first == n.id } }.associate { it.id to (it.slot to it.y) }
        val after = moves.filter { it.first in before }.associate { it.first to (it.second to it.third) }
        if (after.isEmpty() || after == before) return null
        fun apply(places: Map<String, Pair<Int, Float>>): Boolean {
            val next = notes.map { n -> places[n.id]?.let { (slot, y) -> n.copy(slot = slot, y = y, updatedAt = System.currentTimeMillis()) } ?: n }
            if (!host.save(next)) return false
            notes = next
            place()
            return true
        }
        if (!apply(after)) return null
        return { undo -> apply(if (undo) before else after) }
    }

    fun mark(ids: Set<String>) {
        if (picked == ids) return
        picked = ids
        for (n in notes) tabs[n.id]?.let { style(it, n, open = n.id == openId) }
    }
    private var picked: Set<String> = emptySet()

    fun add(slot: Int, title: String = "", body: String = ""): Boolean {
        val note = put(slot, title, body) ?: return false
        open(note.id, focusBody = body.isEmpty())
        return true
    }

    fun tuck(slot: Int, title: String, body: String): PageNote? {
        val note = put(slot, title, body) ?: return null
        fold(note)
        return note
    }

    private fun put(slot: Int, title: String, body: String): PageNote? {
        flush()
        val taken = notesOn(slot).map { it.y }
        var y = .06f
        while (taken.any { abs(it - y) < .05f } && y < .94f) y += .06f
        val color = PageNotes.COLORS[notes.size % PageNotes.COLORS.size]
        val note = PageNote(java.util.UUID.randomUUID().toString().replace("-", ""), slot, y, title, body, color, System.currentTimeMillis())
        if (!host.save(notes + note)) return null
        notes = notes + note
        rebuildTabs()
        place()
        return note
    }

    private fun fold(n: PageNote) {
        if (Motion.ms(1) == 0L) return
        if (width == 0) { post { fold(n) }; return }
        val tab = tabs[n.id]?.takeIf { it.visibility == View.VISIBLE } ?: return
        val fill = parse(n.color)
        val paper = ui.stack().apply {
            background = ui.shape(fill, 12, darker(fill, .8f))
            elevation = ui.dp(10).toFloat()
            ui.pad(this, 14, 12, 14, 14)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        if (n.title.isNotBlank()) ui.add(paper, TextView(context).apply {
            text = n.title; textSize = 15f; setTextColor(INK); isSingleLine = true; ellipsize = TextUtils.TruncateAt.END
            typeface = android.graphics.Typeface.create(kr.penlens.render.TextFace.base, android.graphics.Typeface.BOLD)
        }, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, bottom = 6)
        ui.add(paper, TextView(context).apply {
            text = n.body.trim(); textSize = 14f; setTextColor(INK); maxLines = 6; ellipsize = TextUtils.TruncateAt.END
            typeface = kr.penlens.render.TextFace.base; setLineSpacing(0f, 1.15f)
        }, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        val w = ui.dp(CARD_W)
        addView(paper, LayoutParams(w, LayoutParams.WRAP_CONTENT))
        paper.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST))
        val h = paper.measuredHeight.coerceAtLeast(1)
        val margin = ui.dp(10).toFloat()
        val tabRight = tab.x + tab.measuredWidth
        val x = if (width - tabRight >= w + margin) tabRight + ui.dp(6) else (tab.x - w - ui.dp(6)).coerceAtLeast(margin)
        val y = (tab.y - ui.dp(8)).coerceIn(margin, (height - h - margin).coerceAtLeast(margin))
        paper.pivotX = 0f; paper.pivotY = 0f
        paper.x = x; paper.y = y + ui.dp(6); paper.alpha = 0f
        tab.alpha = 0f
        paper.animate().alpha(1f).y(y).setDuration(Motion.ms(160)).setInterpolator(ease).withEndAction {
            paper.animate().setStartDelay(Motion.ms(520)).x(tab.x).y(tab.y)
                .scaleX(tab.measuredWidth.toFloat() / w).scaleY(tab.measuredHeight.toFloat() / h)
                .alpha(0f).setDuration(Motion.ms(300)).setInterpolator(Motion.settle).withEndAction { removeView(paper) }.start()
            tab.animate().setStartDelay(Motion.ms(700)).alpha(1f).setDuration(Motion.ms(160)).withEndAction {
                tab.scaleX = 1.08f; tab.scaleY = 1.08f
                tab.animate().scaleX(1f).scaleY(1f).setDuration(Motion.ms(220)).setInterpolator(Motion.settle).start()
            }.start()
        }.start()
    }

    fun open(id: String, focusBody: Boolean = false) {
        if (openId == id) return
        close()
        if (openId != null) return
        val note = notes.firstOrNull { it.id == id } ?: return
        openId = id
        val built = card(note, focusBody)
        card = built
        addView(built, LayoutParams(ui.dp(CARD_W), LayoutParams.WRAP_CONTENT))
        built.alpha = 0f; built.scaleX = .96f; built.scaleY = .96f
        place()
        built.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(160).setInterpolator(ease).start()
        if (focusBody) bodyField?.let { field -> field.post { field.requestFocus(); showKeyboard(field) } }
        tabs[id]?.let { style(it, note, open = true) }
    }

    fun close(): Boolean {
        val id = openId ?: return false
        if (!flush()) return true
        dropCard()
        notes.firstOrNull { it.id == id }?.let { n -> tabs[id]?.let { style(it, n, open = false) } }
        return true
    }

    fun flush(): Boolean {
        removeCallbacks(saveSoon)
        if (!dirty) return true
        val edited = current() ?: return true
        val next = notes.map { if (it.id == edited.id) edited else it }
        val saved = host.save(next)
        if (saved) { notes = next; dirty = false }
        tabs[edited.id]?.let { it.text = edited.label }
        return saved
    }

    private fun current(): PageNote? {
        val id = openId ?: return null
        val base = notes.firstOrNull { it.id == id } ?: return null
        val title = titleField?.text?.toString() ?: base.title
        val body = bodyField?.text?.toString() ?: base.body
        if (title == base.title && body == base.body) return base
        return base.copy(title = title, body = body, updatedAt = System.currentTimeMillis())
    }

    private fun dropCard() {
        card?.let { c -> hideKeyboard(c); removeView(c) }
        answers?.release(); answers = null
        card = null; cardPosition = null; titleField = null; bodyField = null; openId = null; dirty = false
    }

    fun place() {
        if (width == 0) { post { if (width > 0) place() }; return }
        val tabH = ui.dp(TAB_H).toFloat()
        for (n in notes) {
            val tab = tabs[n.id] ?: continue
            val r = host.pageRect(n.slot)
            val cy = r?.let { it.top + n.y * it.height() }
            if (r == null || cy == null || cy < -tabH || cy > height + tabH || r.right < 0 || r.left > width) {
                tab.visibility = View.GONE; continue
            }
            tab.visibility = View.VISIBLE
            tab.measure(MeasureSpec.makeMeasureSpec(ui.dp(TAB_MAX), MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(ui.dp(TAB_H), MeasureSpec.EXACTLY))
            val w = tab.measuredWidth
            val outward = r.right + w - ui.dp(OVERLAP) <= width - ui.dp(2)
            if (tab.tag != outward) { tab.tag = outward; style(tab, n, open = n.id == openId) }
            tab.x = if (outward) r.right - ui.dp(OVERLAP) else r.right - w
            tab.y = cy - tabH / 2 + if (n.id == draggedId) dragDy else 0f
        }
        placeCard()
    }

    private fun placeCard() {
        val c = card ?: return
        val note = notes.firstOrNull { it.id == openId } ?: return
        val r = host.pageRect(note.slot)
        if (r == null || r.bottom < 0 || r.top > height) { c.visibility = View.INVISIBLE; return }
        c.visibility = View.VISIBLE
        if (cardPosition?.placed == true) { cardPosition?.place(); return }
        val w = ui.dp(CARD_W); val margin = ui.dp(10)
        val tab = tabs[note.id]
        val tabRight = tab?.let { it.x + it.measuredWidth } ?: r.right
        val x = if (width - tabRight >= w + margin) tabRight + ui.dp(6) else (r.right - w - margin).coerceIn(margin.toFloat(), (width - w - margin).toFloat().coerceAtLeast(margin.toFloat()))
        val h = c.height.takeIf { it > 0 } ?: ui.dp(220)
        val y = (r.top + note.y * r.height() - ui.dp(TAB_H) / 2f).coerceIn(margin.toFloat(), (height - h - margin).toFloat().coerceAtLeast(margin.toFloat()))
        c.x = x; c.y = y
        c.pivotX = if (x > (tab?.x ?: 0f)) 0f else w.toFloat(); c.pivotY = ui.dp(TAB_H) / 2f
        if (c.height == 0) c.post { if (card === c) placeCard() }
    }

    private var draggedId: String? = null
    private var dragDy = 0f

    private fun rebuildTabs() {
        val keep = notes.map { it.id }.toSet()
        tabs.keys.filter { it !in keep }.forEach { id -> tabs.remove(id)?.let { removeView(it) } }
        for (n in notes) {
            val tab = tabs.getOrPut(n.id) { makeTab().also { addView(it, 0, LayoutParams(LayoutParams.WRAP_CONTENT, ui.dp(TAB_H))) } }
            tab.text = n.label
            tab.contentDescription = context.getString(R.string.memo2_tab_desc, n.label)
            style(tab, n, open = n.id == openId)
        }
    }

    private fun makeTab() = TextView(context).apply {
        textSize = 12f; setTextColor(INK); maxWidth = ui.dp(TAB_MAX); isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.CENTER_VERTICAL; includeFontPadding = false
        ui.pad(this, 10, 0, 10, 0)
        elevation = ui.dp(2).toFloat()
        setOnTouchListener(TabTouch())
    }

    private fun style(tab: TextView, n: PageNote, open: Boolean) {
        val fill = parse(n.color)
        val r = ui.dp(7).toFloat()
        val outward = tab.tag != false
        tab.background = GradientDrawable().apply {
            setColor(if (open) darker(fill, .9f) else fill)
            cornerRadii = if (outward) floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f) else floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
            if (n.id in picked) setStroke(ui.dp(2), Palette.accent) else setStroke(ui.dp(1), darker(fill, .78f))
        }
        tab.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
    }

    private inner class TabTouch : View.OnTouchListener {
        private var downY = 0f
        private var moved = false
        private val slop = ViewConfiguration.get(context).scaledTouchSlop

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            val id = tabs.entries.firstOrNull { it.value === v }?.key ?: return false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downY = e.rawY; moved = false; v.parent.requestDisallowInterceptTouchEvent(true) }
                MotionEvent.ACTION_MOVE -> {
                    val dy = e.rawY - downY
                    if (!moved && abs(dy) > slop) { moved = true; draggedId = id; v.elevation = ui.dp(6).toFloat() }
                    if (moved) { dragDy = dy; place() }
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) drop(id, v) else if (openId == id) close() else open(id)
                    v.performClick()
                }
                MotionEvent.ACTION_CANCEL -> { draggedId = null; dragDy = 0f; v.elevation = ui.dp(2).toFloat(); place() }
            }
            return true
        }
    }

    private fun drop(id: String, v: View) {
        val mid = v.y + v.height / 2f
        draggedId = null; dragDy = 0f; v.elevation = ui.dp(2).toFloat()
        flush()
        val note = notes.firstOrNull { it.id == id } ?: return
        val slot = host.slotAt(mid) ?: note.slot
        val r = host.pageRect(slot) ?: return place()
        val moved = note.copy(slot = slot, y = ((mid - r.top) / r.height()).coerceIn(.02f, .98f), updatedAt = System.currentTimeMillis())
        val next = notes.map { if (it.id == id) moved else it }
        if (host.save(next)) notes = next
        place()
    }

    private fun drawn(text: String): Boolean = text.isNotBlank() && (kr.penlens.render.MathSpans.mayHave(text) ||
        text.contains("**") || text.contains("```") || MARKDOWN.containsMatchIn(text))

    private var answers: AnswerViews? = null

    private fun card(n: PageNote, focusBody: Boolean): LinearLayout = with(ui) {
        val fill = parse(n.color)
        val col = stack().apply {
            background = shape(fill, 12, darker(fill, .8f))
            elevation = dp(10).toFloat()
            pad(this, 14, 8, 6, 10)
            isClickable = true
        }
        val top = row()
        val grip = moveGrip(R.string.move_page_note)
        cardPosition = FloatPosition(col, "memo").apply { bind(grip) }
        add(top, grip, 32, 40, right = 4)
        val title = EditText(context).apply {
            setText(n.title); hint = context.getString(R.string.memo2_title_hint); textSize = 15f; setTextColor(INK); setHintTextColor(HINT)
            typeface = android.graphics.Typeface.create(kr.penlens.render.TextFace.base, android.graphics.Typeface.BOLD)
            isSingleLine = true; background = null; setPadding(0, dp(6), 0, dp(6))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            contentDescription = context.getString(R.string.memo2_title)
        }
        add(top, title, 0, WRAP, 1f)
        add(top, icon(R.drawable.ic_minus, context.getString(R.string.memo2_collapse), tint = INK) { close() }, 40, 40)
        add(col, top, FILL, WRAP)
        val body = EditText(context).apply {
            setText(n.body); hint = context.getString(R.string.memo2_body_hint); textSize = 15f; setTextColor(INK); setHintTextColor(HINT)
            typeface = kr.penlens.render.TextFace.base
            background = null; gravity = Gravity.TOP or Gravity.START; setPadding(0, dp(2), dp(8), dp(6))
            minLines = 4; maxHeight = dp(320); isVerticalScrollBarEnabled = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            contentDescription = context.getString(R.string.memo2_body)
        }
        add(col, body, FILL, WRAP)
        if (!focusBody && drawn(n.body)) {
            val views = answers ?: AnswerViews(context, onResize = { post { if (card === col) placeCard() } }, light = true).also { answers = it }
            val inner = stack()
            val shown = object : android.widget.ScrollView(context) {
                override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, MeasureSpec.makeMeasureSpec(dp(320), MeasureSpec.AT_MOST))
            }.apply { isVerticalScrollBarEnabled = true; addView(inner); setPadding(0, dp(2), dp(8), dp(6)) }
            views.attach(inner, "memo:${n.id}:${n.body.hashCode()}", n.body)
            body.visibility = View.GONE
            var pencil: View? = null
            fun write() {
                if (body.visibility == View.VISIBLE) return
                shown.visibility = View.GONE; pencil?.visibility = View.GONE
                body.visibility = View.VISIBLE
                body.requestFocus(); body.setSelection(body.text.length); showKeyboard(body)
                post { if (card === col) placeCard() }
            }
            val taps = android.view.GestureDetector(context, object : android.view.GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean { write(); return true }
            })
            inner.getChildAt(0)?.setOnTouchListener { _, e -> taps.onTouchEvent(e); false }
            add(col, shown, FILL, WRAP)
            pencil = icon(R.drawable.ic_pencil, context.getString(R.string.memo2_edit), tint = INK) { write() }
            top.addView(pencil, top.childCount - 1, LinearLayout.LayoutParams(dp(40), dp(40)))
        }
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                dirty = true
                removeCallbacks(saveSoon); postDelayed(saveSoon, 800)
                tabs[n.id]?.text = current()?.label ?: n.label
            }
        }
        title.addTextChangedListener(watcher); body.addTextChangedListener(watcher)
        val bottom = row()
        PageNotes.COLORS.forEach { c ->
            val chosen = c.equals(n.color, true)
            val dot = View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL; setColor(parse(c)); setStroke(dp(if (chosen) 2 else 1), if (chosen) INK else darker(parse(c), .7f))
                }
                contentDescription = context.getString(R.string.memo2_color_named, context.getString(COLOR_NAMES[PageNotes.COLORS.indexOf(c)]))
                setOnClickListener { recolor(n.id, c) }
            }
            add(bottom, dot, 22, 22, right = 8)
        }
        flex(bottom)
        add(bottom, icon(R.drawable.ic_trash_2, context.getString(R.string.memo2_delete), tint = INK) { remove(n.id) }, 40, 40)
        add(col, bottom, FILL, WRAP, top = 2)
        titleField = title; bodyField = body
        col
    }

    private fun recolor(id: String, color: String) {
        flush()
        val next = notes.map { if (it.id == id) it.copy(color = color, updatedAt = System.currentTimeMillis()) else it }
        if (!host.save(next)) return
        notes = next
        val note = notes.first { it.id == id }
        card?.let { c ->
            val fill = parse(color)
            c.background = ui.shape(fill, 12, darker(fill, .8f))
            (c.getChildAt(c.childCount - 1) as? LinearLayout)?.let { bottom ->
                PageNotes.COLORS.forEachIndexed { i, col ->
                    val chosen = col.equals(color, true)
                    (bottom.getChildAt(i).background as? GradientDrawable)?.setStroke(ui.dp(if (chosen) 2 else 1), if (chosen) INK else darker(parse(col), .7f))
                }
            }
        }
        tabs[id]?.let { style(it, note, open = true) }
    }

    private fun remove(id: String) {
        flush()
        val gone = notes.firstOrNull { it.id == id } ?: return
        val next = notes.filter { it.id != id }
        if (!host.save(next)) return
        dropCard()
        notes = next
        rebuildTabs(); place()
        host.removed(gone) {
            if (notes.any { it.id == gone.id }) return@removed
            val back = notes + gone
            if (host.save(back)) { notes = back; rebuildTabs(); place() }
        }
    }

    private fun showKeyboard(v: View) =
        context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.showSoftInput(v, 0)

    private fun hideKeyboard(v: View) =
        context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.hideSoftInputFromWindow(v.windowToken, 0)

    companion object {
        private val MARKDOWN = Regex("(^|\\n)\\s*(#{1,6} |[-*+] |\\d+[.)] |> )")
        private const val TAB_H = 28
        private const val TAB_MAX = 132
        private const val CARD_W = 272
        private const val OVERLAP = 3
        private const val INK = 0xFF1F2330.toInt()
        private const val HINT = 0x991F2330.toInt()
        private val COLOR_NAMES = listOf(R.string.memo2_color_yellow, R.string.memo2_color_pink, R.string.memo2_color_blue,
            R.string.memo2_color_green, R.string.memo2_color_purple)

        fun parse(hex: String): Int = runCatching { android.graphics.Color.parseColor(hex) }.getOrDefault(0xFFFFF1A8.toInt())

        fun darker(color: Int, f: Float): Int {
            val r = ((color shr 16 and 0xFF) * f).toInt(); val g = ((color shr 8 and 0xFF) * f).toInt(); val b = ((color and 0xFF) * f).toInt()
            return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
}
