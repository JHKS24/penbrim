package kr.penlens.sync

import org.json.JSONObject
import org.json.JSONArray
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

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
    fun bad(): Nothing = throw CodedIOException(ErrorCode.CHT_005)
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
                if (effort.isBlank()) bad()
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
        } catch (_: Exception) { throw CodedIOException(ErrorCode.CHT_006) }
    }
}
