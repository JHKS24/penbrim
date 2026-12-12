package kr.penlens.tutor

internal object TutorFake {
    @Volatile var on = false

    fun name(question: String, korean: Boolean = true): String {
        Thread.sleep(800)
        val words = kr.penlens.context.Quotes.question(question).trim().take(10)
        return (if (korean) "시험 이름 " else "Test name ") + words
    }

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
        say("그림처럼 글자 위치를 모르는 곳은 격자 칸으로 가리켜. 모양으로 보면 이래:\n\n$FAKE_SVG\n\n\$\$\\int_0^1 x^2\\,dx = \\tfrac{1}{3}\$\$",
            "Where no text position is known, the grid points. As a shape it looks like this:\n\n$FAKE_SVG\n\n\$\$\\int_0^1 x^2\\,dx = \\tfrac{1}{3}\$\$")
        append("@@ -\n")
        say("다음 단계는 직접 써 보고 [내 풀이 봐줘]를 눌러.", "Write the next step yourself, then tap Check my work.")
        append("@@ remember | topic\n")
        say("개발판 시험 기억 후보", "Development test memory proposal")
    }.trimEnd()

    private val FAKE_SVG = "```svg\n<svg viewBox=\"0 0 240 120\" xmlns=\"http://www.w3.org/2000/svg\">" +
        "<line x1=\"16\" y1=\"100\" x2=\"228\" y2=\"100\" stroke=\"#8A8F99\" stroke-width=\"1.5\"/>" +
        "<path d=\"M16 100 C 80 100 120 20 228 18\" fill=\"none\" stroke=\"#3A63C9\" stroke-width=\"3\"/>" +
        "<text x=\"222\" y=\"114\" font-size=\"13\" text-anchor=\"end\" fill=\"#4D5361\">x</text>" +
        "<text x=\"24\" y=\"30\" font-size=\"13\" fill=\"#4D5361\">y = x\u00B2</text></svg>\n```"

    fun chat(request: kr.penlens.provider.ChatRequest): kr.penlens.provider.ChatAnswer {
        val along = request.pictures.size + request.files.size + request.texts.size
        val text = "시험 답이에요. 질문: " + request.question.take(40) + "\n\n함께 온 첨부 " + along + "개를 받았어요." +
            "\n\n에너지는 \$E = mc^2\$ 이고 가격은 \\\$5 예요.\n\$\$\n\\frac{d^2x}{dt^2} + \\omega^2 x = 0\n\$\$\n" +
            "| 물질 | \$c_p\$ | 비고 |\n|---|:-:|--:|\n| 물 | 4.18 | 액체 |\n| 공기 | \$1.005\$ | 기체 |"
        for (piece in pieces(text, 6)) {
            if (request.stop?.isDone == true) break
            Thread.sleep(120)
            request.onPartial?.invoke(piece)
        }
        return kr.penlens.provider.ChatAnswer(listOf(text), null)
    }

    fun pieces(text: String, size: Int = 14): List<String> =
        (size until text.length step size).map { text.substring(0, it) } + text
}
