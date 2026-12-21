package kr.penlens.render

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.style.AlignmentSpan
import android.text.style.LeadingMarginSpan
import android.text.style.MetricAffectingSpan
import kr.penlens.domain.ListKind
import kr.penlens.domain.Paragraph
import kr.penlens.domain.RichText
import kr.penlens.domain.StyleRun
import kr.penlens.domain.TextAlign
import kr.penlens.domain.TextStyle

internal class TextScale(@JvmField var unit: Float, @JvmField var dark: Boolean = false) {
    companion object { val PAGE = TextScale(1f); val PAGE_DARK = TextScale(1f, true) }
}

internal class RichSpan(val style: TextStyle, private val scale: TextScale) : MetricAffectingSpan() {
    override fun updateMeasureState(p: TextPaint) = measure(p)

    override fun updateDrawState(p: TextPaint) {
        measure(p)
        style.color?.let { p.color = NoteColors.shown(it, scale.dark) }
        p.bgColor = style.background?.let { NoteColors.shown(it, scale.dark) } ?: 0
        p.isUnderlineText = style.underline
        p.isStrikeThruText = style.strike
    }

    private fun measure(p: TextPaint) {
        p.textSize = TextUnits.fontSize(style.size) * scale.unit
        val flags = (if (style.bold) Typeface.BOLD else 0) or (if (style.italic) Typeface.ITALIC else 0)
        p.typeface = TextFace.face(flags)
    }
}

internal object TextUnits {
    const val BASE = 21f
    const val INDENT = 40f
    const val MARK = 34f
    fun fontSize(size: Float) = BASE * size / TextStyle.DEFAULT_SIZE
}

internal class ParaSpan(val para: Paragraph, private val number: Int, private val scale: TextScale,
                        private val markColor: Int, private val accent: Int) : LeadingMarginSpan, AlignmentSpan {
    override fun getAlignment(): Layout.Alignment = when (para.align) {
        TextAlign.LEFT -> Layout.Alignment.ALIGN_NORMAL
        TextAlign.CENTER -> Layout.Alignment.ALIGN_CENTER
        TextAlign.RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
    }

    override fun getLeadingMargin(first: Boolean): Int =
        ((para.indent * TextUnits.INDENT + if (para.list != ListKind.NONE) TextUnits.MARK else 0f) * scale.unit).toInt()

    override fun drawLeadingMargin(c: Canvas, p: Paint, x: Int, dir: Int, top: Int, baseline: Int, bottom: Int,
                                   text: CharSequence, start: Int, end: Int, first: Boolean, layout: Layout?) {
        if (para.list == ListKind.NONE || text !is Spanned) return
        if (text.getSpanStart(this) != start) return
        val size = text.getSpans(start, minOf(start + 1, text.length), RichSpan::class.java).firstOrNull()?.style?.size
            ?: TextStyle.DEFAULT_SIZE
        val unit = scale.unit
        val x0 = x + dir * para.indent * TextUnits.INDENT * unit
        drawMark(c, p, para, number, x0, dir, baseline.toFloat(), TextUnits.fontSize(size) * unit, markColor, accent, unit)
    }

    companion object {

        fun drawMark(c: Canvas, p: Paint, para: Paragraph, number: Int, x0: Float, dir: Int, baseline: Float,
                     font: Float, color: Int, accent: Int, unit: Float) {
            val keep = Paint(p)
            val w = TextUnits.MARK * unit
            val cx = x0 + dir * w * .42f
            p.isAntiAlias = true
            when (para.list) {
                ListKind.BULLET -> {
                    p.style = Paint.Style.FILL; p.color = color
                    c.drawCircle(cx, baseline - font * .34f, font * .14f, p)
                }
                ListKind.NUMBER -> {
                    p.style = Paint.Style.FILL; p.color = color; p.textSize = font; p.typeface = TextFace.base
                    p.textAlign = Paint.Align.CENTER
                    c.drawText("$number.", cx, baseline, p)
                }
                ListKind.CHECK -> {
                    val s = font * .72f
                    val box = RectF(cx - s / 2, baseline - font * .34f - s / 2, cx + s / 2, baseline - font * .34f + s / 2)
                    val r = s * .2f
                    if (para.checked) {
                        p.style = Paint.Style.FILL; p.color = accent
                        c.drawRoundRect(box, r, r, p)
                        p.style = Paint.Style.STROKE; p.color = 0xFFFFFFFF.toInt(); p.strokeWidth = s * .13f
                        p.strokeCap = Paint.Cap.ROUND; p.strokeJoin = Paint.Join.ROUND
                        val tick = Path()
                        tick.moveTo(box.left + s * .24f, box.centerY() + s * .02f)
                        tick.lineTo(box.left + s * .43f, box.bottom - s * .27f)
                        tick.lineTo(box.right - s * .22f, box.top + s * .28f)
                        c.drawPath(tick, p)
                    } else {
                        p.style = Paint.Style.STROKE; p.color = color; p.strokeWidth = s * .1f
                        c.drawRoundRect(box, r, r, p)
                    }
                }
                ListKind.NONE -> {}
            }
            p.set(keep)
        }
    }
}

internal object RichSpans {
    fun apply(text: Spannable, rich: RichText, scale: TextScale, markColor: Int, accent: Int, fill: Boolean) {
        text.getSpans(0, text.length, RichSpan::class.java).forEach { text.removeSpan(it) }
        var at = 0
        for (r in rich.runs) {
            val s = r.start.coerceIn(0, text.length); val e = r.end.coerceIn(0, text.length)
            if (fill && s > at) text.setSpan(RichSpan(TextStyle.PLAIN, scale), at, s, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (e > s) text.setSpan(RichSpan(r.style, scale), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            at = maxOf(at, e)
        }
        if (fill && at < text.length) text.setSpan(RichSpan(TextStyle.PLAIN, scale), at, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        paragraphs(text, rich.paragraphs, scale, markColor, accent)
    }

    fun paragraphs(text: Spannable, paras: List<Paragraph>, scale: TextScale, markColor: Int, accent: Int) {
        text.getSpans(0, text.length, ParaSpan::class.java).forEach { text.removeSpan(it) }
        val numbers = RichText.numbers(paras)
        var start = 0
        var index = 0
        while (start <= text.length) {
            var end = start
            while (end < text.length && text[end] != '\n') end++
            val p = paras.getOrNull(index) ?: Paragraph.PLAIN
            val stop = if (end < text.length) end + 1 else end
            if (p != Paragraph.PLAIN && stop > start)
                text.setSpan(ParaSpan(p, numbers.getOrElse(index) { 0 }, scale, markColor, accent), start, stop, Spanned.SPAN_PARAGRAPH)
            if (end >= text.length) break
            start = end + 1; index++
        }
    }

    fun runs(text: Spanned): List<StyleRun> {
        val spans = text.getSpans(0, text.length, RichSpan::class.java)
            .map { StyleRun(text.getSpanStart(it), text.getSpanEnd(it), it.style) }
            .filter { it.end > it.start }.sortedBy { it.start }
        return RichText(spans).normalized(text.length).runs
    }

    fun builder(text: String, rich: RichText, markColor: Int, accent: Int, dark: Boolean = false): SpannableStringBuilder =
        SpannableStringBuilder(text).also { apply(it, rich, if (dark) TextScale.PAGE_DARK else TextScale.PAGE, markColor, accent, fill = false) }
}
