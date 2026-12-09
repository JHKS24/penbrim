package kr.penlens.domain

object NaturalOrder : Comparator<String> {
    private val chunk = Regex("\\d+|\\D+")

    override fun compare(a: String, b: String): Int {
        val x = chunk.findAll(a).map { it.value }.toList()
        val y = chunk.findAll(b).map { it.value }.toList()
        for (i in 0 until minOf(x.size, y.size)) {
            val p = x[i]; val q = y[i]
            val byChunk = if (p[0].isDigit() && q[0].isDigit()) {
                val m = p.trimStart('0'); val n = q.trimStart('0')
                if (m.length != n.length) m.length - n.length else m.compareTo(n)
            } else p.compareTo(q, ignoreCase = true)
            if (byChunk != 0) return byChunk
        }
        return (x.size - y.size).takeIf { it != 0 } ?: a.compareTo(b)
    }
}
