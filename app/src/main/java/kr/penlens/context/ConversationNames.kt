package kr.penlens.context

internal object ConversationNames {
    fun firstAnswer(chat: Conversation, completed: String, on: Boolean): Turn? {
        if (!on || !stockName(chat.id, chat.name)) return null
        return chat.turns.firstOrNull { it.answer.isNotEmpty() && (it.status == null || it.status == "complete") }
            ?.takeIf { it.id == completed }
    }

    fun stockName(id: String, name: String) = name.isEmpty() || name == "새 대화" || (id == "first" && name == "기본 대화")
}
