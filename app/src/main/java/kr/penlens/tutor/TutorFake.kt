package kr.penlens.tutor

internal object TutorFake {
    @Volatile var on = false

    fun script(anchors: PageAnchors, korean: Boolean = true): String = buildString {
        fun say(ko: String, en: String) = append(if (korean) ko else en).append('\n')
        val line = anchors.printed.firstOrNull { it.text.length >= 4 }
        if (line != null) {
            val word = line.text.split(Regex("\\s+")).firstOrNull { it.length >= 2 }
            append("@@ ").append(line.id).append(word?.let { " | $it" } ?: "").append('\n')
            say("(개발판 시험 응답) 이 줄부터 볼게. 식은 그대로 보여야 해: \$\\frac{\\beta}{\\theta} \\le \\nabla \\rho\$, 그리고 \$a < b\$ & \$c > d\$.",
                "(Development test answer) Start with this line. Math must show as written: \$\\frac{\\beta}{\\theta} \\le \\nabla \\rho\$, and \$a < b\$ & \$c > d\$.")
        }
        anchors.written.firstOrNull()?.let { h ->
            append("@@ ").append(h.id).append('\n')
            say("여기가 네가 쓴 줄이야. 이 줄에서 무엇을 했는지 먼저 말해 볼래?", "This is a line you wrote. Can you say what you did here first?")
        }
        val g = anchors.grid
        val mid = g.column(maxOf(0, g.columns / 2 - 1)) + maxOf(1, g.rows / 2) + "-" +
            g.column(minOf(g.columns - 1, g.columns / 2)) + minOf(g.rows, g.rows / 2 + 1)
        append("@@ G:").append(mid).append('\n')
        say("그림처럼 글자 위치를 모르는 곳은 격자 칸으로 가리켜.\n\n\$\$\\int_0^1 x^2\\,dx = \\tfrac{1}{3}\$\$",
            "Where no text position is known, the grid points.\n\n\$\$\\int_0^1 x^2\\,dx = \\tfrac{1}{3}\$\$")
        append("@@ -\n")
        say("다음 단계는 직접 써 보고 [내 풀이 봐줘]를 눌러.", "Write the next step yourself, then tap Check my work.")
        append("@@ remember | topic\n")
        say("개발판 시험 기억 후보", "Development test memory proposal")
    }.trimEnd()

    fun pieces(text: String, size: Int = 14): List<String> =
        (size until text.length step size).map { text.substring(0, it) } + text
}
