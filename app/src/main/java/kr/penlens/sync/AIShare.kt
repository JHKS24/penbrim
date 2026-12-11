package kr.penlens.sync

import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal object AIShareFormat {
    const val SECRET = "penlens-ai-secret.json"
    const val CONNECTIONS = "penlens-ai-connections.json"
    const val LIMIT = 262144L
    val names = setOf(SECRET, CONNECTIONS)
    val fields = setOf("openai", "claude", "gemini", "chatgpt", "models.OPENAI", "models.CHATGPT", "models.CLAUDE", "models.GEMINI", "openaiStore", "openaiKeepLength")
    private val random = SecureRandom()
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
    fun secret(): String = buildString { repeat(16) { append(ALPHABET[random.nextInt(ALPHABET.length)]) } }
    fun validSecret(value: String) = value.matches(Regex("[A-Za-z0-9]{16}"))
    fun bad(): Nothing = throw IOException("AI 연결 정보를 읽지 못했어요.")
    fun parse(bytes: ByteArray): JSONObject {
        if (bytes.isEmpty() || bytes.size > LIMIT) bad()
        return try { JSONObject(bytes.toString(Charsets.UTF_8)) } catch (_: Exception) { bad() }
    }
    fun canonical(value: Any): String = when (value) {
        is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",", "{", "}") { JSONObject.quote(it) + ":" + canonical(value.get(it)) }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
        is String -> JSONObject.quote(value)
        is Boolean -> value.toString()
        is Int, is Long -> value.toString()
        JSONObject.NULL -> "null"
        else -> bad()
    }
    fun bytes(value: JSONObject) = canonical(value).toByteArray(Charsets.UTF_8)
    fun integer(value: Any?): Long {
        if (value !is Int && value !is Long) bad()
        return (value as Number).toLong().also { if (it !in 1..9007199254740991L) bad() }
    }
    class Field(val updatedAt: Long, val removed: Boolean, val value: Any? = null) {
        fun json() = JSONObject().put("updatedAt", updatedAt).put("removed", removed).apply { if (!removed) put("value", value) }
        override fun toString() = "AI connection field"
        override fun equals(other: Any?) = other is Field && canonical(json()) == canonical(other.json())
        override fun hashCode() = canonical(json()).hashCode()
    }
    class Document(val device: String, val values: Map<String, Field>) {
        fun json(): JSONObject {
            val root = JSONObject().put("updatedAt", values.values.maxOfOrNull { it.updatedAt } ?: 1).put("device", device)
            val models = JSONObject()
            values.toSortedMap().forEach { (key, field) ->
                if (key.startsWith("models.")) models.put(key.substringAfter('.'), field.json()) else root.put(key, field.json())
            }
            root.put("models", models)
            return root
        }
        override fun toString() = "AI connections"
    }
    fun document(bytes: ByteArray): Document {
        val root = parse(bytes)
        integer(root.get("updatedAt"))
        val device = root.opt("device") as? String ?: bad()
        if (device.isBlank() || device.length > 80 || device.any { it.isISOControl() }) bad()
        val values = linkedMapOf<String, Field>()
        for (key in fields) {
            val raw = if (key.startsWith("models.")) root.optJSONObject("models")?.opt(key.substringAfter('.')) else root.opt(key)
            if (raw == null) continue
            val obj = raw as? JSONObject ?: bad()
            val removed = obj.opt("removed") as? Boolean ?: bad()
            val field = Field(integer(obj.get("updatedAt")), removed, if (removed) null else obj.opt("value") ?: bad())
            if (removed && obj.has("value")) bad()
            validate(key, field)
            values[key] = field
        }
        return Document(device, values)
    }
    fun validate(key: String, field: Field) {
        integer(field.updatedAt)
        if (key !in fields) bad()
        if (field.removed) return
        val value = field.value
        when (key) {
            "openai", "claude", "gemini" -> if (value !is String || value.length !in 8..600 || value.any { it.isWhitespace() || it.isISOControl() }) bad()
            "openaiStore" -> if (value !is Boolean) bad()
            "openaiKeepLength" -> if (value !in setOf("days30", "untilDeleted")) bad()
            "chatgpt" -> {
                val obj = value as? JSONObject ?: bad()
                for (name in listOf("access_token", "refresh_token", "id_token")) {
                    val token = obj.opt(name) as? String ?: bad()
                    if (token.isEmpty() || token.length > 32768 || token.any { it.code !in 33..126 }) bad()
                }
                integer(obj.get("expires_at"))
                if (!obj.optString("client_id").matches(Regex("oaiapp_[A-Za-z0-9_-]{6,256}")) ||
                    !obj.optString("host_id").matches(Regex("urn:uuid:[a-fA-F0-9-]{36}")) || obj.optString("sub").isBlank()) bad()
                val scopes = obj.optString("scope").split(Regex("\\s+")).toSet()
                if (!scopes.containsAll(listOf("resource.invoke", "chatgpt.tokens.use.direct"))) bad()
            }
            else -> {
                val obj = value as? JSONObject ?: bad()
                val model = obj.opt("model") as? String ?: bad()
                val effort = obj.opt("effort") as? String ?: bad()
                if (model.isNotEmpty() && (!model.matches(Regex("[A-Za-z0-9._:-]{1,150}")) || model in listOf(".", ".."))) bad()
                if (effort !in listOf("auto", "none", "minimal", "low", "medium", "high", "xhigh", "max")) bad()
            }
        }
    }
    fun winner(a: Field?, b: Field): Field {
        if (a == null || b.updatedAt > a.updatedAt) return b
        if (a.updatedAt > b.updatedAt) return a
        if (a.removed != b.removed) return if (b.removed) b else a
        return if (compareUnsigned(order(b), order(a)) > 0) b else a
    }
    private fun order(field: Field) = canonical(field.json()).replace("\\/", "/").toByteArray(Charsets.UTF_8)
    private fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val d = (a[i].toInt() and 0xff) - (b[i].toInt() and 0xff)
            if (d != 0) return d
        }
        return a.size - b.size
    }
    fun merge(a: Map<String, Field>, b: Map<String, Field>) = a.toMutableMap().apply { b.forEach { (key, field) -> this[key] = winner(this[key], field) } }.toMap()
    fun encrypt(plain: ByteArray, secret: String, nonce: ByteArray = ByteArray(12).also(random::nextBytes)): ByteArray {
        if (!validSecret(secret) || nonce.size != 12 || plain.size > LIMIT - 256) bad()
        val key = SyncCrypto.hkdf(secret.toByteArray(Charsets.UTF_8), "penlens-ai-share-v1".toByteArray(Charsets.UTF_8), "connections")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD("penlens-ai-connections-v1".toByteArray(Charsets.UTF_8))
        return bytes(JSONObject().put("version", 1).put("nonce", Base64.getEncoder().encodeToString(nonce))
            .put("data", Base64.getEncoder().encodeToString(cipher.doFinal(plain))))
    }
    fun decrypt(envelope: ByteArray, secret: String): ByteArray {
        try {
            if (!validSecret(secret)) bad()
            val obj = parse(envelope)
            if (obj.opt("version") != 1) bad()
            val nonce = Base64.getDecoder().decode(obj.getString("nonce")); if (nonce.size != 12) bad()
            val encrypted = Base64.getDecoder().decode(obj.getString("data")); if (encrypted.size < 16) bad()
            val key = SyncCrypto.hkdf(secret.toByteArray(Charsets.UTF_8), "penlens-ai-share-v1".toByteArray(Charsets.UTF_8), "connections")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD("penlens-ai-connections-v1".toByteArray(Charsets.UTF_8))
            return cipher.doFinal(encrypted)
        } catch (_: Exception) { throw IOException("공유 AI 연결의 암호화를 확인하지 못했어요.") }
    }
}

