package kr.penlens.assist

import java.net.URI
import kr.penlens.error.ErrorCode
import kr.penlens.error.requireCoded
import kr.penlens.provider.Credentials
import kr.penlens.provider.OtherApis
import org.json.JSONObject

internal class TranscriptionTarget private constructor(
    val engine: String, val address: String, val model: String, val key: String, val peer: MacPeer? = null,
) {
    val name get() = when (engine) {
        "openai" -> "OpenAI"
        "groq" -> "Groq"
        "mac" -> "Mac"
        else -> URI(address).host
    }
    val local = engine == "mac" || engine == "local"
    val ready get() = when (engine) {
        "openai" -> AudioTranscription.validKey(key)
        "mac" -> peer != null
        else -> local || key.isNotEmpty()
    }
    val destination get() = if (peer == null) "$name ($model)" else "Mac ($address)"
    val consentId get() = listOf(engine, address, model, peer?.pin.orEmpty()).joinToString("|")

    companion object {
        const val GROQ = "https://api.groq.com/openai/v1"
        const val WHISPER = "whisper-large-v3-turbo"

        fun openAi(key: String) = TranscriptionTarget("openai", "https://api.openai.com/v1/audio/transcriptions", AudioTranscription.MODEL, key.trim())

        fun server(base: String, model: String, key: String): TranscriptionTarget {
            val url = OtherApis.address(base).removeSuffix("/audio/transcriptions")
            val local = OtherApis.isLocal(url)
            val kind = when {
                url == GROQ -> "groq"
                local -> "local"
                else -> "compatible"
            }
            requireCoded(OtherApis.MODEL.matches(model) && URI(url).port in -1..65535, ErrorCode.TRN_624)
            requireCoded(key.all { it.code in 33..126 } && (local || key.isNotEmpty()), ErrorCode.TRN_625)
            requireCoded(!url.startsWith("http:") || key.isEmpty(), ErrorCode.TRN_633)
            return TranscriptionTarget(kind, "$url/audio/transcriptions", model, key)
        }

        fun mac(peer: MacPeer, language: String) = TranscriptionTarget("mac", peer.address, language, "", peer)
    }
}

internal class SpeechTargets(private val credentials: Credentials) {
    var selected: String
        get() = credentials.value("speech.destination", "openai")
        set(value) { credentials.setValue("speech.destination", value) }

    val pairing get() = credentials.secret("speech.mac").orEmpty()
    val language get() = credentials.value("speech.language", "ko-KR")

    fun pair(code: String, language: String) {
        credentials.setSecret("speech.mac", code)
        credentials.setValue("speech.language", language)
        selected = "mac"
    }

    fun save(target: TranscriptionTarget) {
        val id = if (target.engine == "groq") "groq" else "server"
        credentials.setSecret("speech.$id", JSONObject().put("address", target.address).put("model", target.model).put("key", target.key).toString())
        selected = id
    }

    fun load(id: String = selected): TranscriptionTarget? = when (id) {
        "openai" -> TranscriptionTarget.openAi(credentials.secret("api.OPENAI").orEmpty())
        "mac" -> pairing.takeIf { it.isNotBlank() }?.let { TranscriptionTarget.mac(MacPeer.parse(it), language) }
        else -> credentials.secret("speech.$id")?.let { saved ->
            val row = JSONObject(saved)
            TranscriptionTarget.server(row.getString("address"), row.getString("model"), row.getString("key"))
        }
    }

    fun forget(id: String) {
        credentials.forgetSecret("speech.$id")
        if (id == selected) selected = "none"
    }
}
