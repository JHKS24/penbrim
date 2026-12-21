package kr.penlens.domain

import java.text.Normalizer

internal object TextMatch {
    fun find(text: String, query: String, limit: Int = 500): List<IntRange> {
        val wanted = compact(Normalizer.normalize(query, Normalizer.Form.NFC)).first
        if (wanted.isEmpty() || text.isEmpty()) return emptyList()
        val source = if (Normalizer.isNormalized(text, Normalizer.Form.NFC)) text else Normalizer.normalize(text, Normalizer.Form.NFC)
        val (hay, at) = compact(source)
        val out = ArrayList<IntRange>()
        var from = 0
        while (out.size < limit) {
            val hit = hay.indexOf(wanted, from)
            if (hit < 0) break
            val start = at[hit].coerceAtMost(text.length - 1)
            val end = (at[hit + wanted.length - 1] + 1).coerceAtMost(text.length)
            out += start until end
            from = hit + wanted.length
        }
        return out
    }

    private fun compact(value: String): Pair<String, IntArray> {
        val out = StringBuilder(value.length)
        val at = IntArray(value.length)
        for (i in value.indices) {
            val c = value[i]
            if (Character.isWhitespace(c) || c == ' ' || c == '​') continue
            at[out.length] = i
            out.append(Character.toLowerCase(c))
        }
        return out.toString() to at
    }
}
