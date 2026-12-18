package kr.penlens.provider

import android.content.Context
import kr.penlens.domain.Provider
import kr.penlens.oauth.ChatGptOAuth
import kr.penlens.oauth.ChatGptSession
import kr.penlens.sync.*
import org.json.JSONObject
import org.json.JSONArray
import java.io.IOException
import java.security.MessageDigest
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
        ChatGptOAuth.sharedSession = { session, force -> adapter.latest(session, force) }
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

    private class Adapter(private val context: Context, private val credentials: Credentials) : AIShareLocal {
        private val lock = Any()
        private val executor = Executors.newSingleThreadExecutor { Thread(it, "penlens-ai-share").apply { isDaemon = true } }
        private var states = credentials.secret("ai-share-state")?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
        private var scope: String? = null
        private var values = emptyMap<String, AIShareFormat.Field>()
        private var mine = emptySet<String>()
        private var selected: String? = null
        private var applying = false
        @Volatile private var checked = 0L
        init {
            AIShareHooks.register(context.filesDir) { folder, scope -> bind(folder, scope) }
            kr.penlens.context.OpenAIConversationDeletions.register(context.filesDir) { retryDeletions() }
            retryDeletions()
        }
        private fun retryDeletions() { executor.execute {
            val key = credentials.secret("api.OPENAI") ?: return@execute
            ErrorLog.attempt("AIConnections.deleteConversations") { kr.penlens.context.OpenAIConversationDeletions(context.filesDir).retry { ModelApi.deleteConversation(key, it) } }
        } }
        override fun document() = synchronized(lock) { AIShareFormat.Document("태블릿", values) }
        override fun owned() = synchronized(lock) { mine }
        override fun secret() = synchronized(lock) { selected }
        private fun load(id: String) {
            val row = states.optJSONObject(id) ?: JSONObject()
            values = row.optJSONObject("document")?.let { AIShareFormat.document(it.toString().toByteArray()).values } ?: emptyMap()
            val owned = row.optJSONArray("owned") ?: JSONArray()
            mine = (0 until owned.length()).map { owned.getString(it) }.toSet()
            selected = row.optString("secret").takeIf(AIShareFormat::validSecret)
        }
        private fun persist() {
            states.put(scope ?: "unbound", JSONObject().put("document", document().json()).put("owned", JSONArray(mine.sorted())).put("secret", selected))
            credentials.setSecret("ai-share-state", states.toString())
        }
        fun changed(id: String) {
            if (id in listOf("drive.id", "drive.account", "drive.seal")) {
                synchronized(lock) {
                    if (id != "drive.seal") { if (scope != null) persist(); scope = null; load("unbound") }
                    checked = 0
                }
                schedule(); return
            }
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
                if (applying) return
                if (scope == null) load("unbound")
                val value = snapshot(field)
                val old = values[field]
                val proposed = AIShareFormat.Field(maxOf(System.currentTimeMillis(), (old?.updatedAt ?: 0) + 1), value == null, value)
                if (old != null && old.removed == proposed.removed && (old.value?.let(AIShareFormat::canonical) == value?.let(AIShareFormat::canonical))) return
                AIShareFormat.validate(field, proposed)
                values = values + (field to proposed); mine = mine + field
                credentials.setValue("ai-share-source.$field", "")
                persist()
            }
            kr.penlens.storage.NotebookChanges.wakeSync(context.filesDir)
            schedule()
        }
        private fun schedule() { executor.execute { runCatching { synchronize() } } }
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
        private fun apply(fields: Map<String, AIShareFormat.Field>, clear: Boolean = false) {
            applying = true
            try { for (field in AIShareFormat.fields) {
                val record = fields[field]
                if (record == null && !clear) continue
                val value = record?.value?.takeIf { !record.removed }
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
        override fun accept(document: AIShareFormat.Document, secret: String) = synchronized(lock) {
            for ((field, remote) in document.values) {
                val old = values[field]
                if (AIShareFormat.winner(old, remote) == remote && old != remote) {
                    values = values + (field to remote); mine = mine - field
                    credentials.setValue("ai-share-source.$field", document.device + "에서 가져옴")
                }
            }
            selected = secret; persist(); credentials.setSecret("ai-share-secret", secret); apply(values)
            checked = System.currentTimeMillis()
        }
        private fun bind(folder: RemoteFolder, id: String) {
            synchronized(lock) {
                if (scope != id) {
                    val first = credentials.value("ai-share-account").isEmpty()
                    val pending = states.optJSONObject("unbound")?.optJSONObject("document")?.let { AIShareFormat.document(it.toString().toByteArray()).values }.orEmpty()
                    scope = id; load(id)
                    if (first) for (field in AIShareFormat.fields) if (field !in values) {
                        val value = snapshot(field) ?: continue
                        if (field == "openaiKeepLength" && value == "days30" || field == "openaiStore" && value == false || field.startsWith("models.") && (value as JSONObject).getString("model").isEmpty()) continue
                        values = values + (field to AIShareFormat.Field(1, false, value)); mine = mine + field
                    }
                    values = AIShareFormat.merge(values, pending); mine = mine + pending.keys; states.remove("unbound")
                    credentials.setValue("ai-share-account", id); persist(); apply(values, true); checked = 0
                }
            }
            AIShareExchange(this).exchange(folder)
            checked = System.currentTimeMillis()
        }
        private fun synchronize() = SyncGate.run {
            val account = credentials.value("drive.id")
            if (account.isEmpty()) return@run
            val target = GoogleDriveTarget(GoogleDriveAuth(context).tokens(credentials.value("drive.account")),
                seal = DriveSeal.decode(credentials.secret("drive.seal")), accountId = account)
            val drive = DriveFolder(target)
            val id = MessageDigest.getInstance("SHA-256").digest("google-drive\n$account".toByteArray()).joinToString("") { "%02x".format(it) }
            drive.indexed(context.filesDir.resolve("sync-index/$id")); drive.objects(true)
            val ring = drive.get(Keyring.NAME, 65536)
            val folder = if (ring.code == 200) {
                val seal = target.seal ?: throw DriveLocked()
                if (Keyring.parse(ring.data).id != seal.id) throw DriveLocked()
                EncryptedFolder(drive, seal)
            } else { if (target.seal != null) throw DriveUnsealed(); drive }
            bind(folder, id)
        }
        private fun refresh(force: Boolean = false) {
            if (!force && System.currentTimeMillis() - checked < 600000) return
            runCatching { synchronize() }.onFailure { checked = System.currentTimeMillis() - 480000 }
        }
        fun prepare(config: ApiConfig): ApiConfig {
            refresh()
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
            refresh()
            if (provider == Provider.COMPATIBLE) return fallback
            if (provider != Provider.CHATGPT) return credentials.secret("api.${provider.name}") ?: throw CodedIOException(ErrorCode.CHT_549)
            val session = credentials.secret("chatgpt.session")?.let(ChatGptSession::fromJson) ?: throw CodedIOException(ErrorCode.CHT_097)
            if (session.expiresAtMillis - System.currentTimeMillis() > 60000) return session.accessToken
            return try { ChatGptOAuth().refresh(session).accessToken.also { credentials.setValue("chatgpt.relogin", "") } }
            catch (e: Exception) { credentials.setValue("chatgpt.relogin", "true"); throw e }
        }
        fun latest(previous: ChatGptSession, force: Boolean): ChatGptSession? {
            refresh(force)
            return credentials.secret("chatgpt.session")?.let(ChatGptSession::fromJson)?.takeIf { it.subject == previous.subject }
        }
        fun refreshed(previous: ChatGptSession, session: ChatGptSession) {
            synchronized(lock) {
                val stored = credentials.secret("chatgpt.session")?.let(ChatGptSession::fromJson)
                if (stored?.refreshToken != previous.refreshToken) throw kr.penlens.oauth.ChatGptOAuthException(ErrorCode.CHT_550.line())
                credentials.setSecret("chatgpt.session", session.toJson())
            }
            synchronize()
        }
    }
}
