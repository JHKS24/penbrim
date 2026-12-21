package kr.penlens.tutor

import kr.penlens.domain.Region
import kr.penlens.ocr.InkLines
import kotlin.math.roundToInt

internal data class Anchor(val id: String, val region: Region, val text: String = "")

internal data class Grid(val columns: Int, val rows: Int) {
    fun column(index: Int) = ('A' + index).toString()

    fun cell(name: String): Pair<Int, Int>? {
        if (name.length < 2) return null
        val c = name[0].uppercaseChar() - 'A'
        val r = name.substring(1).toIntOrNull()?.minus(1) ?: return null
        return if (c in 0 until columns && r in 0 until rows) c to r else null
    }

    fun region(from: String, to: String): Region? {
        val a = cell(from) ?: return null
        val b = cell(to) ?: return null
        val c0 = minOf(a.first, b.first); val c1 = maxOf(a.first, b.first)
        val r0 = minOf(a.second, b.second); val r1 = maxOf(a.second, b.second)
        return Region(c0 / columns.toFloat(), r0 / rows.toFloat(), (c1 + 1) / columns.toFloat(), (r1 + 1) / rows.toFloat())
    }

    companion object {
        const val SHORT_SIDE = 8
        const val MAX_CELLS = 20

        fun forAspect(aspect: Float): Grid {
            val a = if (aspect.isFinite() && aspect > 0f) aspect else 1f
            return if (a <= 1f) Grid(SHORT_SIDE, (SHORT_SIDE / a).roundToInt().coerceIn(1, MAX_CELLS))
            else Grid((SHORT_SIDE * a).roundToInt().coerceIn(1, MAX_CELLS), SHORT_SIDE)
        }
    }
}

internal class PageAnchors(val number: Int, val printed: List<Anchor>, val written: List<Anchor>, val grid: Grid) {
    fun anchor(id: String): Anchor? = (if (id.startsWith("T")) printed else written).firstOrNull { it.id == id }

    fun region(target: Target): Region? = when (target) {
        is Target.Anchor -> anchor(target.id)?.region
        is Target.Grid -> grid.region(target.from, target.to)
        Target.None -> null
    }

    fun describe(budget: Int = 4400, picture: Boolean = true): String {
        fun pct(v: Float) = (v * 100).roundToInt().coerceIn(0, 100)
        val head = buildString {
            append("Page ").append(number).append(". ")
            append(if (picture) "The picture is this page alone; handwritten lines are boxed and numbered H1, H2 in it, and the grid is labelled on its edges."
                else "No picture of the page could be sent with this model: point with T lines or say where in words.")
            append('\n')
        }
        val grid = "Grid: columns ${grid.column(0)}-${grid.column(grid.columns - 1)} left to right, rows 1-${grid.rows} top to bottom. " +
            "Name a cell as G:C4 or an area as G:C4-D6.\n"
        val inkPart = if (written.isEmpty()) "Handwritten lines: none.\n" else buildString {
            append("Handwritten lines (H), top to bottom:\n")
            written.forEach { append(it.id).append(" y=").append(pct(it.region.top)).append("-").append(pct(it.region.bottom))
                .append("% x=").append(pct(it.region.left)).append("-").append(pct(it.region.right)).append("%\n") }
        }
        fun printedPart(cut: Int, lines: List<Anchor>) = if (lines.isEmpty()) "" else buildString {
            append("Printed lines (T), in reading order:\n")
            lines.forEach { a ->
                val words = a.text.replace(Regex("\\s+"), " ").trim()
                append(a.id).append(" y=").append(pct(a.region.top)).append("%: ")
                append(if (words.length > cut) words.take(cut) + "~" else words).append('\n')
            }
        }
        val fixed = head.length + grid.length + inkPart.length
        val none = if (printed.isEmpty()) "Printed lines: none found (a scanned page or a handwritten note): use H lines and the grid.\n" else ""
        for (cut in listOf(140, 80, 48, 28)) {
            val part = printedPart(cut, printed)
            if (fixed + part.length <= budget) return head + part + none + inkPart + grid
        }
        val note = "(Later printed lines are not listed; point at them with the grid.)\n"
        var keep = printed.size
        while (keep > 0 && fixed + note.length + printedPart(28, printed.take(keep)).length > budget) keep--
        return (head + printedPart(28, printed.take(keep)) + note + inkPart + grid).take(budget)
    }
}

internal object TutorAnchors {
    const val MAX_PRINTED = 160

    fun printed(lines: List<Pair<String, Region>>): List<Anchor> =
        lines.filter { it.first.isNotBlank() }.take(MAX_PRINTED)
            .mapIndexed { i, (text, region) -> Anchor("T${i + 1}", region, text.trim()) }

    fun written(lines: List<InkLines.Line>): List<Anchor> = lines.mapIndexed { i, line -> Anchor("H${i + 1}", line.box) }

    fun quoteSpan(line: Anchor, quote: String): Region? {
        fun squeeze(s: String) = s.replace(Regex("\\s+"), " ").trim()
        val text = squeeze(line.text)
        val wanted = squeeze(quote)
        if (text.isEmpty() || wanted.isEmpty()) return null
        val at = text.indexOf(wanted, ignoreCase = true).takeIf { it >= 0 } ?: return null
        val r = line.region
        val w = r.right - r.left
        val a = at / text.length.toFloat(); val b = (at + wanted.length) / text.length.toFloat()
        return Region(r.left + a * w, r.top, r.left + b * w, r.bottom)
    }
}
