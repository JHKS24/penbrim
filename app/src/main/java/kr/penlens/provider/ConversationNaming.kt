package kr.penlens.provider

import kr.penlens.context.Quotes
import kr.penlens.error.ErrorCode
import kr.penlens.error.line

internal object ConversationNaming {
    fun instruction(language: String) = "Name the conversation in $language, like a tab on a notebook: what it is about, " +
        "2 to 6 words, at most 20 characters for Korean, no quotes, no ending punctuation, no emoji. Output the name only."

    fun material(question: String, answer: String) =
        "First question:\n${Quotes.question(question).take(1500)}\n\nAnswer:\n${answer.take(2000)}"

    fun effort(picked: String?, levels: List<String>): String = picked ?: levels.firstOrNull().orEmpty().ifEmpty { "auto" }
}

internal fun conversationName(raw: String): String {
    var name = raw.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim()
        .replace("**", "").replace("__", "")
    do {
        val before = name
        name = name.trim { it.isWhitespace() || it in "\"'“”‘’「」『』" }
            .trimEnd('.', '。', '!')
            .replace(Regex("^#+\\s*"), "")
            .replace(Regex("^(제목|Title)\\s*:\\s*", RegexOption.IGNORE_CASE), "").trim()
    } while (name != before)
    name = name.replace(Regex("(?U)\\s+"), " ").trim()
    val points = name.codePoints().limit(40).toArray()
    name = String(points, 0, points.size).trimEnd()
    if (name.isEmpty()) throw ApiProblem(ErrorCode.CHT_051.line())
    return name
}
