package kr.penlens.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Typeface
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.GridLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import kr.penlens.R
import kr.penlens.domain.Calculator
import kr.penlens.math.MathCatalog
import kr.penlens.math.MathFormulas
import kr.penlens.render.MathSpans
import java.io.File

internal class MathPanel(private val ui: Ui) {
    private val context: Context get() = ui.context
    private val formulas by lazy { MathFormulas(File(context.filesDir, "math/formulas.json")) }

    class Here(val range: IntRange, val tex: String, val display: Boolean)

    fun show(here: Here?, done: (String, Boolean) -> Unit) = with(ui) {
        val catalog = runCatching { MathCatalog.load(context) }.getOrNull()
        val body = stack()
        var display = here?.display ?: false

        val preview = MathPreview(context, this)
        add(body, preview.apply { background = shape(Palette.neutral, 14) }, FILL, WRAP, bottom = 10)

        val source = EditText(context).apply {
            setText(here?.tex.orEmpty()); setSelection(text.length)
            textSize = 15f; setTextColor(Palette.ink); setHintTextColor(Palette.quiet)
            typeface = Typeface.MONOSPACE
            hint = context.getString(R.string.math_source_hint)
            background = shape(Palette.paper, 12, Palette.border); pad(this, 12, 10)
            isSingleLine = false; minLines = 2; maxLines = 4; gravity = Gravity.TOP or Gravity.START
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            contentDescription = context.getString(R.string.math_source)
        }
        add(body, source, FILL, WRAP, bottom = 8)
        val slot = Regex("""(?<!\\)\{\}""")
        var next: View? = null
        fun redraw() {
            preview.set(source.text.toString(), display)
            next?.visibility = if (slot.containsMatchIn(source.text)) View.VISIBLE else View.GONE
        }
        source.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: Editable?) = redraw()
        })

        fun put(tex: String, caret: Int = tex.length) {
            val start = minOf(source.selectionStart, source.selectionEnd).coerceAtLeast(0)
            val end = maxOf(source.selectionStart, source.selectionEnd).coerceAtLeast(start)
            val text = source.text
            val glue = if (tex.last().isLetter() && tex.startsWith("\\") && end < text.length && text[end].isLetter()) " " else ""
            text.replace(start, end, tex + glue)
            source.setSelection((start + caret).coerceAtMost(text.length))
            source.requestFocus()
        }

        val modes = row()
        val inline = button(context.getString(R.string.math_inline), style = "outline", size = 13) {}
        val block = button(context.getString(R.string.math_display), style = "outline", size = 13) {}
        fun showMode() {
            for ((b, on) in listOf(inline to !display, block to display)) {
                b.background = shape(if (on) Palette.active else Palette.paper, 18, if (on) Palette.chosen else Palette.border)
                b.setTextColor(if (on) Palette.accent else Palette.ink)
                b.contentDescription = b.text.toString() + if (on) context.getString(R.string.ui_selected) else ""
            }
            redraw()
        }
        inline.setOnClickListener { display = false; showMode() }
        block.setOnClickListener { display = true; showMode() }
        add(modes, inline, WRAP, 36, right = 6)
        add(modes, block, WRAP, 36)
        next = button(context.getString(R.string.math_next_slot), R.drawable.ic_chevron_right, style = "plain", size = 13) {
            val slots = slot.findAll(source.text).map { it.range.first + 1 }.toList()
            if (slots.isNotEmpty()) {
                source.setSelection(slots.firstOrNull { it > source.selectionEnd } ?: slots.first())
                source.requestFocus()
            }
        }.also { add(modes, it, WRAP, 36, left = 6) }
        add(modes, View(context), 0, 1, 1f)
        add(modes, button(context.getString(R.string.math_save), R.drawable.ic_bookmark, style = "plain", size = 13) {
            val tex = source.text.toString().trim()
            if (tex.isEmpty()) { source.error = context.getString(R.string.math_empty); return@button }
            name(context.getString(R.string.math_save_name), "") { formulas.save(it, tex); tabs?.refreshMine() }
        }, WRAP, 36)
        add(body, modes, FILL, WRAP, bottom = 10)

        val pages = MathTabs(this, catalog, formulas, ::put) { tex -> source.setText(tex); source.setSelection(tex.length) }
        tabs = pages
        add(body, pages.view, FILL, WRAP)
        showMode()

        val dialog = PenDialog.Builder(context)
            .setTitle(context.getString(if (here == null) R.string.math_title else R.string.math_title_edit))
            .setWidth(PenDialog.ROOMY).setView(ScrollView(context).apply { addView(body) })
            .setNegativeButton(context.getString(R.string.c_cancel), null)
            .setPositiveButton(context.getString(if (here == null) R.string.math_insert else R.string.math_replace), null)
            .setOnDismissListener { tabs = null }
            .create()
        @Suppress("DEPRECATION")
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or
            android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.show()
        dialog.getButton(PenDialog.BUTTON_POSITIVE).setOnClickListener {
            val tex = source.text.toString().trim()
            if (tex.isEmpty()) { source.error = context.getString(R.string.math_empty); return@setOnClickListener }
            formulas.used(tex)
            dialog.dismiss()
            done(tex, display)
        }
    }

    private var tabs: MathTabs? = null

    private fun name(title: String, initial: String, save: (String) -> Unit) {
        val input = EditText(context).apply { setText(initial); isSingleLine = true; setSelection(text.length) }
        val dialog = PenDialog.Builder(context).setTitle(title).setView(input)
            .setNegativeButton(context.getString(R.string.c_cancel), null).setPositiveButton(context.getString(R.string.c_save), null).create()
        dialog.show()
        dialog.getButton(PenDialog.BUTTON_POSITIVE).setOnClickListener {
            val value = input.text.toString().trim()
            if (value.isEmpty()) input.error = context.getString(R.string.math_save_name)
            else { save(value); dialog.dismiss() }
        }
    }

    private inner class MathTabs(
        private val ui: Ui, private val catalog: MathCatalog.Catalog?, private val formulas: MathFormulas,
        private val put: (String, Int) -> Unit, private val replaceAll: (String) -> Unit,
    ) {
        val view: LinearLayout = ui.stack()
        private val page = android.widget.FrameLayout(ui.context)
        private var mine: (() -> Unit)? = null
        private val ko = ui.context.resources.configuration.locales[0].language == "ko"

        init { with(ui) {
            val bar = row()
            val names = listOf(R.string.math_tab_symbols, R.string.math_tab_templates, R.string.math_tab_library, R.string.math_tab_mine)
            val heads = names.map { text(context.getString(it), 14, Palette.muted, bold = true).apply { gravity = Gravity.CENTER; pad(this, 14, 0) } }
            fun pick(i: Int) {
                heads.forEachIndexed { j, h ->
                    h.setTextColor(if (i == j) Palette.accent else Palette.muted)
                    h.background = if (i == j) underline() else null
                    h.contentDescription = h.text.toString() + if (i == j) context.getString(R.string.ui_selected) else ""
                }
                page.removeAllViews()
                mine = null
                page.addView(when (i) { 0 -> symbols(); 1 -> templates(); 2 -> library(); else -> mineView() },
                    ViewGroup.LayoutParams(FILL, FILL))
            }
            heads.forEachIndexed { i, h -> h.setOnClickListener { pick(i) }; add(bar, h, WRAP, 40) }
            add(view, bar, FILL, WRAP)
            add(view, View(context).apply { setBackgroundColor(Palette.border) }, FILL, 1, bottom = 8)
            add(view, page, FILL, 300)
            pick(0)
        } }

        fun refreshMine() { mine?.invoke() }

        private fun label(ko: String, en: String) = if (this.ko) ko else en

        private fun underline() = android.graphics.drawable.LayerDrawable(arrayOf(
            android.graphics.drawable.ColorDrawable(0),
            android.graphics.drawable.ColorDrawable(Palette.accent),
        )).apply { setLayerGravity(1, Gravity.BOTTOM); setLayerHeight(1, ui.dp(2)) }

        private fun empty(message: Int) = ui.text(ui.context.getString(message), 14, Palette.muted).apply {
            gravity = Gravity.CENTER; ui.pad(this, 16, 16)
        }

        private fun symbols(): View = with(ui) {
            val groups = catalog?.symbols.orEmpty()
            if (groups.isEmpty()) return empty(R.string.math_catalog_missing)
            val box = stack()
            val chips = row()
            val grid = GridLayout(context).apply { columnCount = 10 }
            val heads = mutableListOf<TextView>()
            fun show(g: MathCatalog.SymbolGroup) {
                heads.forEachIndexed { i, h ->
                    val on = groups[i] == g
                    h.background = shape(if (on) Palette.active else Palette.paper, 16, if (on) Palette.chosen else Palette.border)
                    h.setTextColor(if (on) Palette.accent else Palette.ink)
                }
                grid.removeAllViews()
                g.items.forEach { s ->
                    val key = text(s.glyph, 19, Palette.ink).apply {
                        gravity = Gravity.CENTER
                        background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(Palette.inkA(0x1A)),
                            shape(Palette.paper, 10), shape(Palette.ink, 10))
                        contentDescription = label(s.ko, s.en); tooltipText = label(s.ko, s.en) + "  " + s.tex
                        setOnClickListener { put(s.tex, s.tex.length) }
                    }
                    grid.addView(key, GridLayout.LayoutParams().apply { width = dp(52); height = dp(46) })
                }
            }
            groups.forEach { g ->
                val h = text(label(g.ko, g.en), 13).apply { gravity = Gravity.CENTER; pad(this, 12, 0); setOnClickListener { show(g) } }
                heads += h; add(chips, h, WRAP, 32, right = 6)
            }
            add(box, HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; addView(chips) }, FILL, WRAP, bottom = 8)
            add(box, ScrollView(context).apply { addView(grid) }, FILL, 0, 1f)
            show(groups.first())
            box
        }

        private fun templates(): View = with(ui) {
            val all = catalog?.templates.orEmpty()
            if (all.isEmpty()) return empty(R.string.math_catalog_missing)
            val grid = GridLayout(context).apply { columnCount = 4 }
            all.forEach { t ->
                val cell = stack().apply {
                    gravity = Gravity.CENTER
                    background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(Palette.inkA(0x1A)),
                        shape(Palette.paper, 12, Palette.borderSoft), shape(Palette.ink, 12))
                    contentDescription = label(t.ko, t.en)
                    setOnClickListener { put(t.tex, t.caret) }
                }
                add(cell, text(t.glyph, 17, Palette.ink).apply { gravity = Gravity.CENTER; isSingleLine = true }, FILL, 30)
                add(cell, text(label(t.ko, t.en), 11, Palette.muted).apply { gravity = Gravity.CENTER; isSingleLine = true
                    ellipsize = android.text.TextUtils.TruncateAt.END; pad(this, 4, 0) }, FILL, WRAP)
                grid.addView(cell, GridLayout.LayoutParams().apply { width = dp(128); height = dp(62); setMargins(dp(3), dp(3), dp(3), dp(3)) })
            }
            ScrollView(context).apply { addView(grid) }
        }

        private fun library(): View = with(ui) {
            val groups = catalog?.formulas.orEmpty()
            if (groups.isEmpty()) return empty(R.string.math_catalog_missing)
            val box = stack()
            val search = EditText(context).apply {
                hint = context.getString(R.string.math_search_hint); isSingleLine = true; textSize = 14f
                background = shape(Palette.neutral, 18); pad(this, 14, 0)
                setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0); compoundDrawablePadding = dp(8)
            }
            add(box, search, FILL, 40, bottom = 6)
            val rows = mutableListOf<Any>()
            val list = ListView(context).apply { divider = null; isVerticalScrollBarEnabled = true }
            val adapter = object : BaseAdapter() {
                override fun getCount() = rows.size
                override fun getItem(position: Int) = rows[position]
                override fun getItemId(position: Int) = position.toLong()
                override fun getViewTypeCount() = 2
                override fun getItemViewType(position: Int) = if (rows[position] is String) 0 else 1
                override fun isEnabled(position: Int) = rows[position] !is String
                override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                    val item = rows[position]
                    if (item is String) return (convertView as? TextView ?: text("", 12, Palette.muted, bold = true).apply { pad(this, 4, 10, 4, 4) })
                        .apply { text = item }
                    val f = item as MathCatalog.Formula
                    return formulaRow(convertView, label(f.ko, f.en), f.tex)
                }
            }
            list.adapter = adapter
            list.setOnItemClickListener { _, _, position, _ -> (rows[position] as? MathCatalog.Formula)?.let { put(it.tex, it.tex.length) } }
            val none = empty(R.string.math_no_match)
            list.emptyView = none
            fun fill(query: String) {
                rows.clear()
                if (query.isBlank()) groups.forEach { g -> rows.add(label(g.ko, g.en)); rows.addAll(g.items) }
                else rows.addAll(MathCatalog.search(catalog!!, query))
                adapter.notifyDataSetChanged()
            }
            search.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(s: Editable?) = fill(s?.toString().orEmpty())
            })
            fill("")
            val frame = android.widget.FrameLayout(context)
            frame.addView(list, ViewGroup.LayoutParams(FILL, FILL)); frame.addView(none, ViewGroup.LayoutParams(FILL, FILL))
            add(box, frame, FILL, 0, 1f)
            box
        }

        private fun mineView(): View = with(ui) {
            val list = ListView(context).apply { divider = null }
            val rows = mutableListOf<Any>()
            val adapter = object : BaseAdapter() {
                override fun getCount() = rows.size
                override fun getItem(position: Int) = rows[position]
                override fun getItemId(position: Int) = position.toLong()
                override fun getViewTypeCount() = 2
                override fun getItemViewType(position: Int) = if (rows[position] is Int) 0 else 1
                override fun isEnabled(position: Int) = rows[position] !is Int
                override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View = when (val item = rows[position]) {
                    is Int -> (convertView as? TextView ?: text("", 12, Palette.muted, bold = true).apply { pad(this, 4, 10, 4, 4) })
                        .apply { text = context.getString(item) }
                    is MathFormulas.Saved -> formulaRow(convertView, item.name, item.tex)
                    else -> formulaRow(convertView, null, item as String)
                }
            }
            list.adapter = adapter
            val none = empty(R.string.math_mine_empty)
            list.emptyView = none
            fun fill() {
                rows.clear()
                val saved = formulas.saved(); val recent = formulas.recent()
                if (saved.isNotEmpty()) { rows.add(R.string.math_saved); rows.addAll(saved) }
                if (recent.isNotEmpty()) { rows.add(R.string.math_recent); rows.addAll(recent) }
                adapter.notifyDataSetChanged()
            }
            mine = ::fill
            list.setOnItemClickListener { _, _, position, _ ->
                when (val item = rows[position]) { is MathFormulas.Saved -> replaceAll(item.tex); is String -> replaceAll(item) }
            }
            list.setOnItemLongClickListener { _, row, position, _ ->
                val item = rows[position] as? MathFormulas.Saved ?: return@setOnItemLongClickListener false
                menuCard(row, listOf(listOf(
                    MenuEntry(context.getString(R.string.math_rename), R.drawable.ic_pencil) { name(context.getString(R.string.math_rename), item.name) { formulas.rename(item.id, it); fill() } },
                    MenuEntry(context.getString(R.string.math_delete), R.drawable.ic_trash_2, danger = true) { formulas.remove(item.id); fill() },
                )))
                true
            }
            fill()
            android.widget.FrameLayout(context).apply {
                addView(list, ViewGroup.LayoutParams(FILL, FILL)); addView(none, ViewGroup.LayoutParams(FILL, FILL))
            }
        }

        private fun formulaRow(old: View?, name: String?, tex: String): View = with(ui) {
            val row = old as? LinearLayout ?: stack().apply {
                pad(this, 10, 8)
                background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(Palette.inkA(0x1A)), null,
                    shape(Palette.ink, 10))
                add(this, text("", 13, Palette.ink), FILL, WRAP, bottom = 4)
                add(this, MathPreview(context, ui, small = true), FILL, WRAP)
            }
            (row.getChildAt(0) as TextView).apply { text = name.orEmpty(); visibility = if (name.isNullOrEmpty()) View.GONE else View.VISIBLE }
            (row.getChildAt(1) as MathPreview).set(tex, false)
            row.contentDescription = listOfNotNull(name, tex).joinToString(", ")
            row
        }
    }
}

