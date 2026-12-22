package kr.penlens.render

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.TypefaceSpan
import kr.penlens.domain.Region
import java.util.IdentityHashMap
import kotlin.math.max
import kotlin.math.min

internal object TranslationOverlay {
    enum class Align { LEFT, CENTER, RIGHT }

    data class Run(val start: Int, val end: Int, val ink: Int, val weight: Int)

    data class Item(val bounds: Region, val text: String, val lineHeight: Float, val pitch: Float, val reach: Float,
                    val paper: Int, val ink: Int, val weight: Int = 400, val indent: Float = 0f,
                    val firstBottom: Float = bounds.bottom, val left: Float = bounds.left, val right: Float = bounds.right,
                    val align: Align = Align.LEFT, val group: Int = -1, val runs: List<Run> = emptyList())

    private const val SIZE_OF_LINE = .86f
    private const val MIN_SHRINK = .72f
    private const val WIDTH = 1000f

    private class Laid(val layout: StaticLayout, val x: Float, val top: Float, val left: Float, val right: Float, val bottom: Float)

    private var laidFor: List<Item>? = null
    private var laidHeight = 0f
    private var laidDark = false
    private var laid: Map<Item, Laid> = emptyMap()

    @Synchronized private fun laidOut(items: List<Item>, h: Float, dark: Boolean): Map<Item, Laid> {
        if (laidFor === items && laidHeight == h && laidDark == dark) return laid
        val fit = IdentityHashMap<Item, Float>()
        for (item in items) fit[item] = fitScale(item, h) ?: continue
        val groupScale = HashMap<Int, Float>()
        for ((item, scale) in fit) if (item.group >= 0) groupScale[item.group] = min(groupScale[item.group] ?: 1f, scale)
        val out = IdentityHashMap<Item, Laid>()
        for ((item, scale) in fit) out[item] = lay(item, h, if (item.group >= 0) groupScale[item.group] ?: scale else scale, dark)
        laidFor = items; laidHeight = h; laidDark = dark; laid = out
        return out
    }

    fun draw(c: Canvas, rect: RectF, items: List<Item>, dark: Boolean = false) {
        if (items.isEmpty() || rect.width() <= 0f) return
        val k = rect.width() / WIDTH
        val h = rect.height() / k
        val sets = laidOut(items, h, dark)
        val paint = Paint()
        val save = c.save()
        c.clipRect(rect)
        c.translate(rect.left, rect.top)
        c.scale(k, k)
        for (item in items) {
            val set = sets[item] ?: continue
            val b = item.bounds
            val pad = max(1.2f, item.lineHeight * h * .12f)
            paint.color = NoteColors.shown(item.paper, dark)
            val left = min(b.left * WIDTH, set.left) - pad
            val right = max(b.right * WIDTH, set.right) + pad
            val bottom = max(b.bottom * h, set.bottom) + pad
            if (item.indent > 0f) {
                c.drawRect((b.left + item.indent) * WIDTH - pad * .3f, b.top * h - pad, right, bottom, paint)
                if (item.firstBottom < b.bottom || set.layout.lineCount > 1)
                    c.drawRect(left, item.firstBottom * h, right, bottom, paint)
            } else c.drawRect(left, b.top * h - pad, right, bottom, paint)
            c.save()
            c.translate(set.x, set.top)
            set.layout.draw(c)
            c.restore()
        }
        c.restoreToCount(save)
    }

    private fun paintFor(item: Item, dark: Boolean = false) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = NoteColors.shown(item.ink, dark)
        typeface = Typeface.create(Typeface.SANS_SERIF, item.weight, false)
    }

    private fun build(item: Item, h: Float, scale: Float, paint: TextPaint, dark: Boolean = false): StaticLayout? {
        val width = ((item.right - item.left) * WIDTH).toInt()
        val line = item.lineHeight * h
        if (width < 8 || line < 2f) return null
        val start = line * SIZE_OF_LINE
        val size = start * scale
        paint.textSize = size
        val natural = paint.fontMetrics.let { it.descent - it.ascent }
        val step = max(max(item.pitch * h, line) * scale, natural)
        val indent = (item.indent * WIDTH).toInt()
        val text: CharSequence = if (indent <= 0 && item.runs.isEmpty()) item.text else SpannableString(item.text).apply {
            if (indent > 0) setSpan(LeadingMarginSpan.Standard(indent, 0), 0, length, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
            for (run in item.runs) {
                setSpan(ForegroundColorSpan(NoteColors.shown(run.ink, dark)), run.start, run.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(TypefaceSpan(Typeface.create(Typeface.SANS_SERIF, run.weight, false)), run.start, run.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(when (item.align) {
                Align.LEFT -> Layout.Alignment.ALIGN_NORMAL
                Align.CENTER -> Layout.Alignment.ALIGN_CENTER
                Align.RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
            })
            .setIncludePad(false)
            .setLineSpacing(step - natural, 1f)
            .setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NORMAL)
            .build()
    }

    private fun fitScale(item: Item, h: Float): Float? {
        val room = (item.reach - item.bounds.top) * h
        val paint = paintFor(item)
        var scale = 1f
        while (true) {
            val layout = build(item, h, scale, paint) ?: return null
            if (layout.height <= room) return scale
            if (scale <= MIN_SHRINK) return null
            scale = max(scale * .93f, MIN_SHRINK)
        }
    }

    private fun lay(item: Item, h: Float, scale: Float, dark: Boolean): Laid {
        val layout = build(item, h, scale, paintFor(item, dark), dark)!!
        val x = item.left * WIDTH
        val top = item.bounds.top * h
        var l = Float.MAX_VALUE; var r = -Float.MAX_VALUE
        for (i in 0 until layout.lineCount) { l = min(l, x + layout.getLineLeft(i)); r = max(r, x + layout.getLineRight(i)) }
        if (layout.lineCount == 0) { l = x; r = x }
        return Laid(layout, x, top, l, r, top + layout.height)
    }
}
