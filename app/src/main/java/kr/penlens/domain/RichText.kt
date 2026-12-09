package kr.penlens.domain

internal data class TextStyle(
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val strike: Boolean = false,
    val color: Int? = null,
    val background: Int? = null,
    val size: Float = DEFAULT_SIZE,
) {
    companion object {
        const val DEFAULT_SIZE = 15f
        const val MIN_SIZE = 1f
        const val MAX_SIZE = 64f
        val PLAIN = TextStyle()
    }
}

internal data class StyleRun(val start: Int, val end: Int, val style: TextStyle)

internal enum class TextAlign { LEFT, CENTER, RIGHT }

internal enum class ListKind { NONE, BULLET, NUMBER, CHECK }

internal data class Paragraph(
    val align: TextAlign = TextAlign.LEFT,
    val list: ListKind = ListKind.NONE,
    val checked: Boolean = false,
    val indent: Int = 0,
) {
    companion object {
        const val MAX_INDENT = 8
        val PLAIN = Paragraph()
    }
}

internal enum class TextRole { BODY, BOX }

internal data class RichText(val runs: List<StyleRun> = emptyList(), val paragraphs: List<Paragraph> = emptyList()) {
    val isPlain: Boolean get() = runs.all { it.style == TextStyle.PLAIN } && paragraphs.all { it == Paragraph.PLAIN }

    fun paragraph(index: Int): Paragraph = paragraphs.getOrNull(index) ?: Paragraph.PLAIN

    fun styleAt(index: Int): TextStyle = runs.firstOrNull { index >= it.start && index < it.end }?.style ?: TextStyle.PLAIN

    fun valid(text: String): Boolean {
        var last = 0
        for (r in runs) {
            if (r.start < last || r.end <= r.start || r.end > text.length) return false
            if (!r.style.size.isFinite() || r.style.size !in TextStyle.MIN_SIZE..TextStyle.MAX_SIZE) return false
            last = r.end
        }
        if (paragraphs.size > paragraphCount(text)) return false
        return paragraphs.all { it.indent in 0..Paragraph.MAX_INDENT }
    }

    fun normalized(length: Int): RichText {
        val out = ArrayList<StyleRun>()
        for (r in runs.sortedBy { it.start }) {
            val s = r.start.coerceIn(0, length); val e = r.end.coerceIn(0, length)
            if (e <= s || r.style == TextStyle.PLAIN) continue
            val prev = out.lastOrNull()
            if (prev != null && prev.end == s && prev.style == r.style) out[out.size - 1] = prev.copy(end = e)
            else if (prev == null || s >= prev.end) out += StyleRun(s, e, r.style)
        }
        var paras = paragraphs
        while (paras.isNotEmpty() && paras.last() == Paragraph.PLAIN) paras = paras.dropLast(1)
        return RichText(out, paras)
    }

    fun clipped(text: String, length: Int): RichText {
        val runs = runs.mapNotNull { r -> if (r.start >= length) null else r.copy(end = minOf(r.end, length)) }
        val count = paragraphCount(text.substring(0, length))
        return RichText(runs, paragraphs.take(count)).normalized(length)
    }

    companion object {
        val PLAIN = RichText()

        fun paragraphCount(text: CharSequence): Int {
            var n = 1
            for (i in text.indices) if (text[i] == '\n') n++
            return n
        }

        fun numbers(paragraphs: List<Paragraph>): IntArray {
            val out = IntArray(paragraphs.size)
            val counters = IntArray(Paragraph.MAX_INDENT + 1)
            for ((i, p) in paragraphs.withIndex()) {
                for (deeper in p.indent + 1..Paragraph.MAX_INDENT) counters[deeper] = 0
                if (p.list == ListKind.NUMBER) { counters[p.indent]++; out[i] = counters[p.indent] }
                else counters[p.indent] = 0
            }
            return out
        }
    }
}

internal enum class TextFormat(val label: String, val size: Float, val bold: Boolean) {
    HEADING_1("제목 1", 20f, true),
    HEADING_2("제목 2", 18f, true),
    HEADING_3("제목 3", 15f, true),
    BODY_1("본문 1", 14f, false),
    BODY_2("본문 2", 15f, false);

    companion object {
        fun of(style: TextStyle): TextFormat? = entries.firstOrNull { it.size == style.size && it.bold == style.bold }
    }
}

internal val TEXT_SIZES: List<Int> = (1..22).toList() + listOf(24, 26, 28, 30, 32, 36, 40, 44, 48, 52, 56, 60, 64)

internal val TEXT_BACKGROUNDS: List<Pair<Int?, String>> = listOf(
    null to "투명", 0xFFFF3636.toInt() to "빨간색", 0xFFFFB426.toInt() to "오렌지에이드", 0xFFFFF400.toInt() to "노란색",
    0xFF00EBAD.toInt() to "녹색", 0xFF0037FF.toInt() to "로얄 블루", 0xFFAE33FF.toInt() to "울트라바이올렛",
    0xFF252525.toInt() to "검은색")
