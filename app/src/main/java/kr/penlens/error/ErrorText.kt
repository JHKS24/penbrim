package kr.penlens.error

interface Coded {
    val errorCode: ErrorCode
    val errorArguments: List<String>
    val errorSuffix: String get() = ""
    val errorForeign: Boolean get() = false
}

class ErrorLine(val code: ErrorCode, val arguments: List<String> = emptyList(), val suffix: String = "", val foreign: Boolean = false) {
    val korean: String get() = ErrorText.fill(code.korean, arguments) + suffix
    val coded: Boolean get() = code != ErrorCode.SYS_001
}

fun ErrorCode.line(vararg arguments: Any?) = ErrorLine(this, arguments.map { it.toString() })

object ErrorText {
    const val SERVER = " 서버: "

    fun fill(template: String, arguments: List<String>): String {
        val out = StringBuilder()
        var rest = 0
        var next = 0
        while (true) {
            val mark = template.indexOf("%@", rest)
            if (mark < 0) break
            out.append(template, rest, mark).append(arguments.getOrElse(next++) { "" })
            rest = mark + 2
        }
        return out.append(template, rest, template.length).toString()
    }

    fun korean(code: ErrorCode, arguments: List<String> = emptyList()) = fill(code.korean, arguments)

    fun code(error: Throwable?): ErrorCode = (error as? Coded)?.errorCode ?: ErrorCode.SYS_001

    fun of(error: Throwable?): ErrorLine? = when (error) {
        null -> null
        is Coded -> ErrorLine(error.errorCode, error.errorArguments, error.errorSuffix, error.errorForeign).takeIf { it.coded }
            ?: error.message?.let(::match)
        else -> error.message?.let(::match)
    }

    fun carry(error: Throwable, fallback: ErrorLine): ErrorLine =
        of(error) ?: error.message?.takeIf { it.isNotBlank() }?.let { ErrorLine(ErrorCode.SYS_001, listOf(it), foreign = true) } ?: fallback

    fun line(text: String): ErrorLine = match(text) ?: ErrorLine(ErrorCode.SYS_001, listOf(text), foreign = true)

    fun app(text: String): ErrorLine = match(text) ?: ErrorLine(ErrorCode.SYS_001, listOf(text))

    fun match(text: String): ErrorLine? {
        val cut = text.indexOf(SERVER)
        if (cut > 0) whole(text.substring(0, cut))?.let { return ErrorLine(it.code, it.arguments, text.substring(cut)) }
        return whole(text)
    }

    private fun whole(text: String): ErrorLine? {
        exact[text]?.let { return ErrorLine(it) }
        for ((code, pattern) in patterns) {
            val found = pattern.matchEntire(text) ?: continue
            return ErrorLine(code, found.groupValues.drop(1))
        }
        return null
    }

    fun exception(text: String): java.io.IOException = match(text)?.let { CodedIOException(it) } ?: java.io.IOException(text)

    private val exact: Map<String, ErrorCode> by lazy {
        val out = HashMap<String, ErrorCode>()
        for (code in ErrorCode.entries) if ("%@" !in code.korean) out.putIfAbsent(code.korean, code)
        out
    }

    private val patterns: List<Pair<ErrorCode, Regex>> by lazy {
        ErrorCode.entries.filter { "%@" in it.korean && it.korean.replace("%@", "").isNotEmpty() }
            .sortedByDescending { it.korean.length }
            .map { code -> code to Regex(code.korean.split("%@").joinToString("(.*)") { Regex.escape(it) }, RegexOption.DOT_MATCHES_ALL) }
    }
}
