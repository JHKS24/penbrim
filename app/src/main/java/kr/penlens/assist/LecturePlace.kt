package kr.penlens.assist

import java.text.Normalizer
import java.util.Locale
import kotlin.math.ln
import kotlin.math.sqrt

internal object LecturePlace {
    data class Page(val slot: Int, val number: Int, val text: String)
    data class Guess(val page: Page, val score: Double, val shared: List<String>)
    data class Place(val number: Int, val phrase: String?)

    const val RECENT_MILLIS = 180_000L
    const val BUDGET = 900
    private const val SNIPPET = 220
    private const val TOP = 3
    private const val MAX_PHRASE = 80
    private const val MAX_WORD = 20
    private const val MAX_REASON = 48

    fun recent(snapshot: LiveTranscript.Snapshot): String {
        val now = snapshot.endMillis
        return (snapshot.pieces + listOfNotNull(snapshot.tail))
            .filter { it.endMillis > now - RECENT_MILLIS && it.text.isNotBlank() }
            .sortedBy { it.startMillis }
            .joinToString(" ") { it.text }
    }

    fun rank(pages: List<Page>, heard: String): List<Guess> {
        val query = terms(heard)
        if (query.isEmpty() || pages.isEmpty()) return emptyList()
        val docs = pages.map { terms(it.text) }
        val df = HashMap<String, Int>()
        docs.forEach { d -> d.keys.forEach { df.merge(it, 1, Int::plus) } }
        val n = pages.size.toDouble()
        fun idf(t: String): Double {
            val k = df[t] ?: return 0.0
            return ln((n + 1.0) / k)
        }
        fun weight(tf: Int, t: String): Double = (1.0 + ln(tf.toDouble())) * idf(t)
        val queryNorm = sqrt(query.entries.sumOf { (t, tf) -> weight(tf, t).let { it * it } })
        if (queryNorm == 0.0) return emptyList()
        return pages.indices.mapNotNull { i ->
            val doc = docs[i]
            if (doc.isEmpty()) return@mapNotNull null
            val docNorm = sqrt(doc.entries.sumOf { (t, tf) -> weight(tf, t).let { it * it } })
            if (docNorm == 0.0) return@mapNotNull null
            val parts = query.entries.mapNotNull { (t, tf) ->
                val there = doc[t] ?: return@mapNotNull null
                t to weight(tf, t) * weight(there, t)
            }.filter { it.second > 0.0 }
            if (parts.isEmpty()) return@mapNotNull null
            val score = parts.sumOf { it.second } / (queryNorm * docNorm)
            val shared = parts.sortedByDescending { it.second }.asSequence()
                .map { word(pages[i].text, it.first) }.distinct().take(3).toList()
            Guess(pages[i], score, shared)
        }.sortedWith(compareByDescending<Guess> { it.score }.thenBy { it.page.number })
    }

    fun best(ranked: List<Guess>, ink: Page?, visible: Page?): Page? {
        val top = ranked.firstOrNull()
        val next = ranked.getOrNull(1)?.score ?: 0.0
        return top?.takeIf { it.score >= .08 && it.score >= next * 1.2 }?.page ?: ink ?: top?.page ?: visible
    }

    fun section(ranked: List<Guess>, total: Int, ink: Page?, visible: Page?, budget: Int = BUDGET,
                withText: Boolean = true): String {
        val bestScore = ranked.firstOrNull()?.score ?: 0.0
        val reasons = LinkedHashMap<Page, MutableList<String>>()
        ranked.filter { it.score >= bestScore * .35 }.take(TOP).forEach { g ->
            val words = g.shared.joinToString(", ") { it.take(MAX_WORD) }.take(MAX_REASON)
            reasons.getOrPut(g.page) { mutableListOf() } += if (withText) "최근 전사와 겹치는 말: $words" else "최근 전사와 글자가 많이 겹침"
        }
        ink?.let { reasons.getOrPut(it) { mutableListOf() } += "내 필기가 멈춘 쪽" }
        visible?.let { reasons.getOrPut(it) { mutableListOf() } += "지금 보이는 쪽" }
        val head = "[쪽 후보] 앱에서 보이는 쪽 번호예요(노트 전체 PDF의 쪽 순서와 같아요). 노트는 모두 ${total}쪽." +
            if (ranked.isEmpty()) " 최근 전사와 글자가 겹치는 쪽은 없었어요." else ""
        val pages = reasons.keys.sortedBy { it.number }
        if (pages.isEmpty()) return head
        val labels = pages.map { "${it.number}쪽 (${reasons.getValue(it).joinToString(", ")})" }
        val fixed = head.length + labels.sumOf { it.length + 3 }
        val each = ((budget - fixed) / pages.size).coerceIn(0, SNIPPET)
        if (!withText) return (listOf(head) + labels.map { "- $it" }).joinToString("\n")
        val lines = pages.mapIndexed { i, page ->
            val text = page.text.replace(Regex("\\s+"), " ").trim()
            val snippet = when {
                text.isEmpty() -> "글자 없음(손글씨나 그림)"
                text.length <= each -> text
                each < 24 -> ""
                else -> text.take(each - 8).trimEnd() + " (뒤 생략)"
            }
            if (snippet.isEmpty()) labels[i] else "${labels[i]}: $snippet"
        }
        return (listOf(head) + lines.map { "- $it" }).joinToString("\n").take(budget)
    }