internal class MathPreview(context: Context, private val ui: Ui, private val small: Boolean = false) : View(context) {
    private var built: MathSpans.Built? = null
    private var message: String? = null
    private var note: android.text.StaticLayout? = null
    private val size get() = ui.dp(if (small) 15 else 28).toFloat()
    private val pad get() = ui.dp(if (small) 2 else 14)
    private val paint = android.text.TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { textSize = ui.dp(13).toFloat() }

    fun set(tex: String, display: Boolean) {
        val clean = tex.trim()
        built = if (clean.isEmpty()) null else MathSpans.build(MathCatalog.showSlots(clean), size, Palette.ink, display)
        message = when {
            built != null -> null
            clean.isEmpty() -> if (small) null else context.getString(R.string.math_empty)
            else -> context.getString(R.string.math_unreadable)
        }
        paint.color = if (clean.isEmpty()) Palette.quiet else Palette.danger
        note = null
        contentDescription = clean.ifEmpty { message.orEmpty() }
        requestLayout(); invalidate()
    }

    private fun scaleFor(w: Int, b: MathSpans.Built) = minOf(1f, (w - 2f * pad).coerceAtLeast(1f) / b.width.coerceAtLeast(1f))

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val b = built
        val text = message
        if (text != null && note?.width != (w - 2 * pad).coerceAtLeast(1))
            note = android.text.StaticLayout.Builder.obtain(text, 0, text.length, paint, (w - 2 * pad).coerceAtLeast(1))
                .setAlignment(if (small) android.text.Layout.Alignment.ALIGN_NORMAL else android.text.Layout.Alignment.ALIGN_CENTER).build()
        val content = when {
            b != null -> (b.ascent + b.descent) * scaleFor(w, b)
            text != null -> note!!.height.toFloat()
            else -> 0f
        }
        setMeasuredDimension(w, (content + 2 * pad).toInt().coerceAtLeast(if (small) 0 else ui.dp(72)))
    }

    override fun onDraw(canvas: Canvas) {
        val b = built
        if (b != null) {
            val s = scaleFor(width, b)
            val w = b.width * s; val h = (b.ascent + b.descent) * s
            MathSpans.draw(canvas, b, if (small) pad.toFloat() else (width - w) / 2f, (height - h) / 2f, s)
            return
        }
        val n = note ?: return
        canvas.save()
        canvas.translate(pad.toFloat(), (height - n.height) / 2f)
        n.draw(canvas)
        canvas.restore()
    }
}

