package kr.penlens.provider

import android.content.Context
import kr.penlens.domain.Provider
import kr.penlens.oauth.ChatGptOAuth
import kr.penlens.oauth.ChatGptSession
import kr.penlens.sync.*
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode
import kr.penlens.error.line
import kr.penlens.error.ErrorLog

internal object AIConnections {
    private val adapters = ConcurrentHashMap<String, Adapter>()
    @Volatile private var current: Adapter? = null
    fun install(context: Context, credentials: Credentials) {
        val adapter = adapters.computeIfAbsent(context.filesDir.canonicalPath) { Adapter(context, credentials) }
        current = adapter
        ChatGptOAuth.sharedSession = { session, _ -> adapter.latest(session) }
        ChatGptOAuth.onRefreshed = { previous, session -> adapter.refreshed(previous, session) }
    }
    fun changed(context: Context, id: String) { adapters[context.filesDir.canonicalPath]?.changed(id) }
    fun prepare(config: ApiConfig): ApiConfig = current?.prepare(config) ?: config
    fun authorization(provider: Provider, fallback: String): String = current?.authorization(provider, fallback) ?: fallback

    fun openAIKeepLength(credentials: Credentials): String = credentials.value("chain.OPENAI.keepLength", "days30")
    fun setOpenAIKeepLength(credentials: Credentials, value: String) {
        require(value in setOf("days30", "untilDeleted"))
        credentials.setValue("chain.OPENAI.keepLength", value)
    }

    fun approved(peer: String) = current?.approved(peer) == true
    fun allow(peer: String) = checkNotNull(current).allow(peer)
    fun stopSharing() { current?.stopSharing() }
    fun outgoing(peer: String): JSONObject? = current?.outgoing(peer)
    fun accept(peer: String, data: ByteArray) { current?.accept(peer, data) }

