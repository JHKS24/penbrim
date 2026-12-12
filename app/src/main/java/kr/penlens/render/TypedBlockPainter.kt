package kr.penlens.render

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.util.LruCache
import kr.penlens.domain.ListKind
import kr.penlens.domain.Region
import kr.penlens.domain.RichText
import kr.penlens.domain.TypedBlock
import kotlin.math.roundToInt

internal class TypedBlockPainter {
    private data class Key(val id: String, val text: String, val rich: RichText, val width: Int, val dark: Boolean, val face: Int)
    private val layouts = LruCache<Key, StaticLayout>(48)
    private val overflow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = INK
        textSize = TextUnits.BASE
        textAlign = Paint.Align.RIGHT
    }
    private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    fun draw(canvas: Canvas, pageRect: RectF, blocks: List<TypedBlock>, dark: Boolean = false) {
        if (blocks.isEmpty()) return
        val geometry = geometry(pageRect.width(), pageRect.height()) ?: return
        val checkpoint = canvas.save()
        try {
            canvas.clipRect(pageRect)
            canvas.translate(pageRect.left, pageRect.top)
            canvas.scale(pageRect.width() / LOGICAL_W, pageRect.height() / geometry)
            for (block in blocks) {
                val box = box(block.bounds, geometry) ?: continue
                val width = (box.width() - 2 * PAD).toInt()
                if (width < 8 || box.height() <= PAD) continue
                val key = Key(block.id, block.text, block.rich, width, dark, TextFace.generation)
                val layout = layouts.get(key) ?: layout(block.text, block.rich, width, dark).also { layouts.put(key, it) }
                val item = canvas.save()
                try {
                    canvas.clipRect(box)
                    canvas.translate(box.left + PAD, box.top + PAD)
                    layout.draw(canvas)
                    trailingMark(canvas, layout, block.text, block.rich, markPaint, 1f,
                        NoteColors.shown(INK, dark), NoteColors.shown(ACCENT, dark))
                    val slack = if (MathSpans.mayHave(block.text)) PAD else 1f
                    if (layout.height > box.height() - 2 * PAD + slack) {
                        overflow.color = NoteColors.shown(INK, dark)
                        canvas.drawText("…", box.width() - 2 * PAD, box.height() - PAD, overflow)
                    }
                } finally { canvas.restoreToCount(item) }
            }
        } finally { canvas.restoreToCount(checkpoint) }
    }

    companion object {
        const val LOGICAL_W = 1000f
        const val PAD = 8f
        val INK = Color.BLACK
        val ACCENT = Color.rgb(0x36, 0x4D, 0x9B)

        fun fits(pageWidth: Float, pageHeight: Float, bounds: Region, text: String, rich: RichText = RichText.PLAIN): Boolean {
            if (!TypedBlock.validText(text)) return false
            val height = geometry(pageWidth, pageHeight) ?: return false
            val rect = box(bounds, height) ?: return false
            val width = (rect.width() - 2 * PAD).toInt()
            return width >= 8 && layout(text, rich, width).height <= rect.height() - 2 * PAD
        }

        fun height(text: String, rich: RichText, boxWidth: Float): Float {
            val width = (boxWidth - 2 * PAD).toInt().coerceAtLeast(8)
            return layout(text, rich, width).height + 2 * PAD
        }

        fun logicalHeight(aspect: Float): Float? = if (!aspect.isFinite() || aspect <= 0f) null else geometry(LOGICAL_W, LOGICAL_W / aspect)

        fun boxes(aspect: Float, block: TypedBlock, range: IntRange): List<Region> {
            if (!aspect.isFinite() || aspect <= 0f) return emptyList()
            val height = geometry(LOGICAL_W, LOGICAL_W / aspect) ?: return emptyList()
            val rect = box(block.bounds, height) ?: return emptyList()
            val width = (rect.width() - 2 * PAD).toInt()
            if (width < 8 || block.text.isEmpty()) return emptyList()
            val layout = layout(block.text, block.rich, width)
            val start = range.first.coerceIn(0, block.text.length)
            val end = (range.last + 1).coerceIn(start, block.text.length)
            if (end <= start) return emptyList()
            val out = ArrayList<Region>()
            for (line in layout.getLineForOffset(start)..layout.getLineForOffset(end - 1)) {
                val from = maxOf(start, layout.getLineStart(line))
                val to = minOf(end, layout.getLineEnd(line))
                if (to <= from) continue
                val x0 = layout.getPrimaryHorizontal(from)
                val x1 = if (to >= layout.getLineEnd(line)) layout.getLineMax(line) else layout.getPrimaryHorizontal(to)
                val top = rect.top + PAD + layout.getLineTop(line)
                val bottom = rect.top + PAD + layout.getLineBottom(line)
                if (bottom > rect.bottom + 1f) break
                val left = rect.left + PAD + minOf(x0, x1)
                val right = minOf(rect.left + PAD + maxOf(x0, x1), rect.right)
                if (right > left) out += Region(left / LOGICAL_W, top / height, right / LOGICAL_W, bottom / height)
            }
            return out
        }

        fun trailingMark(canvas: Canvas, layout: Layout, text: CharSequence, rich: RichText, paint: Paint, unit: Float,
                         markColor: Int = INK, accent: Int = ACCENT) {
            if (text.isNotEmpty() && text[text.length - 1] != '\n') return
            val count = RichText.paragraphCount(text)
            val para = rich.paragraph(count - 1)
            if (para.list == ListKind.NONE) return
            val line = layout.lineCount - 1
            val number = RichText.numbers(List(count) { rich.paragraph(it) }).getOrElse(count - 1) { 0 }
            val x0 = when (para.align) {
                kr.penlens.domain.TextAlign.LEFT -> para.indent * TextUnits.INDENT * unit
                else -> layout.getPrimaryHorizontal(text.length) - TextUnits.MARK * unit
            }
            val size = (text as? Spanned)?.getSpans(maxOf(0, text.length - 1), text.length, RichSpan::class.java)
                ?.lastOrNull()?.style?.size ?: rich.styleAt(text.length - 1).size
            ParaSpan.drawMark(canvas, paint, para, number, x0, 1, layout.getLineBaseline(line).toFloat(),
                TextUnits.fontSize(size) * unit, markColor, accent, unit)
        }

        fun paint(unit: Float) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = INK
            typeface = TextFace.base
            textSize = TextUnits.BASE * unit
        }

        private fun geometry(width: Float, height: Float): Float? {
            if (!width.isFinite() || !height.isFinite() || width <= 0f || height <= 0f) return null
            val scaled = height / width * LOGICAL_W
            return scaled.takeIf { it in 1f..200_000f }?.roundToInt()?.toFloat()
        }

        private fun box(bounds: Region, height: Float): RectF? =
            if (!TypedBlock.validBounds(bounds)) null else RectF(bounds.left * LOGICAL_W, bounds.top * height,
                bounds.right * LOGICAL_W, bounds.bottom * height)

        private fun layout(value: String, rich: RichText, width: Int, dark: Boolean = false): StaticLayout {
            val ink = NoteColors.shown(INK, dark)
            val spans: CharSequence = if (rich.isPlain) value else RichSpans.builder(value, rich, ink, NoteColors.shown(ACCENT, dark), dark)
            val text = MathSpans.decorate(value, spans, rich, width, ink)
            return StaticLayout.Builder.obtain(text, 0, text.length, paint(1f).apply { color = ink }, width)
                .setIncludePad(false).setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                .setUseLineSpacingFromFallbacks(false)
                .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR).build()
        }
    }
}