internal class CalculatorPanel(private val ui: Ui) {
    private val context: Context get() = ui.context
    private val prefs get() = context.getSharedPreferences("penbrim_math", Context.MODE_PRIVATE)

    companion object {
        private val history = ArrayDeque<Pair<String, String>>()
        private var ans: Double? = null

        fun spelled(sum: String, ans: Double?): String {
            if (ans == null) return sum
            val number = Calculator.format(ans)
            return sum.replace(Regex("(?i)ans"), Regex.escapeReplacement(if (ans < 0) "($number)" else number))
        }
    }

    fun show(insert: (String) -> Unit) = with(ui) {
        var degrees = prefs.getBoolean("degrees", true)
        val body = row().apply { gravity = Gravity.TOP }
        val left = stack()
        val expression = EditText(context).apply {
            textSize = 22f; setTextColor(Palette.ink); isSingleLine = true; gravity = Gravity.END or Gravity.CENTER_VERTICAL
            background = shape(Palette.neutral, 12); pad(this, 14, 6)
            showSoftInputOnFocus = false
            contentDescription = context.getString(R.string.calc_expression)
        }
        val answer = text("", 16, Palette.muted).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL; pad(this, 14, 0) }
        add(left, expression, FILL, 56, bottom = 4)
        add(left, answer, FILL, 30, bottom = 8)

