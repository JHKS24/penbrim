package kr.penlens.render

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.ReplacementSpan
import android.util.LruCache
import kr.penlens.domain.ListKind
import kr.penlens.domain.MathText
import kr.penlens.domain.RichText
import ru.noties.jlatexmath.JLatexMathDrawable
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal object MathSpans {
    const val SCALE = 1.1f
    private const val FINE = 8f

    class Built(val drawable: JLatexMathDrawable, val width: Float, val ascent: Float, val descent: Float)
    private data class Key(val tex: String, val size: Int, val color: Int, val display: Boolean)
    private val cache = LruCache<Key, Any>(384)
    private val failed = Any()
    private val lock = Any()

    fun build(tex: String, textSize: Float, color: Int, display: Boolean): Built? {
        val px = textSize * SCALE * FINE
        val key = Key(tex, (px * 4).roundToInt(), color, display)
        cache.get(key)?.let { return it as? Built }
        val built = try {
            synchronized(lock) {
                val d = JLatexMathDrawable.builder(if (display) tex else "\\textstyle $tex").textSize(px).color(color).build()
                val icon = d.icon()
                val depth = icon.iconDepth.toFloat()
                Built(d, icon.iconWidth / FINE, (icon.iconHeight - depth) / FINE, depth / FINE)
            }
        } catch (_: Throwable) { null }
        cache.put(key, built ?: failed)
        return built
    }

    fun draw(canvas: Canvas, b: Built, left: Float, top: Float, scale: Float = 1f) {
        val save = canvas.save()
        try {
            canvas.translate(left, top)
            canvas.scale(scale / FINE, scale / FINE)
            synchronized(b.drawable) { b.drawable.draw(canvas) }
        } finally { canvas.restoreToCount(save) }
    }

    fun mayHave(value: String) = value.indexOf('$') >= 0 || value.indexOf('|') >= 0 || value.indexOf("\\(") >= 0 ||
        value.indexOf("\\[") >= 0

    fun decorate(value: String, base: CharSequence, rich: RichText, width: Int, ink: Int): CharSequence {
        if (!mayHave(value)) return base
        val parsed = MathText.parse(value)
        if (parsed.math.isEmpty() && parsed.tables.isEmpty() && value.indexOf("\\$") < 0) return base
        val out = base as? SpannableStringBuilder ?: SpannableStringBuilder(base)
        val breaks = ArrayList<Int>()
        value.forEachIndexed { i, c -> if (c == '\n') breaks += i }
        fun lineOf(at: Int): Int { var lo = 0; var hi = breaks.size; while (lo < hi) { val m = (lo + hi) / 2; if (breaks[m] < at) lo = m + 1 else hi = m }; return lo }
        fun lineStart(line: Int) = if (line == 0) 0 else breaks[line - 1] + 1
        fun lineEnd(line: Int) = if (line < breaks.size) breaks[line] else value.length
        fun lineStop(line: Int) = if (line < breaks.size) breaks[line] + 1 else value.length
        fun room(line: Int): Float {
            val p = rich.paragraph(line)
            val margin = (p.indent * TextUnits.INDENT + if (p.list != ListKind.NONE) TextUnits.MARK else 0f).toInt()
            return (width - margin).coerceAtLeast(8).toFloat()
        }
        fun set(span: Any, start: Int, end: Int) { if (end > start) out.setSpan(span, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }

        for (m in parsed.math) {
            val tex = value.substring(m.texStart, m.texEnd).trim()
            if (tex.isEmpty()) continue
            val display = m.kind == MathText.Kind.DISPLAY
            if (build(tex, TextUnits.BASE, ink, display) == null) continue
            val first = lineOf(m.start); val last = lineOf(maxOf(m.start, m.end - 1))
            val alone = value.substring(lineStart(first), m.start).isBlank() && value.substring(m.end, lineEnd(last)).isBlank()
            if (display && alone) {
                set(BlockSpan(tex, room(first)), lineStart(first), lineStop(first))
                for (l in first + 1..last) set(Collapse(), lineStart(l), lineStop(l))
            } else {
                set(InlineSpan(tex, display, room(first)), m.start, if (first == last) m.end else lineEnd(first))
                for (l in first + 1 until last) set(Collapse(), lineStart(l), lineStop(l))
                if (last > first) set(Hidden(), lineStart(last), m.end)
            }
        }
        for (t in parsed.tables) {
            if (t.rows.size < 2 || t.align.isEmpty()) continue
            val table = Table(value, t, room(lineOf(t.start)))
            t.rows.forEachIndexed { i, row ->
                val line = lineOf(row.start)
                if (i == 1) set(Collapse(), lineStart(line), lineStop(line))
                else set(RowSpan(table, i), lineStart(line), lineStop(line))
            }
        }
        for (i in 1 until value.length) {
            if (value[i] != '$' || value[i - 1] != '\\') continue
            var k = i - 1
            while (k > 0 && value[k - 1] == '\\') k--
            if ((i - k) % 2 == 1 && out.getSpans(i - 1, i, ReplacementSpan::class.java).isEmpty()) set(Hidden(), i - 1, i)
        }
        return out
    }

    private class InlineSpan(val tex: String, val display: Boolean, val room: Float) : ReplacementSpan() {
        override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
            val b = build(tex, paint.textSize, paint.color, display)
                ?: return paint.measureText(text ?: "", start, end).roundToInt()
            val s = min(1f, room / b.width)
            if (fm != null) {
                paint.getFontMetricsInt(fm)
                val gap = paint.textSize * .08f
                val up = ceil(b.ascent * s + gap).toInt(); val down = ceil(b.descent * s + gap).toInt()
                if (-up < fm.ascent) fm.ascent = -up
                if (-up < fm.top) fm.top = -up
                if (down > fm.descent) fm.descent = down
                if (down > fm.bottom) fm.bottom = down
            }
            return ceil(b.width * s).toInt()
        }

        override fun draw(canvas: Canvas, text: CharSequence?, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
            val b = build(tex, paint.textSize, paint.color, display)
            if (b == null) { if (text != null) canvas.drawText(text, start, end, x, y.toFloat(), paint); return }
            val s = min(1f, room / b.width)
            draw(canvas, b, x, y - b.ascent * s, s)
        }
    }

    private class BlockSpan(val tex: String, val room: Float) : ReplacementSpan() {
        override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
            val b = build(tex, paint.textSize, paint.color, true) ?: return paint.measureText(text ?: "", start, end).roundToInt()
            val s = min(1f, room / b.width)
            if (fm != null) {
                val gap = paint.textSize * .3f
                fm.ascent = -ceil(b.ascent * s + gap).toInt(); fm.top = fm.ascent
                fm.descent = ceil(b.descent * s + gap).toInt(); fm.bottom = fm.descent
            }
            return room.toInt()
        }

        override fun draw(canvas: Canvas, text: CharSequence?, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
            val b = build(tex, paint.textSize, paint.color, true)
            if (b == null) { if (text != null) canvas.drawText(text, start, end, x, y.toFloat(), paint); return }
            val s = min(1f, room / b.width)
            draw(canvas, b, x + (room - b.width * s) / 2f, y - b.ascent * s, s)
        }
    }

    private class Collapse : ReplacementSpan() {
        override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
            if (fm != null) { fm.ascent = 0; fm.descent = 0; fm.top = 0; fm.bottom = 0; fm.leading = 0 }
            return 0
        }
        override fun draw(canvas: Canvas, text: CharSequence?, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) = Unit
    }

    private class Hidden : ReplacementSpan() {
        override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
            if (fm != null) paint.getFontMetricsInt(fm)
            return 0
        }
        override fun draw(canvas: Canvas, text: CharSequence?, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) = Unit
    }

    private class Table(val value: String, val t: MathText.Table, val room: Float) {
        private var size = -1f
        private var color = 0
        lateinit var x: FloatArray
        lateinit var cells: Array<Array<StaticLayout?>>
        lateinit var heights: FloatArray
        var padX = 0f; var padY = 0f

        fun prepare(paint: Paint) {
            if (paint.textSize == size && paint.color == color) return
            size = paint.textSize; color = paint.color
            padX = size * .45f; padY = size * .28f
            val cols = t.align.size
            val plain = TextPaint(paint).apply { typeface = TextFace.base; isUnderlineText = false; isStrikeThruText = false; bgColor = 0 }
            val bold = TextPaint(plain).apply { typeface = TextFace.face(Typeface.BOLD) }
            fun paintOf(row: Int) = if (row == 0) bold else plain
            val need = FloatArray(cols)
            for ((r, row) in t.rows.withIndex()) {
                if (r == 1) continue
                for (c in 0 until cols) {
                    val content = cell(row.cells.getOrNull(c), Float.MAX_VALUE)
                    need[c] = max(need[c], Layout.getDesiredWidth(content, paintOf(r)) + 2 * padX)
                }
            }
            val widths = need.copyOf()
            for (c in 0 until cols) widths[c] = max(widths[c], size * 1.6f)
            if (widths.sum() > room) {
                var left = room
                val open = (0 until cols).toMutableList()
                while (open.isNotEmpty()) {
                    val share = left / open.size
                    val small = open.filter { widths[it] <= share }
                    if (small.isEmpty()) { open.forEach { widths[it] = share }; break }
                    small.forEach { left -= widths[it]; open.remove(it) }
                }
            }
            x = FloatArray(cols + 1)
            for (c in 0 until cols) x[c + 1] = x[c] + widths[c]
            cells = Array(t.rows.size) { r ->
                Array(cols) { c ->
                    if (r == 1) null else {
                        val inner = (widths[c] - 2 * padX).toInt().coerceAtLeast(1)
                        val content = cell(t.rows[r].cells.getOrNull(c), inner.toFloat())
                        StaticLayout.Builder.obtain(content, 0, content.length, paintOf(r), inner)
                            .setAlignment(when (t.align[c]) {
                                MathText.Align.CENTER -> Layout.Alignment.ALIGN_CENTER
                                MathText.Align.RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
                                else -> Layout.Alignment.ALIGN_NORMAL
                            })
                            .setIncludePad(false).setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
                            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE).build()
                    }
                }
            }
            heights = FloatArray(t.rows.size) { r ->
                if (r == 1) 0f else ceil(max(cells[r].maxOf { it?.height ?: 0 }.toFloat(), size * 1.2f) + 2 * padY)
            }
        }

        private fun cell(cell: MathText.Cell?, room: Float): CharSequence {
            if (cell == null || cell.end <= cell.start) return ""
            val out = SpannableStringBuilder()
            var at = cell.start
            fun plain(to: Int) { out.append(value.substring(at, to).replace("\\|", "|")) }
            for (m in MathText.inlineMath(value, cell.start, cell.end)) {
                if (m.start < at) continue
                plain(m.start)
                val tex = value.substring(m.texStart, m.texEnd).trim()
                val s = out.length
                out.append(value, m.start, m.end)
                if (tex.isNotEmpty()) out.setSpan(InlineSpan(tex, false, room), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                at = m.end
            }
            plain(cell.end)
            return out
        }

        val last: Int get() = t.rows.size - 1
    }

    private class RowSpan(val table: Table, val row: Int) : ReplacementSpan() {
        override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
            table.prepare(paint)
            if (fm != null) {
                fm.ascent = -table.heights[row].toInt(); fm.top = fm.ascent
                fm.descent = 0; fm.bottom = 0
            }
            return ceil(table.x.last()).toInt()
        }

        override fun draw(canvas: Canvas, text: CharSequence?, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
            table.prepare(paint)
            val h = table.heights[row]
            val rowTop = y - h
            val right = x + table.x.last()
            val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = (paint.color and 0xFFFFFF) or (0x24 shl 24)
            }
            if (row == 0) canvas.drawRect(x, rowTop, right, y.toFloat(), line)
            line.color = (paint.color and 0xFFFFFF) or (0x70 shl 24)
            val w = max(.8f, paint.textSize * .04f)
            canvas.drawRect(x, rowTop, right, rowTop + w, line)
            if (row == 0 || row == table.last) canvas.drawRect(x, y - w, right, y.toFloat(), line)
            for (edge in table.x) canvas.drawRect(x + edge - w / 2, rowTop, x + edge + w / 2, y.toFloat(), line)
            for ((c, cell) in table.cells[row].withIndex()) {
                cell ?: continue
                val save = canvas.save()
                canvas.translate(x + table.x[c] + table.padX, rowTop + table.padY)
                cell.draw(canvas)
                canvas.restoreToCount(save)
            }
        }
    }
}
