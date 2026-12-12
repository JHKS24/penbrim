package kr.penlens.context

internal object ConversationHistory {
    const val BLOCK = 10
    private const val HEADING = "이 대화의 앞부분을 짧게 줄인 내용입니다."
    private const val ACK = "앞 대화의 내용을 참고하겠습니다."
    fun budget(window: Int?): Int = (window?.takeIf { it > 0 }?.let { it.toLong() * 2 / 5 } ?: 64000L)
        .coerceIn(32000L, 400000L).toInt()

    fun tokens(text: String): Int {
        val ascii = text.count { it.code < 128 }
        return (ascii + 3) / 4 + text.length - ascii
    }
    fun cost(turn: Turn) = tokens(turn.question) + tokens(turn.answer) + tokens(turn.context)
    fun select(turns: List<Turn>, window: Int? = null): List<Turn> {
        val cut = turns.map { it.copy(question = it.question.take(ConversationStore.QUESTION_LIMIT),
            answer = it.answer.take(11000), context = it.context.take(ConversationStore.CONTEXT_LIMIT)) }
        if (cut.isEmpty()) return cut
        val budget = budget(window)
        var start = 0
        var size = cut.sumOf(::cost)
        fun digest(): Turn? {
            if (start == 0) return null
            val lines = cut.take(start).map { it.question.take(200).replace('\n', ' ').replace('\r', ' ') + " / " +
                it.answer.take(300).replace('\n', ' ').replace('\r', ' ') }
            var from = 0
            while (true) {
                val turn = Turn(HEADING + "\n" + lines.drop(from).joinToString("\n"), ACK)
                if (cost(turn) <= budget / 5 && turn.question.length <= ConversationStore.QUESTION_LIMIT) return turn
                from = (from + BLOCK).coerceAtMost(lines.size)
            }
        }
        while (start < cut.lastIndex && size + (digest()?.let(::cost) ?: 0) > budget) {
            val next = (start + BLOCK).coerceAtMost(cut.lastIndex)
            size -= cut.subList(start, next).sumOf(::cost)
            start = next
        }
        return listOfNotNull(digest()) + cut.drop(start)
    }
}
