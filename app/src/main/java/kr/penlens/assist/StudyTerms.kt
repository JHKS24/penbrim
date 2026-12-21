package kr.penlens.assist

import java.text.Normalizer

internal data class StudyTerm(
    val heard: String,
    val word: String,
    val sentence: String,
    val meaning: String = "",
    val alternate: String = "",
    val source: String = "",
    val action: String = "suggest",
    val at: Long = System.currentTimeMillis(),
) {
    val saved get() = action == "save"
    val corrected get() = !word.equals(heard, ignoreCase = true)
    val link get() = if (source.matches(Regex("Q[0-9]+"))) "https://www.wikidata.org/wiki/$source" else ""
    val title get() = if (alternate.isEmpty()) word else "$word ($alternate)"
}

internal object StudyTerms {
    private val token = Regex("[가-힣]{2,}|[A-Za-z][A-Za-z0-9-]+(?:\\+\\+)?")
    private val ending = Regex("(?<=[가-힣]{2})(이란|이라는|라고|에서|으로|에는|에도|부터|까지|은|는|가|을|를|의|와|과|로|에|란)$")
    private val filler = Regex("^(?:.+(?:니다|세요|해요|예요|이고|는데|하고|해서|하면|하는|있는|되는|라고|가고|지고|오고|있고|에서는|하는데|거든요|할게요|입니다)|안녕|오늘|이번|여기|우리|이제|대해|다음|잠깐|수업|다시|이렇게|그리고|그러면|미확정|질문|이것|때문|경우|먼저|같은|많이|하나|위해|어떤|the|and|how|of|with|by|an|or|that|can|in|to|for|from|at|as|so|is|are|we|you|our|on|this|it|be|not|have|what|was|about|will|between|today|class|let|has|when|means|called|which|then|its|into|such|these|using|also|if)$", RegexOption.IGNORE_CASE)
    private val sentences = Regex("(?<=[.!?。])\\s+|[\\n\\r]+")
    private val definition = Regex("이란 |란 |이[다며][. ]|라고 |말한다|뜻한다|\\b(?:is a|is the|means|refers to|defined as)\\b", RegexOption.IGNORE_CASE)

    private fun words(line: String): List<Pair<String, String>> {
        val matches = token.findAll(line).toList()
        return buildList {
            for ((i, match) in matches.withIndex()) {
                val term = match.value.replace(ending, "")
                if (filler.matches(term)) continue
                add(term to term)
                val next = matches.getOrNull(i + 1) ?: continue
                if (match.value != term || next.range.first != match.range.last + 2 || line[next.range.first - 1] != ' ') continue
                val right = next.value.replace(ending, "")
                if (filler.matches(right) || term.first().isAscii() != right.first().isAscii()) continue
                val pair = "$term $right"
                add(pair to if (term.first().isAscii()) pair else term + right)
            }
        }
    }

    private fun Char.isAscii() = code < 128

    private fun similar(left: String, right: String): Boolean {
        val at = left.indices.firstOrNull { left[it] != right[it] } ?: return false
        if (left.regionMatches(at + 1, right, at + 1, left.length - at - 1)) return true
        if (left[at] !in '가'..'힣' || right[at] !in '가'..'힣') return false
        val a = Normalizer.normalize(left, Normalizer.Form.NFD)
        val b = Normalizer.normalize(right, Normalizer.Form.NFD)
        if (a.length != b.length) return false
        val coda = a.indices.firstOrNull { a[it] != b[it] } ?: return false
        return a[coda] in 'ᆨ'..'ᇂ' && b[coda] in 'ᆨ'..'ᇂ' && coda + 1 < a.length &&
            a[coda + 1] in 'ᄀ'..'ᄒ' && b[coda + 1] in 'ᄀ'..'ᄒ' &&
            a.regionMatches(coda + 2, b, coda + 2, a.length - coda - 2)
    }

    fun suggest(raw: String, page: String, previous: List<StudyTerm>): List<StudyTerm> {
        val prior = previous.associateBy { it.heard.lowercase() }
        val reference = linkedMapOf<String, Pair<String, String>>()
        for (line in page.split(sentences)) for ((word, key) in words(line)) {
            reference.putIfAbsent(key.lowercase(), word to line.trim().take(240))
        }
        for (term in previous) reference.putIfAbsent(term.word.lowercase(), term.word to term.meaning)
        val byLength = reference.keys.groupBy { it.length }
        val corrections = mutableMapOf<String, Pair<String, String>?>()
        val counts = mutableMapOf<String, Int>()
        val best = linkedMapOf<String, Pair<Int, StudyTerm>>()
        for (line in Normalizer.normalize(raw, Normalizer.Form.NFC).split(sentences)) {
            val context = line.trim()
            val defines = definition.containsMatchIn(context)
            for ((heard, key) in words(context)) {
                val lower = key.lowercase()
                val known = prior[heard.lowercase()]
                val exact = reference[lower]
                val compound = ' ' in heard
                if (lower !in corrections && known == null && exact == null && lower.length >= (if (lower.first().isAscii()) 5 else 3))
                    corrections[lower] = byLength[lower.length]?.singleOrNull { similar(lower, it) }?.let(reference::get)
                val near = corrections[lower]
                val match = exact ?: near
                val word = known?.word ?: match?.first ?: heard
                val level = when {
                    known != null && known.corrected -> 14
                    near != null -> 12
                    exact != null -> if (compound) 10 else 9
                    heard.first().isAscii() && heard.all { it.isUpperCase() || it.isDigit() } -> 7
                    defines && context.startsWith(heard, ignoreCase = true) -> 6
                    compound && (heard.first().isAscii() || context.contains(heard + "의") || context.contains(heard + "이란")) -> 3
                    compound -> 0
                    else -> 2
                }
                val n = (counts[lower] ?: 0) + 1
                counts[lower] = n
                val snippet = match?.second.orEmpty().takeUnless { it.equals(word, true) }.orEmpty()
                val offset = (context.indexOf(heard) - 60).coerceAtLeast(0)
                val sentence = context.drop(offset).take(220)
                val meaning = known?.meaning?.takeIf { it.isNotBlank() } ?: snippet.ifBlank { if (defines) sentence else "" }
                val source = when {
                    !known?.meaning.isNullOrBlank() -> known!!.source
                    snippet.isNotEmpty() || near != null -> "note"
                    meaning.isNotBlank() -> "transcript"
                    else -> ""
                }
                if (level > (best[lower]?.first ?: -1))
                    best[lower] = level to StudyTerm(heard, word, sentence, meaning, known?.alternate.orEmpty(), source)
            }
        }
        val ranked = best.entries.sortedByDescending { it.value.first + ((counts.getValue(it.key) - 1) * 3).coerceAtMost(9) }
        val kept = mutableListOf<StudyTerm>()
        for ((key, item) in ranked) {
            val (score, candidate) = item
            if (score == 0 && counts.getValue(key) < 2) continue
            if (kept.any { it.word.equals(candidate.word, true) || !candidate.corrected && it.heard.split(' ').any { w -> w.equals(candidate.heard, true) } }) continue
            kept += candidate
            if (kept.size == 12) break
        }
        return kept
    }
}
