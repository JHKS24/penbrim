package kr.penlens.provider

import kr.penlens.context.ConversationStore
import kr.penlens.domain.Provider

internal object OpenAIChatThreads {
    fun converse(config: ApiConfig, request: ChatRequest, credentials: Credentials, store: ConversationStore,
                 scope: String, thread: String): ChatAnswer {
        val prepared = AIConnections.prepare(config)
        val safe = request.copy(allowServerStore = request.allowServerStore && !store.hasHeldTutorTurns(scope, thread))
        val durable = safe.allowServerStore && prepared.provider == Provider.OPENAI && credentials.value("chain.OPENAI") == "server" &&
            AIConnections.openAIKeepLength(credentials) == "untilDeleted"
        if (!durable) return ModelApi.converse(prepared, safe)
        val chat = store.read(scope).conversations.first { it.id == thread }
        val last = chat.turns.lastOrNull { it.answer.isNotEmpty() && (it.status == null || it.status == "complete") }
        val material = kr.penlens.sync.DeltaFormat.hash((request.context.orEmpty() + "\u0000" + request.imageJpeg.orEmpty()).toByteArray(Charsets.UTF_8))
        val answer = ModelApi.converse(prepared, safe.copy(keepOnServer = true, untilDeleted = true, previous = null,
            conversationId = chat.openaiConversation, conversationHasHistory = chat.openaiConversation != null,
            materialUnchanged = chat.openaiConversation != null && chat.openaiMaterial == material,
            pdfUnchanged = chat.openaiConversation != null && last?.pdf == request.pdf?.digest.orEmpty(),
            onConversationChanged = { store.setOpenAIConversation(scope, thread, it) }))
        store.setOpenAIMaterial(scope, thread, material)
        return answer
    }
}
