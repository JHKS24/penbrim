package kr.penlens.context

internal object Quotes {
    const val LIMIT = 4000

    fun compose(quote: String?, question: String, limit: Int = ConversationStore.QUESTION_LIMIT): String {
        var passage = quote?.let(::clean).orEmpty()
        val asked = question.trim()
        while (passage.isNotEmpty()) {
            val whole = passage.lines().joinToString("\n") { if (it.isBlank()) ">" else "> $it" } + "\n\n" + asked
            if (whole.length <= limit) return whole
            val keep = passage.length - (whole.length - limit) - 1
            passage = if (keep <= 0) "" else passage.take(if (passage[keep - 1].isHighSurrogate()) keep - 1 else keep).trimEnd()
        }
        return asked
    }

    fun split(text: String): Pair<String?, String> {
        val lines = text.lines()
        var end = 0
        while (end < lines.size && lines[end].trimStart().startsWith(">")) end++
        if (end == 0) return null to text
        val quote = lines.take(end).joinToString("\n") { it.trimStart().removePrefix(">").removePrefix(" ") }.trim()
        val question = lines.drop(end).joinToString("\n").trim()
        if (quote.isEmpty() || question.isEmpty()) return null to text
        return quote to question
    }

    fun question(text: String): String = split(text).second

    fun clean(text: String): String = text.replace("\r\n", "\n").replace('\r', '\n').replace('\u00A0', ' ')
        .lines().joinToString("\n") { it.trimEnd() }
        .replace(Regex("\n{3,}"), "\n\n").trim()
        .let { if (it.length <= LIMIT) it else it.take(if (it[LIMIT - 1].isHighSurrogate()) LIMIT - 1 else LIMIT).trimEnd() }
}
