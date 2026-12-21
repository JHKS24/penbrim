package kr.penlens.ui

import kr.penlens.R

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.Layout
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import kr.penlens.domain.ListKind
import kr.penlens.domain.Paragraph
import kr.penlens.domain.Region
import kr.penlens.domain.RichText
import kr.penlens.domain.TextAlign
import kr.penlens.domain.TextFormat
import kr.penlens.domain.TextRole
import kr.penlens.domain.TextStyle
import kr.penlens.domain.TypedBlock
import kr.penlens.render.ParaSpan
import kr.penlens.render.RichSpan
import kr.penlens.render.RichSpans
import kr.penlens.render.NoteColors
import kr.penlens.render.TextScale
import kr.penlens.render.TextUnits
import kr.penlens.render.TypedBlockPainter
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

internal class PageTextEditor(private val ui: Ui, val layer: FrameLayout, private val host: Host) {
    interface Host {
        fun pageRect(slot: Int): RectF?
        fun aspect(slot: Int): Float
        fun save(slot: Int, before: TypedBlock?, role: TextRole, bounds: Region, text: String, rich: RichText,
                 done: (Result<TypedBlock?>) -> Unit)
        fun hide(slot: Int, id: String?)
        fun changed()
        fun scrollBy(dy: Float)
        fun boxMenu(anchor: View, x: Float, y: Float)
        fun toast(message: String)
        fun live(): Boolean = true
        fun startedTyping() {}
        fun openBoxAt(x: Float, y: Float): Boolean = false
        fun darkPage(): Boolean = false
        fun moved() {}
        fun pageAt(x: Float, y: Float): Int? = null
        fun carryBox(block: TypedBlock, to: Int, bounds: Region) {}
        fun translate(text: String, line: String?, at: RectF, anchor: View) {}
        fun webSearch(text: String) {}
    }

    data class State(val style: TextStyle, val para: Paragraph, val canUndo: Boolean, val canRedo: Boolean,
                     val editing: Boolean, val role: TextRole?)

    private class Session(val slot: Int, var block: TypedBlock?, val role: TextRole, var bounds: Region, var minBottom: Float)
    private data class Snap(val text: String, val rich: RichText, val start: Int, val end: Int)

    private val context: Context get() = ui.context
    private val scale = TextScale(1f)
    internal val ink get() = NoteColors.shown(TypedBlockPainter.INK, scale.dark)
    internal val accent get() = NoteColors.shown(TypedBlockPainter.ACCENT, scale.dark)
    private val imm get() = context.getSystemService(InputMethodManager::class.java)
    private var session: Session? = null
    private var held = false
    private var edit: PageEditText? = null
    private var frame: BoxFrame? = null
    private var paras = mutableListOf<Paragraph>()
    var typing = TextStyle.PLAIN
    private var typingChosen = false
        private set
    private var adjusting = false
    private var busy = false
    private var afterCommit: (() -> Unit)? = null
    private val undoStack = ArrayDeque<Snap>()
    private val redoStack = ArrayDeque<Snap>()
    private var lastEditAt = 0L

    val active get() = session != null
    val typingOpen get() = session != null && !held
    val saving get() = busy
    val slot: Int? get() = session?.slot
    val role: TextRole? get() = session?.role
    val unit: Float get() = scale.unit

