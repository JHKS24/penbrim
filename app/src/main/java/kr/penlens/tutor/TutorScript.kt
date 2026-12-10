package kr.penlens.tutor

internal sealed class Target {
    data class Anchor(val id: String, val quote: String? = null) : Target()
    data class Grid(val from: String, val to: String) : Target()
    object None : Target() { override fun toString() = "None" }
}

internal data class Step(val target: Target, val body: String, val complete: Boolean)

internal data class Proposal(val shared: Boolean, val text: String)

internal class Script(val steps: List<Step>, val proposals: List<Proposal>, val finished: Boolean)

internal object TutorScript {
    const val MAX_STEPS = 6
    const val MAX_PROPOSALS = 2
    private val ANCHOR = Regex("[TtHh]([1-9][0-9]{0,3})")
    private val GRID = Regex("[Gg]\\s*:\\s*([A-Za-z][1-9][0-9]?)(?:\\s*-\\s*([A-Za-z][1-9][0-9]?))?")

    private sealed class Head {
        class Point(val target: Target) : Head()
        class Remember(val shared: Boolean) : Head()
    }

    private fun header(line: String): Head? {
        if (!line.startsWith("@@")) return null
        val rest = line.substring(2).trim()
        val bar = rest.indexOf('|')
        val name = (if (bar >= 0) rest.substring(0, bar) else rest).trim()
        val after = if (bar >= 0) rest.substring(bar + 1).trim() else ""
        if (name.equals("remember", ignoreCase = true) || name == "기억") {
            return Head.Remember(after.equals("shared", ignoreCase = true) || after == "공통")
        }
        if (name == "-" || name.isEmpty() && bar < 0) return Head.Point(Target.None)
        ANCHOR.matchEntire(name)?.let { m ->
            val quote = after.trim('"', '\'', '“', '”', '‘', '’', '`', ' ').ifEmpty { null }
            return Head.Point(Target.Anchor(name.first().uppercaseChar() + m.groupValues[1], quote))
        }
        GRID.matchEntire(name)?.let { m ->
            val from = m.groupValues[1].uppercase()
            return Head.Point(Target.Grid(from, m.groupValues[2].ifEmpty { from }.uppercase()))
        }
        return null
    }

    fun parse(raw: String, finished: Boolean): Script {
        val text = raw.replace("\r\n", "\n").replace('\r', '\n')
        val lines = text.split('\n').toMutableList()
        if (!finished && lines.lastOrNull()?.startsWith("@@") == true) lines.removeAt(lines.lastIndex)
        class Open(val head: Head?, val body: StringBuilder = StringBuilder())
        val parts = mutableListOf(Open(null))
        var fence: String? = null
        for (line in lines) {
            val trimmed = line.trimStart()
            val head = if (fence == null) header(line) else null
            if (head != null) { parts += Open(head); continue }
            val mark = trimmed.takeIf { it.startsWith("```") || it.startsWith("~~~") }?.take(3)
            if (mark != null) fence = if (fence == null) mark else if (mark == fence) null else fence
            parts.last().body.append(line).append('\n')
        }
        val steps = mutableListOf<Step>()
        val proposals = mutableListOf<Proposal>()
        for ((i, part) in parts.withIndex()) {
            val body = part.body.toString().trim('\n').trimEnd()
            val complete = finished || i < parts.lastIndex
            when (val head = part.head) {
                null -> if (body.isNotBlank()) steps += Step(Target.None, body, complete)
                is Head.Remember -> if (complete && body.isNotBlank() && proposals.size < MAX_PROPOSALS)
                    proposals += Proposal(head.shared, body.lines().joinToString(" ") { it.trim() }.trim().take(300))
                is Head.Point -> if (body.isNotBlank() || !complete) steps += Step(head.target, body, complete)
            }
        }
        val kept = if (steps.size <= MAX_STEPS) steps else steps.take(MAX_STEPS - 1) + steps.drop(MAX_STEPS - 1).let { rest ->
            Step(rest.first().target, rest.joinToString("\n\n") { it.body }.trim(), rest.last().complete)
        }
        return Script(kept, proposals, finished)
    }

    fun plain(raw: String, finished: Boolean = true): String =
        parse(raw, finished).steps.filter { it.body.isNotBlank() }.joinToString("\n\n") { it.body }
}
