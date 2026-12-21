package kr.penlens.domain

internal object MathText {
    enum class Kind { INLINE, DISPLAY }
    data class Math(val start: Int, val end: Int, val texStart: Int, val texEnd: Int, val kind: Kind)
    enum class Align { NONE, LEFT, CENTER, RIGHT }
    data class Cell(val start: Int, val end: Int)
    data class Row(val start: Int, val end: Int, val cells: List<Cell>, val delimiter: Boolean)
    data class Table(val start: Int, val end: Int, val rows: List<Row>, val align: List<Align>)
    data class Parsed(val math: List<Math>, val tables: List<Table>)

    fun parse(text: String): Parsed = scan(text.toCharArray(), 0, false)

    fun inlineMath(text: String, start: Int, end: Int): List<Math> =
        scan(text.toCharArray(start, end), start, true).math

    private class Line(val start: Int, val end: Int) {
        var blocked = false
        val pipes = mutableListOf<Int>()
        val math = mutableListOf<Math>()
    }

    private fun Char.space() = isWhitespace() || this == '\u0085'

    private fun scan(s: CharArray, base: Int, inlineOnly: Boolean): Parsed {
        val n = s.size
        val lines = mutableListOf<Line>()
        val code = BooleanArray(n)
        val close = IntArray(n) { -1 }
        var fenced = false
        var i = 0
        while (i < n) {
            val start = i
            while (i < n && s[i] != '\r' && s[i] != '\n') i++
            val line = Line(start, i)
            lines += line
            val fence = i - start >= 3 && (start..start + 2).all { s[it] == '`' }
            line.blocked = fenced || fence
            if (fence) fenced = !fenced
            if (i < n && s[i++] == '\r' && i < n && s[i] == '\n') i++
            if (line.blocked) {
                code.fill(true, start, i)
                continue
            }
            var j = start
            while (j < line.end) {
                if (s[j] == '\\' && j + 1 < line.end && s[j + 1] in "\\$|`") {
                    s[j + 1] = 'x'
                    j += 2
                } else j++
            }
            val ticks = mutableListOf<Pair<Int, Int>>()
            j = start
            while (j < line.end) {
                if (s[j++] != '`') continue
                val a = j - 1
                while (j < line.end && s[j] == '`') j++
                ticks += a to j - a
            }
            val next = mutableMapOf<Int, Int>()
            for ((a, width) in ticks.asReversed()) {
                close[a] = next.put(width, a) ?: -1
            }
            var until = start
            for ((a, width) in ticks) {
                if (a < until) continue
                val b = close[a]
                if (b < 0) continue
                until = b + width
                code.fill(true, a, until)
            }
        }

        val display = IntArray(n)
        var dollar = -1
        var bracket = -1
        for (p in n - 1 downTo 0) {
            close[p] = -1
            if (code[p]) { dollar = -1; bracket = -1; continue }
            if (p + 1 >= n) continue
            if (s[p] == '$' && s[p + 1] == '$') {
                close[p] = dollar
                dollar = p
            } else if (s[p] == '\\') {
                if (s[p + 1] == ']') bracket = p
                if (s[p + 1] == '[') close[p] = bracket
            }
        }
        i = 0
        while (i < n) {
            val b = close[i]
            if (b >= i + 2) {
                if ((i + 2 until b).any { !s[it].space() }) {
                    display[i] = b + 2
                    code.fill(true, i, b + 2)
                }
                i = b + 2
            } else i++
        }

        var displayEnd = 0
        for (line in lines) {
            if (line.blocked) continue
            line.blocked = line.start < displayEnd
            dollar = -1
            bracket = -1
            for (p in line.end - 1 downTo line.start) {
                close[p] = -1
                if (code[p]) { dollar = -1; bracket = -1; continue }
                if (s[p] == '$') {
                    if (p + 1 < line.end && !s[p + 1].space()) close[p] = dollar
                    if (p == line.start || s[p - 1].space()) dollar = -1
                    else if (p + 1 == line.end || !s[p + 1].isDigit()) dollar = p
                } else if (s[p] == '\\' && p + 1 < line.end) {
                    if (s[p + 1] == ')') bracket = p
                    if (s[p + 1] == '(') close[p] = bracket
                }
            }
            i = line.start
            while (i < line.end) {
                val width = if (s[i] == '$') 1 else 2
                val b = close[i]
                when {
                    display[i] > 0 -> {
                        line.blocked = true
                        displayEnd = display[i]
                        if (!inlineOnly) line.math += Math(i, display[i], i + 2, display[i] - 2, Kind.DISPLAY)
                        i = display[i]
                    }
                    code[i] -> i++
                    s[i] == '$' && i + 1 < line.end && s[i + 1] == '$' && !code[i + 1] -> i += 2
                    b > i + width -> {
                        line.math += Math(base + i, base + b + width, base + i + width, base + b, Kind.INLINE)
                        i = b + width
                    }
                    else -> {
                        if (s[i] == '|') line.pipes += i
                        i++
                    }
                }
            }
        }

        fun cells(line: Line): List<Cell> {
            val result = mutableListOf<Cell>()
            var a = line.start
            for (k in 0..line.pipes.size) {
                val p = line.pipes.getOrNull(k) ?: line.end
                var b = p
                while (a < b && s[a].space()) a++
                while (b > a && s[b - 1].space()) b--
                if (a < b || k > 0 && k < line.pipes.size) result += Cell(a, b)
                a = p + 1
            }
            return result
        }

        fun alignment(cell: Cell): Align? {
            var a = cell.start
            var b = cell.end
            val left = a < b && s[a] == ':'
            val right = a < b && s[b - 1] == ':'
            if (left) a++
            if (right) b--
            if (a >= b || (a until b).any { s[it] != '-' }) return null
            return when {
                left && right -> Align.CENTER
                left -> Align.LEFT
                right -> Align.RIGHT
                else -> Align.NONE
            }
        }

        val math = mutableListOf<Math>()
        val tables = mutableListOf<Table>()
        i = 0
        while (i < lines.size) {
            val line = lines[i]
            val delimiter = lines.getOrNull(i + 1)
            if (!inlineOnly && tables.size < 100 && !line.blocked && line.pipes.isNotEmpty() &&
                delimiter != null && !delimiter.blocked) {
                val header = cells(line)
                val rule = cells(delimiter)
                val align = rule.mapNotNull { alignment(it) }
                if (header.isNotEmpty() && header.size == rule.size && align.size == rule.size) {
                    val rows = mutableListOf(Row(line.start, line.end, header, false),
                        Row(delimiter.start, delimiter.end, rule, true))
                    i += 2
                    while (i < lines.size && !lines[i].blocked && lines[i].pipes.isNotEmpty()) {
                        val body = lines[i++]
                        rows += Row(body.start, body.end, cells(body).take(header.size), false)
                    }
                    tables += Table(line.start, rows.last().end, rows, align)
                    continue
                }
            }
            math += line.math.take(2000 - math.size)
            i++
        }
        return Parsed(math, tables)
    }
}
