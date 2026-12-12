package kr.penlens.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.TextView
import kr.penlens.R
import kr.penlens.domain.Kind
import kr.penlens.domain.Notebook
import kr.penlens.domain.Region
import kr.penlens.domain.Stroke
import kr.penlens.domain.TextMatch
import kr.penlens.domain.Tool
import kr.penlens.domain.TypedBlock
import kr.penlens.ocr.InkLines
import kr.penlens.ocr.InkSearchIndex
import kr.penlens.ocr.KoreanInk
import kr.penlens.render.PaperView
import kr.penlens.render.PdfPages
import kr.penlens.render.TypedBlockPainter
import java.util.concurrent.ExecutorService

internal class NoteSearch(
    private val ui: Ui,
    private val paper: () -> PaperView,
    private val pdf: PdfPages,
    private val inkIndex: () -> InkSearchIndex,
    private val note: () -> Notebook,
    private val order: () -> List<Int>,
    private val aspectOf: (Int) -> Float,
    private val text: (Int) -> List<TypedBlock>,
    private val ink: (Int) -> List<Stroke>,
    private val io: ExecutorService,
    private val notice: (String, String, () -> Unit) -> Unit,
    private val toast: (String) -> Unit,
    private val close: () -> Unit,
) {
    private class Hit(val slot: Int, val position: Int, val box: Region)

    private val context: Context get() = ui.context
    private val main = Handler(Looper.getMainLooper())
    var query = ""
        private set
    private val hits = ArrayList<Hit>()
    private var focused: Hit? = null
    private var userMoved = false
    @Volatile private var generation = 0
    private var startPosition = 0
    private var pdfDone = true
    private var textDone = true
    private var inkDone = true
    private var modelOffered = false
    private var repairOffered = false
    private var lastSubmit = 0L
    private var submitted = false

    private var field: EditText? = null
    private var count: TextView? = null
    private var spinner: ProgressBar? = null
    private var clear: View? = null
    private var up: ImageButton? = null
    private var down: ImageButton? = null
    private val debounce = Runnable { run(field?.text?.toString().orEmpty()) }

    fun bar(): View = with(ui) {
        row().apply {
            setBackgroundColor(Palette.paper); pad(this, 6, 0, 8, 0)
            add(this, icon(R.drawable.ic_arrow_left, ui.context.getString(R.string.library_close_search)) { close() }, 44, 44)
            val box = row().apply { background = shape(Palette.neutral, 22); pad(this, 14, 0, 4, 0) }
            add(box, iconMark(R.drawable.ic_search, Palette.quiet).apply { pad(this, 0, 0) }, 18, 18)
            val input = EditText(context).apply {
                hint = ui.context.getString(R.string.library_search); contentDescription = ui.context.getString(R.string.ui_search_this_note)
                setSingleLine(); background = null; textSize = 16f; setTextColor(Palette.ink)
                setPadding(0, 0, 0, 0)
                inputType = InputType.TYPE_CLASS_TEXT
                imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                setText(query); setSelection(query.length)
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(s: Editable?) {
                        clear?.visibility = if (s.isNullOrEmpty()) View.INVISIBLE else View.VISIBLE
                        main.removeCallbacks(debounce); main.postDelayed(debounce, 280)
                    }
                })
                fun submit(typed: String, back: Boolean = false) {
                    val now = android.os.SystemClock.uptimeMillis()
                    if (now - lastSubmit < 350) return
                    lastSubmit = now
                    main.removeCallbacks(debounce)
                    when {
                        typed != query -> { run(typed); submitted = true }
                        !submitted -> submitted = true
                        else -> step(if (back) -1 else 1)
                    }
                    hideKeyboard()
                }
                setOnEditorActionListener { v, action, event ->
                    if (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER) {
                        if (event.action == KeyEvent.ACTION_DOWN) submit(v.text.toString(), event.isShiftPressed)
                        return@setOnEditorActionListener true
                    }
                    if (action != EditorInfo.IME_ACTION_SEARCH) return@setOnEditorActionListener false
                    submit(v.text.toString())
                    true
                }
            }
            field = input
            add(box, input, 0, 44, 1f, left = 8)
            clear = icon(R.drawable.ic_x, ui.context.getString(R.string.search_clear), tint = Palette.quiet) { input.setText(""); showKeyboard() }.apply {
                visibility = if (query.isEmpty()) View.INVISIBLE else View.VISIBLE
            }
            add(box, clear!!, 36, 36)
            add(this, box, 0, 44, 1f, left = 2, right = 8)
            spinner = ProgressBar(context, null, android.R.attr.progressBarStyleSmall).apply {
                contentDescription = ui.context.getString(R.string.ui_searching); visibility = View.GONE
            }
            add(this, spinner!!, 18, 18, right = 8)
            count = text("", 14, Palette.muted).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
            add(this, count!!, WRAP, 44, right = 2)
            up = icon(R.drawable.ic_chevron_up, ui.context.getString(R.string.search_prev)) { step(-1) }
            down = icon(R.drawable.ic_chevron_down, ui.context.getString(R.string.search_next)) { step(1) }
            add(this, up!!, 44, 44)
            add(this, down!!, 44, 44)
            refresh()
        }
    }

    fun focus() {
        field?.requestFocus()
        field?.post { showKeyboard() }
    }

    fun find(value: String) {
        field?.let { it.setText(value); it.setSelection(value.length) }
        main.removeCallbacks(debounce)
        run(value)
        submitted = true
        hideKeyboard()
    }

    fun stop() {
        generation++
        main.removeCallbacks(debounce)
        hideKeyboard()
        hits.clear(); focused = null
        paper().searchHits = emptyMap(); paper().searchFocus = null
        field = null; count = null; spinner = null; clear = null; up = null; down = null
    }

    private fun run(value: String) {
        query = value
        val gen = ++generation
        val alive = { generation == gen }
        hits.clear(); focused = null; userMoved = false; submitted = false
        if (value.isNotBlank()) kr.penlens.render.Perf.begin("search")
        publish()
        if (value.isBlank()) { pdfDone = true; textDone = true; inkDone = true; refresh(); return }
        val book = note()
        val slots = order()
        startPosition = slots.indexOf(book.page).coerceAtLeast(0)
        val pages = slots.drop(startPosition) + slots.take(startPosition)
        val aspects = pages.associateWith(aspectOf)

        textDone = false
        io.execute {
            val found = ArrayList<Pair<Int, List<Region>>>()
            for (slot in pages) {
                if (!alive()) return@execute
                val blocks = runCatching { text(slot) }.getOrDefault(emptyList())
                val aspect = aspects.getValue(slot)
                val boxes = blocks.flatMap { block -> TextMatch.find(block.text, value).flatMap { TypedBlockPainter.boxes(aspect, block, it) } }
                if (boxes.isNotEmpty()) found += slot to boxes
            }
            main.post { if (alive()) { addAll(found); textDone = true; refresh() } }
        }

        pdfDone = book.kind != Kind.PDF
        if (!pdfDone) pdf.search(book.id, pages, value, alive, { slot, boxes -> add(slot, boxes) }, { pdfDone = true; refresh() })

        inkDone = false
        KoreanInk.ready { ready ->
            if (!alive()) return@ready
            if (ready.getOrNull() == true) readInk(book.id, pages, aspects, 0, value, alive)
            else {
                inkDone = true; refresh()
                if (!modelOffered && pages.take(40).any { slot -> ink(slot).any { it.tool == Tool.PEN } }) {
                    modelOffered = true
                    notice(ui.context.getString(R.string.ui_searching_handwriting_requires_a_recognition_model_about_20_mb), ui.context.getString(R.string.ui_download)) {
                        toast(ui.context.getString(R.string.ui_downloading_the_handwriting_model))
                        KoreanInk.download { result ->
                            if (result.isSuccess) { if (field != null) run(query) }
                            else toast(ui.context.getString(R.string.ui_could_not_download_the_model_check_your_connection))
                        }
                    }
                }
            }
        }
        refresh()
    }

    private fun readInk(id: String, pages: List<Int>, aspects: Map<Int, Float>, i: Int, value: String, alive: () -> Boolean) {
        if (!alive()) return
        if (i >= pages.size) { inkDone = true; refresh(); return }
        val slot = pages[i]
        val strokes = ink(slot)
        if (strokes.none { it.tool == Tool.PEN }) { main.post { readInk(id, pages, aspects, i + 1, value, alive) }; return }
        inkIndex().page(id, slot, strokes, aspects.getValue(slot), alive) { reads ->
            if (!alive()) return@page
            if (reads == null && inkIndex().broken) {
                inkDone = true; refresh()
                if (!repairOffered) {
                    repairOffered = true
                    notice(ui.context.getString(R.string.ui_the_handwriting_recognition_model_is_incomplete), ui.context.getString(R.string.ui_download_again)) {
                        toast(ui.context.getString(R.string.ui_downloading_the_handwriting_model_again))
                        KoreanInk.reinstall { result ->
                            inkIndex().reset()
                            if (result.isSuccess) { repairOffered = false; if (field != null) run(query) }
                            else toast(ui.context.getString(R.string.ui_could_not_download_the_model_check_your_connection))
                        }
                    }
                }
                return@page
            }
            val boxes = ArrayList<Region>()
            reads?.forEach { read ->
                val (candidate, found) = read.candidates.map { it to TextMatch.find(it, value) }
                    .filter { it.second.isNotEmpty() }.maxByOrNull { InkLines.fit(read.line, it.first) } ?: return@forEach
                found.forEach { boxes += InkLines.spans(read.line, candidate, it) }
            }
            if (boxes.isNotEmpty()) add(slot, boxes)
            main.post { readInk(id, pages, aspects, i + 1, value, alive) }
        }
    }

    private fun add(slot: Int, boxes: List<Region>) = addAll(listOf(slot to boxes))

    private fun addAll(found: List<Pair<Int, List<Region>>>) {
        val order = order()
        var any = false
        for ((slot, boxes) in found) {
            val position = order.indexOf(slot)
            if (position < 0) continue
            boxes.forEach { hits += Hit(slot, position, it) }
            any = any || boxes.isNotEmpty()
        }
        if (!any) return
        hits.sortWith(compareBy<Hit>({ it.position }, { (it.box.top * 50).toInt() }, { it.box.left }))
        if (!userMoved) {
            val best = hits.firstOrNull { it.position >= startPosition } ?: hits.first()
            if (best !== focused) { focused = best; reveal() }
        }
        publish()
        refresh()
    }

    private fun step(delta: Int) {
        if (hits.isEmpty()) return
        userMoved = true
        val at = hits.indexOf(focused).let { if (it < 0) 0 else it }
        focused = hits[Math.floorMod(at + delta, hits.size)]
        reveal()
        publish()
        refresh()
    }

    private fun reveal() {
        val hit = focused ?: return
        paper().revealRegion(hit.slot, hit.box)
    }

    private fun publish() {
        val view = paper()
        view.searchHits = hits.groupBy({ it.slot }, { it.box })
        view.searchFocus = focused?.let { it.slot to it.box }
    }

    private fun refresh() {
        val done = pdfDone && textDone && inkDone
        if (done && query.isNotBlank()) kr.penlens.render.Perf.end("search", "hits=${hits.size} chars=${query.length}")
        val busy = query.isNotBlank() && !done
        spinner?.visibility = if (busy) View.VISIBLE else View.GONE
        count?.text = when {
            query.isBlank() -> ""
            hits.isEmpty() -> if (done) ui.context.getString(R.string.search_none) else ""
            else -> "${hits.indexOf(focused) + 1}/${hits.size}"
        }
        count?.contentDescription = if (hits.isEmpty()) count?.text else ui.context.getString(R.string.label_result_of, hits.size, hits.indexOf(focused) + 1)
        listOfNotNull(up, down).forEach { it.isEnabled = hits.isNotEmpty(); it.alpha = if (hits.isNotEmpty()) 1f else .35f }
    }

    private fun showKeyboard() {
        val input = field ?: return
        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(input, 0)
    }

    private fun hideKeyboard() {
        val input = field ?: return
        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(input.windowToken, 0)
    }
}