        fun result(): Calculator.Result = Calculator.evaluate(expression.text.toString(), degrees, ans)
        fun message(e: Calculator.Error) = context.getString(when (e) {
            Calculator.Error.EMPTY -> R.string.calc_empty
            Calculator.Error.SYNTAX -> R.string.calc_syntax
            Calculator.Error.DOMAIN -> R.string.calc_domain
            Calculator.Error.OVERFLOW -> R.string.calc_overflow
            Calculator.Error.DIVIDE_BY_ZERO -> R.string.calc_divide
        })
        fun live() {
            val r = result()
            answer.text = r.value?.let { "= " + Calculator.format(it) } ?: ""
            answer.setTextColor(Palette.muted)
        }
        expression.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: Editable?) = live()
        })
        var settled = false
        val continuing = setOf('+', '−', '-', '×', '*', '÷', '/', '^', '²', '!', '%', 'E')
        var busy = false
        fun type(t: String) {
            busy = true
            try {
                if (settled) {
                    settled = false
                    expression.setText(if (t.firstOrNull() in continuing) "Ans" else "")
                    expression.setSelection(expression.length())
                }
                val start = minOf(expression.selectionStart, expression.selectionEnd).coerceAtLeast(0)
                val end = maxOf(expression.selectionStart, expression.selectionEnd).coerceAtLeast(start)
                expression.text.replace(start, end, t)
                expression.setSelection(start + t.length)
            } finally { busy = false }
        }
        expression.filters = arrayOf(android.text.InputFilter { source, start, end, _, _, _ ->
            if (!settled || busy || start >= end) null
            else { val piece = source.subSequence(start, end).toString(); expression.post { type(piece) }; "" }
        })

        val historyList = stack()
        fun showHistory() {
            historyList.removeAllViews()
            if (history.isEmpty()) add(historyList, text(context.getString(R.string.calc_history_empty), 13, Palette.quiet).apply {
                pad(this, 4, 6); lineBreakWordStyle = android.graphics.text.LineBreakConfig.LINE_BREAK_WORD_STYLE_PHRASE
            }, FILL, WRAP)
            history.forEach { (expr, value) ->
                val line = stack().apply {
                    pad(this, 8, 6)
                    background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(Palette.inkA(0x1A)), null, shape(Palette.ink, 8))
                    contentDescription = "$expr = $value"
                    setOnClickListener { type(value) }
                }
                add(line, text(expr, 12, Palette.muted).apply { isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.START }, FILL, WRAP)
                add(line, text("= $value", 15, Palette.ink, bold = true).apply { isSingleLine = true }, FILL, WRAP)
                add(historyList, line, FILL, WRAP)
            }
        }
        var last: Pair<String, String>? = null
        fun equals() {
            val r = result()
            val value = r.value
            if (value == null) { answer.text = r.error?.let(::message).orEmpty(); answer.setTextColor(Palette.danger); return }
            val shown = Calculator.format(value)
            last = spelled(expression.text.toString().trim(), ans) to shown
            ans = value
            history.addFirst(expression.text.toString().trim() to shown)
            while (history.size > 30) history.removeLast()
            showHistory()
            answer.text = "= $shown"; answer.setTextColor(Palette.accent)
            settled = true
        }
        expression.setOnEditorActionListener { _, _, event ->
            if (event == null || event.action == android.view.KeyEvent.ACTION_DOWN) equals()
            true
        }

        val angle = button("", style = "outline", size = 13) {}
        fun showAngle() {
            angle.text = context.getString(if (degrees) R.string.calc_deg else R.string.calc_rad)
            angle.contentDescription = context.getString(R.string.calc_angle, angle.text)
            live()
        }
        angle.setOnClickListener { degrees = !degrees; prefs.edit().putBoolean("degrees", degrees).apply(); showAngle() }
        showAngle()

        val keys = listOf(
            listOf("sin" to "sin(", "cos" to "cos(", "tan" to "tan(", "ln" to "ln(", "log" to "log(", "√" to "√"),
            listOf("sin⁻¹" to "asin(", "cos⁻¹" to "acos(", "tan⁻¹" to "atan(", "x²" to "²", "xʸ" to "^", "n!" to "!"),
            listOf("(" to "(", ")" to ")", "π" to "π", "e" to "e", "nCr" to "nCr(", "," to ","),
            listOf("7" to "7", "8" to "8", "9" to "9", "÷" to "÷", "⌫" to null, "AC" to null),
            listOf("4" to "4", "5" to "5", "6" to "6", "×" to "×", "%" to "%", "Ans" to "Ans"),
            listOf("1" to "1", "2" to "2", "3" to "3", "−" to "−", "EXP" to "E", "abs" to "abs("),
            listOf("0" to "0", "." to ".", "DEG" to null, "+" to "+", "=" to null),
        )
        val pad = stack()
        keys.forEach { line ->
            val r = row()
            line.forEach { (face, typed) ->
                val digit = face.length == 1 && (face[0].isDigit() || face == ".")
                val v: View = when (face) {
                    "DEG" -> angle
                    else -> button(face, style = if (face == "=") "primary" else "outline", size = if (digit) 17 else 14) {
                        when (face) {
                            "⌫" -> {
                                settled = false
                                val s = expression.selectionStart.coerceAtLeast(0); val e = expression.selectionEnd.coerceAtLeast(s)
                                if (e > s) expression.text.delete(s, e) else if (s > 0) expression.text.delete(s - 1, s)
                            }
                            "AC" -> { settled = false; expression.setText(""); answer.text = "" }
                            "=" -> equals()
                            else -> type(typed!!)
                        }
                    }.apply {
                        if (digit) background = shape(Palette.neutral, 12)
                        contentDescription = when (face) { "⌫" -> context.getString(R.string.calc_backspace); "AC" -> context.getString(R.string.calc_clear); else -> face }
                    }
                }
                add(r, v, 0, 46, if (face == "=") 2f else 1f, right = 4)
            }
            add(pad, r, FILL, WRAP, bottom = 4)
        }
        add(left, pad, FILL, WRAP)
        add(body, left, 0, WRAP, 1f)

        val side = stack()
        add(side, text(context.getString(R.string.calc_history), 12, Palette.muted, bold = true).apply { pad(this, 8, 4) }, FILL, WRAP)
        add(side, ScrollView(context).apply { addView(historyList) }, FILL, 330)
        add(body, side, 168, WRAP, left = 12)
        showHistory()

        val dialog = PenDialog.Builder(context).setTitle(context.getString(R.string.calc_title)).setWidth(PenDialog.ROOMY).setView(body)
            .setNegativeButton(context.getString(R.string.c_close), null)
            .setNeutralButton(context.getString(R.string.calc_insert_both), null)
            .setPositiveButton(context.getString(R.string.calc_insert), null)
            .create()
        @Suppress("DEPRECATION")
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        dialog.show()
        expression.requestFocus()
        fun put(withSum: Boolean) {
            val (sum, shown) = last?.takeIf { settled } ?: run {
                val r = result()
                val value = r.value
                if (value == null) { answer.text = r.error?.let(::message).orEmpty(); answer.setTextColor(Palette.danger); return }
                spelled(expression.text.toString().trim(), ans) to Calculator.format(value)
            }
            dialog.dismiss()
            insert(if (withSum) "$sum = $shown" else shown)
        }
        dialog.getButton(PenDialog.BUTTON_POSITIVE).setOnClickListener { put(false) }
        dialog.getButton(PenDialog.BUTTON_NEUTRAL)?.setOnClickListener { put(true) }
    }
}
