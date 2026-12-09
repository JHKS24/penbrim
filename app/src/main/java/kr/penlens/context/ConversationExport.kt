package kr.penlens.context

import java.time.Instant

internal enum class ConversationExport(val ext: String, val mime: String, val label: String) {
    MARKDOWN("md", "text/markdown", "Markdown (.md)"), TEXT("txt", "text/plain", "텍스트 (.txt)"), JSON("json", "application/json", "JSON (.json)");

    fun encode(chat: Conversation): ByteArray {
        if (this == JSON) {
            val space = ConversationSpace(chat.id, listOf(chat.copy(name = chat.title)), emptyList())
            return ConversationWire.encode(ConversationWire.stable(space))
        }
        val markdown = this == MARKDOWN
        return buildString {
            if (markdown) append("# ")
            appendLine(chat.title)
            for (turn in chat.turns) {
                appendLine()
                if (markdown) append("## ")
                appendLine("질문")
                appendLine(turn.question)
                appendLine()
                if (markdown) append("## ")
                appendLine("답변")
                appendLine(turn.answer)
                val meta = listOfNotNull(turn.createdAt?.let { Instant.ofEpochMilli(it).toString() },
                    turn.by.takeIf(String::isNotBlank), turn.sourceNoteId?.let { "원본 노트 $it" }, turn.pageSlot?.let { "원본 쪽 슬롯 $it" }, turn.status, turn.error,
                    turn.replyTo?.let { "이전 질문 $it" }, turn.revisionOf?.let { "재생성 원본 $it" })
                if (meta.isNotEmpty()) { appendLine(); appendLine(meta.joinToString(" · ")) }
                if (turn.context.isNotEmpty()) {
                    appendLine()
                    if (markdown) append("### ")
                    appendLine("전송한 글 문맥")
                    appendLine(turn.context)
                }
            }
        }.toByteArray()
    }
}