    const val PAGE_LABEL = "쪽"
    const val PHRASE_LABEL = "구절"

    private val PAGE_LINE = Regex("^[\\s>*_`#-]*$PAGE_LABEL[\\s*_`]*[:：][\\s*_`]*(\\d+)\\s*쪽?[\\s*_`.]*$")
    private val PHRASE_LINE = Regex("^[\\s>*_`#-]*$PHRASE_LABEL[\\s*_`]*[:：]\\s*(.*?)\\s*$")
    private val MENTION = Regex("(?<!\\d)(\\d+)\\s*쪽")
    private val FENCE = Regex("^\\s*(```|~~~).*$")
    private const val MAX_PAGE = 9999

    private fun number(digits: String): Int? = digits.toIntOrNull()?.takeIf { it in 1..MAX_PAGE }

    fun read(answer: String, catchUp: Boolean): Pair<String, Place?> {
        val lines = answer.trimEnd().lines().toMutableList()
        var page: Int? = null
        var phrase: String? = null
        var looked = 0
        var found = false
        while (lines.isNotEmpty() && looked < 4) {
            val line = lines.last()
            if (line.isBlank() || FENCE.matches(line)) { lines.removeAt(lines.lastIndex); continue }
            looked++
            val p = PAGE_LINE.matchEntire(line)
            val q = if (p == null) PHRASE_LINE.matchEntire(line) else null
            when {
                p != null && !found -> { found = true; page = number(p.groupValues[1]) }
                q != null && phrase == null -> phrase = clean(q.groupValues[1])
                else -> break
            }
            lines.removeAt(lines.lastIndex)
        }
        if (!found) {
            val mention = if (catchUp) MENTION.find(answer)?.groupValues?.get(1)?.let(::number) else null
            return answer to mention?.let { Place(it, null) }
        }
        while (lines.isNotEmpty() && (lines.last().isBlank() || FENCE.matches(lines.last()))) lines.removeAt(lines.lastIndex)
        val shown = lines.joinToString("\n").trimEnd()
        return shown to page?.let { Place(it, phrase) }
    }

    fun keys(phrase: String): List<String> =
        Regex("[\\p{L}\\p{N}]{2,}").findAll(Normalizer.normalize(phrase, Normalizer.Form.NFC))
            .map { it.value }.filter { it.length >= 3 || it.any { c -> c in '가'..'힣' } }
            .distinct().sortedByDescending { it.length }.take(4).toList()

    private fun clean(value: String): String? {
        val s = value.trim().trim('"', '\'', '“', '”', '‘', '’', '「', '」', '『', '』', '`', '*', '_', ' ').trim()
        if (s.isEmpty() || s == "없음" || s.startsWith("없")) return null
        return s.take(MAX_PHRASE)
    }

    private val STOP = setOf("the", "and", "for", "with", "that", "this", "are", "was", "were", "from", "have",
        "has", "not", "but", "you", "your", "can", "will", "its", "into", "than", "then", "there", "their",
        "they", "what", "which", "when", "where", "how", "all", "any", "our", "one", "two", "use", "used",
        "using", "also", "may", "each", "such", "more", "most", "other", "some", "been", "being", "these",
        "those", "about", "over", "only", "between", "both", "per", "via", "etc", "let", "now", "here", "okay")
    private val SPOKEN = setOf("니다", "습니", "합니", "입니", "있는", "하는", "에서", "으로", "그리", "리고", "그래",
        "래서", "이렇", "렇게", "그렇", "렇다", "것은", "것이", "하고", "이다", "니까", "어요", "아요", "해요",
        "거든", "든요", "는데", "지금", "여기", "이제", "우리", "여러", "러분", "이거", "저거", "그거", "이런", "저런")

    private fun terms(text: String): Map<String, Int> {
        val s = Normalizer.normalize(text, Normalizer.Form.NFC).lowercase(Locale.ROOT)
        val out = HashMap<String, Int>()
        Regex("[a-z][a-z0-9]{2,}").findAll(s).forEach { m ->
            val w = stem(m.value)
            if (w !in STOP) out.merge("w:$w", 1, Int::plus)
        }
        Regex("[가-힣]{2,}").findAll(s).forEach { m ->
            val run = m.value
            for (i in 0 until run.length - 1) {
                val pair = run.substring(i, i + 2)
                if (pair !in SPOKEN) out.merge(pair, 1, Int::plus)
            }
        }
        return out
    }

    private fun stem(w: String) = if (w.length > 4 && w.endsWith("s") && !w.endsWith("ss")) w.dropLast(1) else w

    private fun word(text: String, term: String): String {
        val s = Normalizer.normalize(text, Normalizer.Form.NFC)
        if (term.startsWith("w:")) {
            val stemmed = term.removePrefix("w:")
            return Regex("[A-Za-z][A-Za-z0-9]{2,}").findAll(s).map { it.value }
                .firstOrNull { stem(it.lowercase(Locale.ROOT)) == stemmed } ?: stemmed
        }
        return Regex("[가-힣]+").findAll(s).map { it.value }.firstOrNull { term in it } ?: term
    }
}