internal interface AIShareLocal {
    fun document(): AIShareFormat.Document
    fun owned(): Set<String>
    fun secret(): String?
    fun accept(document: AIShareFormat.Document, secret: String)
}

internal class AIShareExchange(private val local: AIShareLocal, private val now: () -> Long = System::currentTimeMillis) {
    fun exchange(folder: RemoteFolder) {
        for (attempt in 0 until 5) {
            folder.ensureMode()
            fun records(name: String): List<Pair<RemoteFolder.ObjectInfo, ByteArray>> {
                val objects = folder.objects(true)
                if (objects != null) return objects.filter { it.name == folder.remoteName(name) }
                    .sortedWith(compareBy({ it.created }, { it.id })).map { item ->
                        val reply = folder.getObject(item, AIShareFormat.LIMIT)
                        if (reply.code != 200) throw IOException("공유 AI 연결이 바뀌었어요. 다시 시도해 주세요.")
                        item to reply.data
                    }
                val reply = folder.get(name, AIShareFormat.LIMIT)
                return if (reply.code == 404) emptyList() else listOf(RemoteFolder.ObjectInfo(folder.remoteName(name), reply.tag ?: name, reply.tag, reply.data.size.toLong()) to reply.data)
            }
            var secrets = records(AIShareFormat.SECRET)
            if (secrets.isEmpty()) {
                if (local.owned().none { it in setOf("openai", "claude", "chatgpt") && local.document().values[it]?.removed == false }) return
                val candidate = local.secret()?.takeIf(AIShareFormat::validSecret) ?: AIShareFormat.secret()
                val body = AIShareFormat.bytes(JSONObject().put("version", 1).put("secret", candidate).put("createdAt", now()))
                folder.putIndex(AIShareFormat.SECRET, body, null)
                secrets = records(AIShareFormat.SECRET)
                if (secrets.isEmpty()) continue
            }
            val candidates = secrets.map { (_, bytes) ->
                val obj = AIShareFormat.parse(bytes)
                if (obj.opt("version") != 1) AIShareFormat.bad()
                AIShareFormat.integer(obj.get("createdAt"))
                obj.getString("secret").also { if (!AIShareFormat.validSecret(it)) AIShareFormat.bad() }
            }
            val selected = candidates.first()
            val decryptors = (candidates + listOfNotNull(local.secret())).distinct()
            val connections = records(AIShareFormat.CONNECTIONS)
            var remote = emptyMap<String, AIShareFormat.Field>()
            var device = local.document().device
            for ((_, envelope) in connections) {
                val decoded = decryptors.firstNotNullOfOrNull { secret -> runCatching { AIShareFormat.document(AIShareFormat.decrypt(envelope, secret)) }.getOrNull() }
                    ?: throw IOException("공유 AI 연결의 암호화를 확인하지 못했어요.")
                remote = AIShareFormat.merge(remote, decoded.values); device = decoded.device
            }
            val owned = local.document().values.filterKeys { it in local.owned() }
            val combined = AIShareFormat.merge(remote, owned)
            val needsWrite = combined != remote || connections.size > 1 || secrets.size > 1 ||
                (connections.isNotEmpty() && runCatching { AIShareFormat.decrypt(connections.first().second, selected) }.isFailure)
            if (needsWrite && combined.isNotEmpty()) {
                val document = AIShareFormat.Document(local.document().device, combined)
                folder.ensureMode()
                if (folder.putIndex(AIShareFormat.CONNECTIONS, AIShareFormat.encrypt(AIShareFormat.bytes(document.json()), selected), connections.firstOrNull()?.first?.tag) == 412) continue
                val confirmed = records(AIShareFormat.CONNECTIONS)
                val first = confirmed.firstOrNull() ?: continue
                val check = runCatching { AIShareFormat.document(AIShareFormat.decrypt(first.second, selected)) }.getOrNull() ?: continue
                if (AIShareFormat.merge(check.values, combined) != check.values) continue
                if (confirmed.drop(1).any { duplicate -> connections.none { it.first.id == duplicate.first.id && it.first.tag == duplicate.first.tag && it.second.contentEquals(duplicate.second) } }) continue
                if (records(AIShareFormat.SECRET).map { it.first } != secrets.map { it.first }) continue
                local.accept(check, selected)
                confirmed.drop(1).forEach { folder.deleteObject(it.first) }
            } else local.accept(AIShareFormat.Document(device, remote), selected)
            secrets.drop(1).forEach { folder.deleteObject(it.first) }
            return
        }
        throw IOException("다른 기기가 AI 연결을 바꾸고 있어요. 잠시 뒤 다시 시도해 주세요.")
    }
}