    private class Adapter(private val context: Context, private val credentials: Credentials) {
        private val lock = Any()
        private val executor = Executors.newSingleThreadExecutor { Thread(it, "penlens-ai-deletions").apply { isDaemon = true } }
        private var peer = credentials.value("ai-share-approved-peer-v2")
        private var values = if (peer.isEmpty()) emptyMap() else credentials.secret("ai-share-direct-v2")
            ?.let { AIShareFormat.document(it.toByteArray()).values }.orEmpty()
        private var applying = false
        init {
            kr.penlens.context.OpenAIConversationDeletions.register(context.filesDir) { retryDeletions() }
            retryDeletions()
        }
        private fun retryDeletions() { executor.execute {
            val key = credentials.secret("api.OPENAI") ?: return@execute
            ErrorLog.attempt("AIConnections.deleteConversations") { kr.penlens.context.OpenAIConversationDeletions(context.filesDir).retry { ModelApi.deleteConversation(key, it) } }
        } }
        fun approved(id: String) = synchronized(lock) { id.isNotEmpty() && peer == id }
        private fun document() = AIShareFormat.Document("태블릿", values).json()
        fun outgoing(id: String) = synchronized(lock) { if (approved(id)) document() else null }
        private fun persist() = credentials.setSecret("ai-share-direct-v2", document().toString())
        fun allow(id: String) = synchronized(lock) {
            if (approved(id)) return@synchronized
            values = AIShareFormat.fields.mapNotNull { field ->
                val value = snapshot(field) ?: return@mapNotNull null
                if (field == "openaiKeepLength" && value == "days30" || field == "openaiStore" && value == false ||
                    field.startsWith("models.") && (value as JSONObject).getString("model").isEmpty()) return@mapNotNull null
                field to AIShareFormat.Field(1, false, value)
            }.toMap()
            persist()
            credentials.setValue("ai-share-approved-peer-v2", id)
            peer = id
        }
        fun stopSharing() = synchronized(lock) {
            credentials.setValue("ai-share-approved-peer-v2", "")
            peer = ""
            values = emptyMap()
            credentials.forgetSecret("ai-share-direct-v2")
        }
        fun changed(id: String) {
            val field = when {
                id == "api.OPENAI" -> "openai"
                id == "api.CLAUDE" -> "claude"
                id == "api.GEMINI" -> "gemini"
                id == "chatgpt.session" -> "chatgpt"
                id == "chain.OPENAI" -> "openaiStore"
                id == "chain.OPENAI.keepLength" -> "openaiKeepLength"
                id.startsWith("model.") || id.startsWith("auto_model.") || id.startsWith("effort.") -> "models." + id.substringAfter('.').substringBefore('.')
                else -> return
            }
            if (field !in AIShareFormat.fields) return
            synchronized(lock) {
                if (applying || peer.isEmpty()) return
                val value = snapshot(field)
                val old = values[field]
                val proposed = AIShareFormat.Field(maxOf(System.currentTimeMillis(), (old?.updatedAt ?: 0) + 1), value == null, value)
                if (old != null && old.removed == proposed.removed && (old.value?.let(AIShareFormat::canonical) == value?.let(AIShareFormat::canonical))) return
                AIShareFormat.validate(field, proposed)
                values = values + (field to proposed)
                credentials.setValue("ai-share-source.$field", "")
                persist()
            }
            kr.penlens.storage.NotebookChanges.wakeSync(context.filesDir)
        }
        private fun snapshot(field: String): Any? = when (field) {
            "openai" -> credentials.secret("api.OPENAI")
            "claude" -> credentials.secret("api.CLAUDE")
            "gemini" -> credentials.secret("api.GEMINI")
            "chatgpt" -> credentials.secret("chatgpt.session")?.let(::JSONObject)
            "openaiStore" -> credentials.value("chain.OPENAI") == "server"
            "openaiKeepLength" -> openAIKeepLength(credentials)
            else -> {
                val provider = field.substringAfter('.')
                val model = credentials.value("model.$provider")
                JSONObject().put("model", model).put("effort", credentials.value("effort.$provider.$model", "auto"))
            }
        }
        private fun apply(fields: Map<String, AIShareFormat.Field>) {
            applying = true
            try { for (field in AIShareFormat.fields) {
                val record = fields[field] ?: continue
                val value = record.value?.takeIf { !record.removed }
                when (field) {
                    "openai", "claude", "gemini", "chatgpt" -> {
                        val id = when (field) { "openai" -> "api.OPENAI"; "claude" -> "api.CLAUDE"; "gemini" -> "api.GEMINI"; else -> "chatgpt.session" }
                        if (value == null) credentials.forgetSecret(id) else credentials.setSecret(id, if (value is JSONObject) value.toString() else value as String)
                    }
                    "openaiStore" -> credentials.setValue("chain.OPENAI", if (value == true) "server" else "")
                    "openaiKeepLength" -> credentials.setValue("chain.OPENAI.keepLength", value as? String ?: "days30")
                    else -> {
                        val provider = field.substringAfter('.'); val obj = value as? JSONObject
                        val model = obj?.getString("model") ?: ""
                        credentials.setValue("model.$provider", model); credentials.setValue("auto_model.$provider", "false")
                        credentials.setValue("effort.$provider.$model", obj?.getString("effort") ?: "auto")
                    }
                }
            } } finally { applying = false }
        }
        fun accept(id: String, data: ByteArray) = synchronized(lock) {
            if (!approved(id)) return@synchronized
            val merged = AIShareFormat.merge(values, AIShareFormat.document(data).values)
            val changed = merged.filter { (key, value) -> values[key] != value }
            if (changed.isEmpty()) return@synchronized
            apply(changed)
            for (field in changed.keys) credentials.setValue("ai-share-source.$field", "Mac에서 가져옴")
            values = merged
            persist()
        }
        fun prepare(config: ApiConfig): ApiConfig {
            if (config.provider == Provider.OPENAI) retryDeletions()
            val provider = config.provider.name
            val model = if (config.pinned) config.model else credentials.value("model.$provider").ifBlank { config.model }
            if (config.provider == Provider.COMPATIBLE) {
                val (id, _) = OtherApis.split(model) ?: throw CodedIOException(ErrorCode.CHT_547)
                val api = OtherApis.find(credentials, id) ?: throw CodedIOException(ErrorCode.CHT_548)
                return config.copy(key = OtherApis.key(credentials, id), model = model, effort = "auto", baseUrl = api.baseUrl)
            }
            return config.copy(key = authorization(config.provider, config.key), model = model,
                effort = credentials.value("effort.$provider.$model", config.effort))
        }
        fun authorization(provider: Provider, fallback: String): String {
            if (provider == Provider.COMPATIBLE) return fallback
            if (provider != Provider.CHATGPT) return credentials.secret("api.${provider.name}") ?: throw CodedIOException(ErrorCode.CHT_549)
            val session = credentials.secret("chatgpt.session")?.let(ChatGptSession::fromJson) ?: throw CodedIOException(ErrorCode.CHT_097)
            if (session.expiresAtMillis - System.currentTimeMillis() > 60000) return session.accessToken
            return try { ChatGptOAuth().refresh(session).accessToken.also { credentials.setValue("chatgpt.relogin", "") } }
            catch (e: Exception) { credentials.setValue("chatgpt.relogin", "true"); throw e }
        }
        fun latest(previous: ChatGptSession): ChatGptSession? {
            return credentials.secret("chatgpt.session")?.let(ChatGptSession::fromJson)?.takeIf { it.subject == previous.subject }
        }
        fun refreshed(previous: ChatGptSession, session: ChatGptSession) {
            synchronized(lock) {
                val stored = credentials.secret("chatgpt.session")?.let(ChatGptSession::fromJson)
                if (stored?.refreshToken != previous.refreshToken) throw kr.penlens.oauth.ChatGptOAuthException(ErrorCode.CHT_550.line())
                credentials.setSecret("chatgpt.session", session.toJson())
            }
        }
    }
}
