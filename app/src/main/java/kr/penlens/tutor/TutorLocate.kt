package kr.penlens.tutor

import kr.penlens.domain.Region

internal data class Size(val width: Int, val height: Int)

internal object TutorLocate {
    private val BOX = Regex("\\bnone\\b|(?<![\\d.])(-?\\d+)\\s*,\\s*(-?\\d+)\\s*,\\s*(-?\\d+)\\s*,\\s*(-?\\d+)(?![\\d.])", RegexOption.IGNORE_CASE)
    fun box(answer: String, picture: Size, band: Int, page: Size, grid: Grid, from: String, to: String): Region? {
        val m = BOX.find(answer) ?: return null
        if (m.value.equals("none", true)) return null
        val v = m.groupValues.drop(1).map { it.toIntOrNull()?.takeIf { n -> n in 0..1000 } ?: return null }
        val area = grid.region(from, to) ?: return null
        fun x(n: Int) = (n.toLong() * picture.width - band * 1000L).coerceIn(0, page.width * 1000L)
        fun y(n: Int) = (n.toLong() * picture.height - band * 1000L).coerceIn(0, page.height * 1000L)
        val x0 = x(v[0]); val y0 = y(v[1]); val x1 = x(v[2]); val y1 = y(v[3])
        val w = x1 - x0; val h = y1 - y0
        if (w < page.width * 4L || h < page.height * 4L ||
            w.toDouble() * h > .5 * page.width * page.height * 1_000_000) return null
        val r = Region(x0 / (page.width * 1000f), y0 / (page.height * 1000f), x1 / (page.width * 1000f), y1 / (page.height * 1000f))
        val dx = 1f / grid.columns; val dy = 1f / grid.rows
        if (r.right <= area.left - dx || r.left >= area.right + dx || r.bottom <= area.top - dy || r.top >= area.bottom + dy) return null
        return r
    }
}