    init {
        layer.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop && session != null) layer.post { keepCaretVisible() }
        }
    }

    fun open(slot: Int, block: TypedBlock?, role: TextRole, bounds: Region, text: String, rich: RichText, at: PointF?,
             focus: Boolean = true) {
        if (session != null) dropViews()
        held = !focus && role == TextRole.BOX
        val rect = host.pageRect(slot) ?: return
        val s = Session(slot, block, role, bounds, bounds.bottom)
        session = s
        host.hide(slot, block?.id)
        scale.unit = rect.width() / TypedBlockPainter.LOGICAL_W
        scale.dark = host.darkPage()
        val e = PageEditText(context)
        e.owner = this
        e.customSelectionActionModeCallback = selectionActions(e)
        e.setTextColor(ink)
        val sb = SpannableStringBuilder(text)
        RichSpans.apply(sb, rich, scale, ink, accent, fill = true)
        paras = MutableList(RichText.paragraphCount(text)) { rich.paragraph(it) }
        adjusting = true
        e.setText(sb, android.widget.TextView.BufferType.EDITABLE)
        reapplyParas(e.text)
        e.setSelection(e.text.length)
        adjusting = false
        e.addTextChangedListener(watcher)
        edit = e
        layer.addView(e, FrameLayout.LayoutParams(1, FrameLayout.LayoutParams.WRAP_CONTENT))
        if (role == TextRole.BOX) {
            val f = BoxFrame(context)
            frame = f
            layer.addView(f, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
        place()
        undoStack.clear(); redoStack.clear()
        typing = if (text.isNotEmpty()) styleBefore(e.text.length) else if (typingChosen) typing else kr.penlens.render.TextFace.newStyle
        typingChosen = false
        if (held) {
            e.isFocusableInTouchMode = false
            imm.hideSoftInputFromWindow(layer.windowToken, 0)
            host.changed()
            return
        }
        e.requestFocus()
        if (at != null) e.post {
            if (edit !== e) return@post
            val off = e.getOffsetForPosition(at.x - e.translationX, at.y - e.translationY)
            if (off >= 0) e.setSelection(off.coerceIn(0, e.text.length))
        }
        e.post { if (edit === e) { e.windowInsetsController?.show(android.view.WindowInsets.Type.ime()); keepCaretVisible() } }
        host.changed()
    }

    private fun startTyping(x: Float, y: Float) {
        val e = edit ?: return
        if (!held) return
        held = false
        e.isFocusableInTouchMode = true
        e.requestFocus()
        val off = e.getOffsetForPosition(x - e.translationX, y - e.translationY)
        if (off >= 0) e.setSelection(off.coerceIn(0, e.text.length))
        e.post { if (edit === e) { imm.showSoftInput(e, 0); keepCaretVisible() } }
        frame?.invalidate()
        host.startedTyping()
        host.changed()
    }

    fun refocus() {
        val e = edit ?: return
        place()
        e.requestFocus()
        imm.showSoftInput(e, 0)
    }

    fun commit(then: (() -> Unit)? = null) {
        val s = session
        val e = edit
        if (s == null || e == null) { then?.invoke(); return }
        if (then != null) afterCommit = then
        if (busy) return
        fun close() {
            imm.hideSoftInputFromWindow(e.windowToken, 0)
            dropViews()
            host.hide(s.slot, null)
            host.changed()
            val next = afterCommit
            afterCommit = null
            next?.invoke()
        }
        val full = e.text.toString()
        var len = full.length
        while (len > 0 && (full[len - 1] == '\n' || full[len - 1] == ' ' || full[len - 1] == '\t')) len--
        val text = full.substring(0, len)
        val rich = RichText(RichSpans.runs(e.text), paras.toList()).clipped(full, len)
        val bounds = boundsFor(s, text, rich)
        if (s.block == null && text.isBlank() ||
            s.block?.let { it.text == text && it.rich == rich.normalized(text.length) && it.bounds == bounds } == true) {
            close()
            return
        }
        if (text.isNotEmpty() && bounds.bottom >= 1f && TypedBlockPainter.height(text, rich, (bounds.right - bounds.left) * 1000f) /
            (TypedBlockPainter.logicalHeight(host.aspect(s.slot)) ?: 1414f) > 1f - bounds.top)
            host.toast(ui.context.getString(R.string.ui_text_beyond_the_bottom_of_the_page_is_hidden_shorten_it_or_contin))
        busy = true
        e.isEnabled = false
        frame?.visibility = View.INVISIBLE
        host.save(s.slot, s.block, s.role, bounds, text, rich) { result ->
            busy = false
            if (result.isSuccess) close() else {
                afterCommit = null
                e.isEnabled = true
                frame?.visibility = View.VISIBLE
                if (!held) refocus()
                host.toast(result.exceptionOrNull()?.shown(ui.context) ?: ui.context.getString(R.string.ui_could_not_save_the_text))
            }
        }
    }

    val block: TypedBlock? get() = session?.block

    fun deleteBox(done: ((Boolean) -> Unit)? = null) {
        val s = session ?: return
        val e = edit ?: return
        e.removeTextChangedListener(watcher)
        imm.hideSoftInputFromWindow(e.windowToken, 0)
        dropViews()
        val block = s.block ?: run { host.hide(s.slot, null); host.changed(); done?.invoke(false); return }
        busy = true
        host.save(s.slot, block, s.role, block.bounds, "", RichText.PLAIN) { result ->
            busy = false
            host.hide(s.slot, null)
            result.onFailure { host.toast(it.shown(ui.context) ?: ui.context.getString(R.string.ui_could_not_delete_the_text_box)) }
            done?.invoke(result.isSuccess)
        }
        host.changed()
    }

    private fun dropOutside(s: Session): Boolean {
        val b = s.bounds
        if (b.top >= 0f && b.bottom <= 1f) return false
        val here = host.pageRect(s.slot)
        val block = s.block
        if (here != null && block != null && held) {
            val cx = here.left + (b.left + b.right) / 2 * here.width()
            val cy = here.top + (b.top + b.bottom) / 2 * here.height()
            val to = host.pageAt(cx, cy)
            val there = to?.let { host.pageRect(it) }
            if (to != null && to != s.slot && there != null) {
                fun x(f: Float) = (here.left + f * here.width() - there.left) / there.width()
                fun y(f: Float) = (here.top + f * here.height() - there.top) / there.height()
                var l = x(b.left); var r = x(b.right); var t = y(b.top); var bottom = y(b.bottom)
                val sx = if (l < 0f) -l else if (r > 1f) (1f - r).coerceAtLeast(-l) else 0f
                val sy = if (t < 0f) -t else if (bottom > 1f) (1f - bottom).coerceAtLeast(-t) else 0f
                l += sx; r += sx; t += sy; bottom += sy
                dropViews()
                host.carryBox(block, to, Region(l, t, r, bottom))
                host.hide(s.slot, null)
                host.changed()
                return true
            }
        }
        val h = b.bottom - b.top
        val t = b.top.coerceIn(0f, (1f - h).coerceAtLeast(0f))
        s.bounds = Region(b.left, t, b.right, t + h); s.minBottom = t + h
        place()
        return false
    }

    private fun dropViews() {
        edit?.let { it.removeTextChangedListener(watcher); layer.removeView(it) }
        frame?.let { layer.removeView(it) }
        edit = null; frame = null; session = null; held = false
    }

    private fun textHeight(s: Session, width: Float): Float {
        val e = edit ?: return 0f
        val full = e.text.toString()
        var len = full.length
        while (len > 0 && (full[len - 1] == '\n' || full[len - 1] == ' ' || full[len - 1] == '\t')) len--
        val text = full.substring(0, len)
        val rich = RichText(RichSpans.runs(e.text), paras.toList()).clipped(full, len)
        val logicalH = TypedBlockPainter.logicalHeight(host.aspect(s.slot)) ?: 1414f
        return (TypedBlockPainter.height(text.ifEmpty { " " }, rich, width * TypedBlockPainter.LOGICAL_W) + 1f) / logicalH
    }

    private fun boundsFor(s: Session, text: String, rich: RichText): Region {
        val logicalH = TypedBlockPainter.logicalHeight(host.aspect(s.slot)) ?: 1414f
        val width = (s.bounds.right - s.bounds.left) * TypedBlockPainter.LOGICAL_W
        val h = (TypedBlockPainter.height(text.ifEmpty { " " }, rich, width) + 1f) / logicalH
        var bottom = s.bounds.top + h
        if (s.role == TextRole.BOX) bottom = maxOf(bottom, s.minBottom)
        bottom = bottom.coerceAtMost(1f)
        if (bottom <= s.bounds.top + .002f) bottom = (s.bounds.top + .01f).coerceAtMost(1f)
        return Region(s.bounds.left, s.bounds.top, s.bounds.right, bottom)
    }

    fun place() {
        val s = session ?: return
        val e = edit ?: return
        val rect = host.pageRect(s.slot)
        if (rect == null) { e.visibility = View.INVISIBLE; frame?.invalidate(); return }
        e.visibility = View.VISIBLE
        val unit = rect.width() / TypedBlockPainter.LOGICAL_W
        scale.unit = unit
        if (abs(e.textSize - TextUnits.BASE * unit) > .01f) e.setTextSize(TypedValue.COMPLEX_UNIT_PX, TextUnits.BASE * unit)
        val pad = (TypedBlockPainter.PAD * unit).roundToInt()
        if (e.paddingLeft != pad) e.setPadding(pad, pad, pad, pad)
        val w = ((s.bounds.right - s.bounds.left) * rect.width()).roundToInt().coerceAtLeast(pad * 2 + 8)
        val lp = e.layoutParams as FrameLayout.LayoutParams
        if (lp.width != w) { lp.width = w; e.layoutParams = lp }
        val minH = if (s.role == TextRole.BOX) ((s.minBottom - s.bounds.top) * rect.height()).roundToInt() else 0
        if (e.minHeight != minH) e.minHeight = minH
        e.translationX = rect.left + s.bounds.left * rect.width()
        e.translationY = rect.top + s.bounds.top * rect.height()
        frame?.invalidate()
        host.moved()
    }

    fun heldRect(): RectF? {
        val e = edit ?: return null
        if (!held || e.visibility != View.VISIBLE || e.width == 0) return null
        return RectF(e.translationX, e.translationY, e.translationX + e.width, e.translationY + e.height)
    }

    fun heldBlock(): TypedBlock? {
        val s = session?.takeIf { held } ?: return null
        val editable = edit?.text ?: return null
        val text = editable.toString()
        val rich = RichText(RichSpans.runs(editable), paras.toList()).normalized(text.length)
        return s.block?.copy(text = text, rich = rich, bounds = boundsFor(s, text, rich))
    }

    private fun keepCaretVisible() {
        val e = edit ?: return
        val l = e.layout ?: return
        val off = e.selectionEnd.coerceIn(0, e.text.length)
        val line = l.getLineForOffset(off)
        val top = e.translationY + e.totalPaddingTop + l.getLineTop(line)
        val bottom = e.translationY + e.totalPaddingTop + l.getLineBottom(line)
        val margin = ui.dp(28).toFloat()
        if (layer.height <= 0) return
        if (bottom > layer.height - margin) host.scrollBy(bottom - (layer.height - margin))
        else if (top < margin) host.scrollBy(top - margin)
    }

    fun caret(): Pair<Int, PointF>? {
        val s = session ?: return null
        val e = edit ?: return null
        val l = e.layout ?: return null
        val rect = host.pageRect(s.slot) ?: return null
        val off = e.selectionStart.coerceIn(0, e.text.length)
        val line = l.getLineForOffset(off)
        val x = e.translationX + e.totalPaddingLeft + l.getPrimaryHorizontal(off)
        val y = e.translationY + e.totalPaddingTop + l.getLineTop(line)
        return s.slot to PointF((x - rect.left) / rect.width(), (y - rect.top) / rect.height())
    }

    fun boxSpot(): Pair<Int, Float>? {
        val s = session ?: return null
        val e = edit ?: return null
        val l = e.layout ?: return null
        val rect = host.pageRect(s.slot) ?: return null
        val off = e.selectionStart.coerceIn(0, e.text.length)
        val line = l.getLineForOffset(off)
        val blank = e.text.subSequence(l.getLineStart(line), l.getLineEnd(line)).isBlank()
        val y = e.translationY + e.totalPaddingTop + if (blank) l.getLineTop(line) else l.getLineBottom(line)
        return s.slot to (y - rect.top) / rect.height()
    }

    fun state(): State {
        val e = edit
        val s = session
        if (e == null || s == null) return State(typing, Paragraph.PLAIN, false, false, false, null)
        val a = e.selectionStart.coerceAtLeast(0); val b = e.selectionEnd.coerceAtLeast(0)
        val style = if (a == b) typing else styleAt(e.text, minOf(a, b))
        return State(style, paras.getOrElse(paragraphAt(e.text, minOf(a, b))) { Paragraph.PLAIN },
            undoStack.isNotEmpty(), redoStack.isNotEmpty(), !held, s.role)
    }

    fun toggle(get: (TextStyle) -> Boolean, set: (TextStyle, Boolean) -> TextStyle) {
        val e = edit
        if (e == null) { typing = set(typing, !get(typing)); typingChosen = true; host.changed(); return }
        val a = minOf(e.selectionStart, e.selectionEnd); val b = maxOf(e.selectionStart, e.selectionEnd)
        if (a == b) { typing = set(typing, !get(typing)); host.changed(); return }
        val all = runsIn(e.text, a, b).all { get(it) }
        style { set(it, !all) }
    }

    fun style(change: (TextStyle) -> TextStyle) {
        val e = edit
        typing = change(typing)
        if (e == null) { typingChosen = true; host.changed(); return }
        val a = minOf(e.selectionStart, e.selectionEnd); val b = maxOf(e.selectionStart, e.selectionEnd)
        if (a != b) {
            remember()
            adjusting = true
            restyle(e.text, a, b, change)
            adjusting = false
        }
        host.changed()
    }

    fun format(f: TextFormat) {
        val e = edit
        typing = typing.copy(size = f.size, bold = f.bold)
        if (e == null) { typingChosen = true; host.changed(); return }
        remember()
        val (a, b) = paragraphRange(e)
        adjusting = true
        if (b > a) restyle(e.text, a, b) { it.copy(size = f.size, bold = f.bold) }
        adjusting = false
        host.changed()
    }

    fun align(value: TextAlign) = paragraphs { it.copy(align = value) }

    fun list(kind: ListKind) {
        val e = edit ?: return
        val (first, last) = paragraphIndices(e)
        val all = (first..last).all { paras.getOrElse(it) { Paragraph.PLAIN }.list == kind }
        paragraphs { it.copy(list = if (all) ListKind.NONE else kind, checked = false) }
    }

    fun indent(step: Int) = paragraphs { it.copy(indent = (it.indent + step).coerceIn(0, Paragraph.MAX_INDENT)) }

    fun mathAtCursor(): MathPanel.Here? {
        val e = edit ?: return null
        val text = e.text.toString()
        if (!kr.penlens.render.MathSpans.mayHave(text)) return null
        val at = e.selectionStart
        val m = kr.penlens.domain.MathText.parse(text).math.firstOrNull { at > it.start && at < it.end } ?: return null
        return MathPanel.Here(m.start until m.end, text.substring(m.texStart, m.texEnd), m.kind == kr.penlens.domain.MathText.Kind.DISPLAY)
    }

    fun insertMath(tex: String, display: Boolean, replace: IntRange? = null) = insertPlain(replace) { text, start, end ->
        val body = tex.trim().replace(Regex("(?<!\\\\)\\$"), "\\\\\\$")
        val before = if (display && start > 0 && text[start - 1] != '\n') "\n" else ""
        val after = if (display && end < text.length && text[end] != '\n') "\n" else ""
        val mark = if (display) "\$\$" else "\$"
        (before + mark + body + mark + after) to after.length
    }

    fun insertText(value: String) = insertPlain(null) { _, _, _ -> value to 0 }

    private fun insertPlain(replace: IntRange?, piece: (CharSequence, Int, Int) -> Pair<String, Int>) {
        val e = edit ?: return
        val text = e.text
        val (start, end) = if (replace != null) replace.first.coerceIn(0, text.length).let { it to (replace.last + 1).coerceIn(it, text.length) }
            else (minOf(e.selectionStart, e.selectionEnd).takeIf { it >= 0 } ?: text.length).let { a ->
                a to (maxOf(e.selectionStart, e.selectionEnd).takeIf { it >= a } ?: a) }
        val (value, tail) = piece(text, start, end)
        lastEditAt = 0L
        text.replace(start, end, value)
        val cursor = (start + value.length - tail).coerceIn(0, text.length)
        if (held) {
            held = false
            e.isFocusableInTouchMode = true
            frame?.invalidate()
            host.startedTyping()
        }
        e.setSelection(cursor)
        refocus()
        host.changed()
    }

    private fun paragraphs(change: (Paragraph) -> Paragraph) {
        val e = edit ?: return
        remember()
        val (first, last) = paragraphIndices(e)
        for (i in first..last) if (i < paras.size) paras[i] = change(paras[i])
        adjusting = true
        reapplyParas(e.text)
        adjusting = false
        e.invalidate()
        host.changed()
    }

    fun undo() {
        val e = edit ?: return
        val snap = undoStack.removeLastOrNull() ?: return
        redoStack.addLast(snapshot(e))
        restore(e, snap)
    }

    fun redo() {
        val e = edit ?: return
        val snap = redoStack.removeLastOrNull() ?: return
        undoStack.addLast(snapshot(e))
        restore(e, snap)
    }

    private fun remember() {
        val e = edit ?: return
        undoStack.addLast(snapshot(e))
        if (undoStack.size > 100) undoStack.removeFirst()
        redoStack.clear()
    }

    private fun selectionActions(e: EditText) = object : android.view.ActionMode.Callback {
        override fun onCreateActionMode(mode: android.view.ActionMode, menu: android.view.Menu): Boolean {
            menu.add(android.view.Menu.NONE, PICKED_TRANSLATE, 60, context.getString(R.string.quick_translate))
            menu.add(android.view.Menu.NONE, PICKED_WEB, 61, context.getString(R.string.ui_search_the_web))
            return true
        }
        override fun onPrepareActionMode(mode: android.view.ActionMode, menu: android.view.Menu): Boolean {
            val assist = menu.findItem(android.R.id.textAssist) ?: return false
            val ours = context.getString(R.string.quick_translate)
            if (assist.title?.toString()?.trim()?.equals(ours, ignoreCase = true) != true) return false
            menu.removeItem(android.R.id.textAssist)
            return true
        }
        override fun onActionItemClicked(mode: android.view.ActionMode, item: android.view.MenuItem): Boolean {
            val start = minOf(e.selectionStart, e.selectionEnd).coerceAtLeast(0)
            val end = maxOf(e.selectionStart, e.selectionEnd).coerceAtMost(e.text.length)
            val picked = if (end > start) e.text.substring(start, end).trim() else ""
            if (picked.isEmpty()) return false
            when (item.itemId) {
                PICKED_TRANSLATE -> host.translate(picked, paragraphAround(e.text, start, end), spanRect(e, start, end), e)
                PICKED_WEB -> host.webSearch(picked)
                else -> return false
            }
            mode.finish()
            return true
        }
        override fun onDestroyActionMode(mode: android.view.ActionMode) = Unit
    }

    private fun paragraphAround(text: CharSequence, start: Int, end: Int): String? {
        val from = text.lastIndexOf('\n', (start - 1).coerceAtLeast(0)).let { if (it < 0 || it >= start) 0 else it + 1 }
        val to = text.indexOf('\n', end).let { if (it < 0) text.length else it }
        return text.subSequence(from, to).toString().trim().take(400).ifEmpty { null }
    }

    private fun spanRect(e: EditText, start: Int, end: Int): RectF {
        val layout = e.layout ?: return RectF(0f, 0f, e.width.toFloat(), e.height.toFloat())
        val first = layout.getLineForOffset(start); val last = layout.getLineForOffset(end)
        val left = if (first == last) minOf(layout.getPrimaryHorizontal(start), layout.getPrimaryHorizontal(end)) else layout.getLineLeft(first)
        val right = if (first == last) maxOf(layout.getPrimaryHorizontal(start), layout.getPrimaryHorizontal(end))
            else (first..last).maxOf { layout.getLineRight(it) }
        val dx = (e.totalPaddingLeft - e.scrollX).toFloat(); val dy = (e.totalPaddingTop - e.scrollY).toFloat()
        return RectF(left + dx, layout.getLineTop(first) + dy, right + dx, layout.getLineBottom(last) + dy)
    }

    private fun snapshot(e: EditText) = Snap(e.text.toString(), RichText(RichSpans.runs(e.text), paras.toList()),
        e.selectionStart, e.selectionEnd)

    private fun restore(e: EditText, snap: Snap) {
        adjusting = true
        e.text.replace(0, e.text.length, snap.text)
        RichSpans.apply(e.text, snap.rich, scale, ink, accent, fill = true)
        paras = MutableList(RichText.paragraphCount(snap.text)) { snap.rich.paragraph(it) }
        reapplyParas(e.text)
        e.setSelection(snap.start.coerceIn(0, e.text.length), snap.end.coerceIn(0, e.text.length))
        adjusting = false
        typing = styleBefore(e.selectionStart)
        imm.restartInput(e)
        host.changed()
    }

    private fun styleAt(text: Spanned, index: Int): TextStyle {
        if (text.isEmpty()) return typing
        val i = index.coerceIn(0, text.length - 1)
        return text.getSpans(i, i + 1, RichSpan::class.java).firstOrNull()?.style ?: TextStyle.PLAIN
    }

    private fun styleBefore(pos: Int): TextStyle {
        val text = edit?.text ?: return typing
        if (text.isEmpty()) return typing
        return styleAt(text, if (pos > 0) pos - 1 else pos)
    }

    private fun runsIn(text: Spanned, a: Int, b: Int): List<TextStyle> =
        text.getSpans(a, b, RichSpan::class.java).map { it.style }.ifEmpty { listOf(TextStyle.PLAIN) }

    private fun restyle(text: Spannable, a: Int, b: Int, change: (TextStyle) -> TextStyle) {
        if (b <= a) return
        val pieces = ArrayList<Triple<Int, Int, TextStyle>>()
        for (span in text.getSpans(a, b, RichSpan::class.java)) {
            val s = text.getSpanStart(span); val e = text.getSpanEnd(span)
            text.removeSpan(span)
            if (s < a) text.setSpan(RichSpan(span.style, scale), s, a, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (e > b) text.setSpan(RichSpan(span.style, scale), b, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            pieces += Triple(maxOf(s, a), minOf(e, b), span.style)
        }
        pieces.sortBy { it.first }
        var at = a
        val filled = ArrayList<Triple<Int, Int, TextStyle>>()
        for (p in pieces) {
            if (p.first > at) filled += Triple(at, p.first, TextStyle.PLAIN)
            if (p.second > p.first) filled += p
            at = maxOf(at, p.second)
        }
        if (at < b) filled += Triple(at, b, TextStyle.PLAIN)
        for ((s, e, st) in filled) if (e > s) text.setSpan(RichSpan(change(st), scale), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun reapplyParas(text: Spannable) {
        val count = RichText.paragraphCount(text)
        while (paras.size < count) paras += Paragraph.PLAIN
        while (paras.size > count) paras.removeAt(paras.size - 1)
        RichSpans.paragraphs(text, paras, scale, ink, accent)
    }

    private fun paragraphAt(text: CharSequence, offset: Int): Int {
        var n = 0
        for (i in 0 until offset.coerceIn(0, text.length)) if (text[i] == '\n') n++
        return n
    }

    private fun paragraphIndices(e: EditText): Pair<Int, Int> {
        val a = minOf(e.selectionStart, e.selectionEnd).coerceAtLeast(0)
        val b = maxOf(e.selectionStart, e.selectionEnd).coerceAtLeast(0)
        return paragraphAt(e.text, a) to paragraphAt(e.text, b)
    }

    private fun paragraphRange(e: EditText): Pair<Int, Int> {
        val t = e.text
        val a = minOf(e.selectionStart, e.selectionEnd).coerceAtLeast(0)
        val b = maxOf(e.selectionStart, e.selectionEnd).coerceAtLeast(0)
        var s = a; while (s > 0 && t[s - 1] != '\n') s--
        var end = b; while (end < t.length && t[end] != '\n') end++
        return s to end
    }

    fun richForMarks(): RichText = RichText(emptyList(), paras)

    private var editStart = 0
    private var editParagraph = 0
    private var removedBreaks = 0
    private var removedText = ""
    private var paragraphWasEmpty = false
    private var insStart = 0
    private var insEnd = 0

    private val watcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {
            if (adjusting) return
            val now = android.os.SystemClock.uptimeMillis()
            if (edit != null && now - lastEditAt > 900) remember()
            editStart = start
            editParagraph = paragraphAt(s, start)
            removedText = s.subSequence(start, start + count).toString()
            removedBreaks = removedText.count { it == '\n' }
            var ps = start; while (ps > 0 && s[ps - 1] != '\n') ps--
            var pe = start; while (pe < s.length && s[pe] != '\n') pe++
            paragraphWasEmpty = count == 0 && ps == pe
        }

        override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {
            if (adjusting) return
            insStart = start; insEnd = start + count
        }

        override fun afterTextChanged(text: Editable) {
            if (adjusting) return
            val e = edit ?: return
            lastEditAt = android.os.SystemClock.uptimeMillis()
            adjusting = true
            try {
                if (insEnd > insStart) restyle(text, insStart, insEnd) { typing }
                val added = (insStart until insEnd).count { text[it] == '\n' }
                val p = editParagraph.coerceIn(0, (paras.size - 1).coerceAtLeast(0))
                val base = paras.getOrElse(p) { Paragraph.PLAIN }
                val after = paras.getOrElse(p + 1) { Paragraph.PLAIN }
                val next = ArrayList<Paragraph>(paras.size + added)
                next.addAll(paras.take(p + 1))
                repeat(added) { next += base.copy(checked = false) }
                next.addAll(paras.drop(p + 1 + removedBreaks))
                paras = next
                if (added == 1 && insEnd - insStart == 1 && removedBreaks == 0 && paragraphWasEmpty && base.list != ListKind.NONE) {
                    text.delete(insStart, insEnd)
                    paras.removeAt(p + 1)
                    paras[p] = paras[p].copy(list = ListKind.NONE, checked = false)
                    e.setSelection(insStart.coerceAtMost(text.length))
                    e.post { imm.restartInput(e) }
                } else if (removedText == "\n" && insEnd == insStart && after.list != ListKind.NONE) {
                    text.insert(editStart, "\n")
                    restyle(text, editStart, editStart + 1) { styleAt(text, (editStart - 1).coerceAtLeast(0)) }
                    paras.add(p + 1, after.copy(list = ListKind.NONE, checked = false))
                    e.setSelection(editStart + 1)
                    e.post { imm.restartInput(e) }
                }
                reapplyParas(text)
            } finally { adjusting = false }
            host.changed()
            e.post { keepCaretVisible() }
        }
    }

    internal fun selectionChanged(a: Int, b: Int) {
        if (adjusting || session == null) return
        if (a == b) typing = styleBefore(a)
        host.changed()
        edit?.post { keepCaretVisible() }
    }

    internal fun backPressed() = commit()

    internal fun boxTap(e: EditText, x: Float, y: Float): Boolean =
        session?.role == TextRole.BODY && host.openBoxAt(x + e.translationX, y + e.translationY)

    internal fun checkTap(e: EditText, x: Float, y: Float): Boolean {
        val l = e.layout ?: return false
        val line = l.getLineForVertical((y - e.totalPaddingTop + e.scrollY).roundToInt())
        val start = l.getLineStart(line)
        if (start > 0 && e.text[start - 1] != '\n') return false
        val index = paragraphAt(e.text, start)
        val p = paras.getOrNull(index) ?: return false
        if (p.list != ListKind.CHECK || p.align != TextAlign.LEFT) return false
        val lx = x - e.totalPaddingLeft
        val from = p.indent * TextUnits.INDENT * scale.unit
        if (lx < from - 4 * scale.unit || lx > from + TextUnits.MARK * scale.unit) return false
        remember()
        paras[index] = p.copy(checked = !p.checked)
        adjusting = true
        reapplyParas(e.text)
        adjusting = false
        e.invalidate()
        e.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        host.changed()
        return true
    }

    @SuppressLint("ViewConstructor")
    internal class PageEditText(context: Context) : EditText(context) {
        var owner: PageTextEditor? = null
        private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var downX = 0f
        private var downY = 0f

        init {
            background = null
            includeFontPadding = false
            isFallbackLineSpacing = false
            breakStrategy = Layout.BREAK_STRATEGY_SIMPLE
            hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
            textDirection = TEXT_DIRECTION_FIRST_STRONG_LTR
            typeface = kr.penlens.render.TextFace.base
            setTextColor(TypedBlockPainter.INK)
            highlightColor = 0x55364D9B
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            setHorizontallyScrolling(false)
            minLines = 1
            contentDescription = context.getString(R.string.page_body_description)
        }

        override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
            super.onConfigurationChanged(newConfig)
            contentDescription = context.getString(R.string.page_body_description)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))

        override fun onSelectionChanged(selStart: Int, selEnd: Int) {
            super.onSelectionChanged(selStart, selEnd)
            owner?.selectionChanged(selStart, selEnd)
        }

        override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
            if (keyCode == KeyEvent.KEYCODE_BACK && owner != null) {
                if (event.action == KeyEvent.ACTION_UP) owner?.backPressed()
                return true
            }
            return super.onKeyPreIme(keyCode, event)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val l = layout ?: return
            val o = owner ?: return
            canvas.save()
            canvas.translate(totalPaddingLeft.toFloat(), totalPaddingTop.toFloat())
            TypedBlockPainter.trailingMark(canvas, l, text, o.richForMarks(), markPaint, o.unit, o.ink, o.accent)
            canvas.restore()
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = event.x; downY = event.y }
                MotionEvent.ACTION_UP -> if (hypot(event.x - downX, event.y - downY) < ViewConfiguration.get(context).scaledTouchSlop &&
                    (owner?.checkTap(this, event.x, event.y) == true || owner?.boxTap(this, event.x, event.y) == true)) {
                    cancelLongPress()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }

    @SuppressLint("ViewConstructor")
    private inner class BoxFrame(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val hit = ui.dp(24).toFloat()
        private val band = ui.dp(18).toFloat()
        private var tapInside = false
        private var mode = -2
        private var lastX = 0f
        private var downBounds: Region? = null
        private var downMin = 0f
        private var downHeight = 0f
        private var lastY = 0f
        private var downX = 0f
        private var downY = 0f
        private var moved = false
        private val hold = Runnable {
            if (!moved && mode == -1) { performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); host.boxMenu(this, downX, downY); mode = -2; tapInside = false }
        }

        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

        private fun box(): RectF? {
            val e = edit ?: return null
            if (e.visibility != View.VISIBLE || e.width == 0) return null
            val o = ui.dp(3).toFloat()
            return RectF(e.translationX - o, e.translationY - o, e.translationX + e.width + o, e.translationY + e.height + o)
        }

        private fun handles(r: RectF) = listOf(
            PointF(r.left, r.top), PointF(r.centerX(), r.top), PointF(r.right, r.top), PointF(r.right, r.centerY()),
            PointF(r.right, r.bottom), PointF(r.centerX(), r.bottom), PointF(r.left, r.bottom), PointF(r.left, r.centerY()))

        override fun onDraw(canvas: Canvas) {
            val r = box() ?: return
            paint.style = Paint.Style.STROKE; paint.strokeWidth = ui.dp(1).toFloat() * 1.5f; paint.color = Palette.accent
            canvas.drawRect(r, paint)
            for (h in handles(r)) {
                paint.style = Paint.Style.FILL; paint.color = 0xFFFFFFFF.toInt()
                canvas.drawCircle(h.x, h.y, ui.dp(6).toFloat(), paint)
                paint.style = Paint.Style.STROKE; paint.color = Palette.accent
                canvas.drawCircle(h.x, h.y, ui.dp(6).toFloat(), paint)
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            val s = session ?: return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val r = box() ?: return false
                    val x = event.x; val y = event.y
                    val handle = handles(r).indexOfFirst { hypot(it.x - x, it.y - y) < hit }
                    val nearEdge = x in r.left - band..r.right + band && y in r.top - band..r.bottom + band &&
                        (abs(x - r.left) < band || abs(x - r.right) < band || abs(y - r.top) < band || abs(y - r.bottom) < band)
                    val inside = held && r.contains(x, y)
                    mode = if (handle >= 0) handle else if (nearEdge || inside) -1 else return false
                    tapInside = held && handle < 0 && r.contains(x, y)
                    lastX = x; lastY = y; downX = x; downY = y; moved = false
                    downBounds = s.bounds; downMin = s.minBottom
                    downHeight = host.pageRect(s.slot)?.let { page -> (edit?.height ?: 0) / page.height() } ?: 0f
                    parent?.requestDisallowInterceptTouchEvent(true)
                    if (mode == -1) postDelayed(hold, ViewConfiguration.getLongPressTimeout().toLong())
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (mode == -2) return true
                    val slop = if (tapInside) ViewConfiguration.get(context).scaledTouchSlop.toFloat() else ui.dp(4).toFloat()
                    if (!moved && hypot(event.x - downX, event.y - downY) < slop) return true
                    moved = true; removeCallbacks(hold)
                    val rect = host.pageRect(s.slot) ?: return true
                    val start = downBounds ?: return true
                    val dx = (event.x - downX) / rect.width(); val dy = (event.y - downY) / rect.height()
                    lastX = event.x; lastY = event.y
                    var (l, t, r, _) = start
                    var mb = downMin
                    val minW = .06f
                    when (mode) {
                        -1 -> {
                            val w = r - l; val h = maxOf(mb - t, downHeight)
                            l = (l + dx).coerceIn(0f, 1f - w); r = l + w
                            val nt = if (held && s.block != null) (t + dy).coerceIn(-1f - h, 2f)
                                else (t + dy).coerceIn(0f, (1f - h).coerceAtLeast(0f))
                            mb += nt - t; t = nt
                        }
                        else -> {
                            if (mode in intArrayOf(0, 6, 7)) l = (l + dx).coerceIn(0f, (r - minW).coerceAtLeast(0f))
                            if (mode in intArrayOf(2, 3, 4)) r = (r + dx).coerceIn((l + minW).coerceAtMost(1f), 1f)
                            if (mode in intArrayOf(0, 1, 2)) t = (t + dy).coerceIn(0f, (mb - .01f).coerceAtLeast(0f))
                            if (mode in intArrayOf(4, 5, 6)) mb = (mb + dy).coerceIn((t + maxOf(.01f, textHeight(s, r - l))).coerceAtMost(1f), 1f)
                        }
                    }
                    s.bounds = Region(l, t, r, maxOf(mb, t + .01f)); s.minBottom = maxOf(mb, t + .01f)
                    place()
                    return true
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                    removeCallbacks(hold)
                    if (moved) {
                        downBounds?.let { s.bounds = it }
                        s.minBottom = downMin
                        place()
                    }
                    mode = -2; tapInside = false; moved = false
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    removeCallbacks(hold)
                    if (mode == -1 && moved && dropOutside(s)) { mode = -2; tapInside = false; return true }
                    if (mode >= -1 && moved) host.changed()
                    if (mode == -1 && !moved && tapInside) startTyping(event.x, event.y)
                    mode = -2; tapInside = false
                    return true
                }
            }
            return true
        }
    }
}

private const val PICKED_TRANSLATE = 0x50e1
private const val PICKED_WEB = 0x50e2