internal object AIShareHooks {
    private val callbacks = ConcurrentHashMap<String, (RemoteFolder, String) -> Unit>()
    fun register(root: File, callback: (RemoteFolder, String) -> Unit) { callbacks[root.canonicalPath] = callback }
    fun exchange(root: File, folder: RemoteFolder, scope: String) { callbacks[root.canonicalPath]?.invoke(folder, scope) }
    fun migrate(source: RemoteFolder, destination: RemoteFolder): List<String> {
        fun records(folder: RemoteFolder, name: String): List<Pair<RemoteFolder.ObjectInfo, ByteArray>> {
            val inventory = folder.objects(true)
            if (inventory != null) return inventory.filter { it.name == folder.remoteName(name) }
                .sortedWith(compareBy({ it.created }, { it.id })).map { it to folder.getObject(it, AIShareFormat.LIMIT).data }
            val value = folder.get(name, AIShareFormat.LIMIT)
            return if (value.code == 404) emptyList() else listOf(RemoteFolder.ObjectInfo(folder.remoteName(name), name, value.tag, value.data.size.toLong()) to value.data)
        }
        val oldSecrets = records(source, AIShareFormat.SECRET)
        if (oldSecrets.isEmpty()) return emptyList()
        val newSecrets = records(destination, AIShareFormat.SECRET)
        val all = (oldSecrets + newSecrets).sortedWith(compareBy({ it.first.created }, { it.first.id }))
        val candidates = all.map { (_, bytes) ->
            val value = AIShareFormat.parse(bytes)
            if (value.opt("version") != 1) AIShareFormat.bad()
            value.getString("secret").also { if (!AIShareFormat.validSecret(it)) AIShareFormat.bad() }
        }
        val selected = candidates.first()
        var fields = emptyMap<String, AIShareFormat.Field>()
        val oldConnections = records(source, AIShareFormat.CONNECTIONS)
        val newConnections = records(destination, AIShareFormat.CONNECTIONS)
        for ((_, bytes) in oldConnections + newConnections) {
            val doc = candidates.firstNotNullOfOrNull { key -> runCatching { AIShareFormat.document(AIShareFormat.decrypt(bytes, key)) }.getOrNull() } ?: AIShareFormat.bad()
            fields = AIShareFormat.merge(fields, doc.values)
        }
        if (fields.isNotEmpty()) {
            val merged = AIShareFormat.Document("태블릿", fields)
            val body = AIShareFormat.encrypt(AIShareFormat.bytes(merged.json()), selected)
            if (destination.putIndex(AIShareFormat.CONNECTIONS, body, newConnections.firstOrNull()?.first?.tag) == 412)
                throw IOException("AI 연결이 바뀌었어요. 다시 시도해 주세요.")
            if (AIShareFormat.document(AIShareFormat.decrypt(destination.get(AIShareFormat.CONNECTIONS, AIShareFormat.LIMIT).data, selected)).values != fields) AIShareFormat.bad()
        }
        if (destination.putIndex(AIShareFormat.SECRET, all.first().second, newSecrets.firstOrNull()?.first?.tag) == 412)
            throw IOException("AI 연결이 바뀌었어요. 다시 시도해 주세요.")
        if (!destination.get(AIShareFormat.SECRET, AIShareFormat.LIMIT).data.contentEquals(all.first().second)) AIShareFormat.bad()
        return AIShareFormat.names.toList()
    }
}
