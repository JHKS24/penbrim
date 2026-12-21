package kr.penlens.provider

import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import java.util.UUID
import kr.penlens.error.CodedIllegalArgumentException
import kr.penlens.error.ErrorCode
import kr.penlens.error.requireCoded

internal data class OtherApi(val id: String, val name: String, val baseUrl: String, val kind: String) {
    val local: Boolean get() = OtherApis.isLocal(baseUrl)
}

internal object OtherApis {
    data class Kind(val id: String, val name: String, val baseUrl: String, val needsKey: Boolean, val about: String)

    val kinds = listOf(
        Kind("deepseek", "DeepSeek", "https://api.deepseek.com", true, "platform.deepseek.com에서 만든 API 키"),
        Kind("openrouter", "OpenRouter", "https://openrouter.ai/api/v1", true, "여러 회사 모델을 키 하나로. openrouter.ai/keys"),
        Kind("wiro", "Wiro AI", "https://llm.wiro.ai/v1", true, "Wiro 프로젝트 API 키. 서명을 쓰는 프로젝트면 키:시크릿"),
        Kind("groq", "Groq", "https://api.groq.com/openai/v1", true, "console.groq.com에서 만든 API 키"),
        Kind("together", "Together AI", "https://api.together.ai/v1", true, "api.together.ai의 API 키"),
        Kind("mistral", "Mistral", "https://api.mistral.ai/v1", true, "console.mistral.ai의 API 키"),
        Kind("xai", "xAI Grok", "https://api.x.ai/v1", true, "console.x.ai의 API 키"),
        Kind("moonshot", "Kimi (Moonshot)", "https://api.moonshot.ai/v1", true, "platform.moonshot.ai의 API 키"),
        Kind("local", "내 컴퓨터의 모델 서버", "http://192.168.0.2:8080/v1", false,
            "맥의 mlx_vlm.server(8080), LM Studio(1234), Ollama(11434). 같은 와이파이의 주소"),
        Kind("custom", "다른 OpenAI 호환 주소", "https://", true, "Chat Completions를 받는 주소"),
    )

    private const val LIST = "other-apis"
    private val ID = Regex("[a-z0-9]{8}")
    val MODEL = Regex("[A-Za-z0-9._:/@+-]{1,200}")

    fun all(credentials: Credentials): List<OtherApi> = decode(credentials.value(LIST))

    fun find(credentials: Credentials, id: String): OtherApi? = all(credentials).firstOrNull { it.id == id }

    fun key(credentials: Credentials, id: String): String = credentials.secret("api.other.$id").orEmpty()

    fun save(credentials: Credentials, api: OtherApi, key: String?) {
        requireCoded(ID.matches(api.id), ErrorCode.CHT_562)
        val name = api.name.trim().take(40).ifEmpty { throw CodedIllegalArgumentException(ErrorCode.CHT_031) }
        val url = address(api.baseUrl)
        val saved = api.copy(name = name, baseUrl = url)
        val before = all(credentials)
        val list = if (before.any { it.id == api.id }) before.map { if (it.id == api.id) saved else it } else before + saved
        if (key == null) credentials.forgetSecret("api.other.${api.id}")
        else if (key.isNotBlank()) {
            requireCoded(key.length in 8..600 && key.none { it.isWhitespace() || it.isISOControl() }, ErrorCode.CHT_032)
            credentials.setSecret("api.other.${api.id}", key)
        }
        credentials.setValue(LIST, encode(list))
    }

    fun remove(credentials: Credentials, id: String) {
        credentials.forgetSecret("api.other.$id")
        credentials.setValue(LIST, encode(all(credentials).filter { it.id != id }))
    }

    fun newId(): String = UUID.randomUUID().toString().replace("-", "").take(8)

    fun split(choice: String): Pair<String, String>? {
        val at = choice.indexOf('/')
        if (at <= 0) return null
        val id = choice.substring(0, at); val model = choice.substring(at + 1)
        return if (ID.matches(id) && MODEL.matches(model)) id to model else null
    }

    fun address(raw: String): String {
        val uri = runCatching { URI(raw.trim()) }.getOrNull() ?: throw CodedIllegalArgumentException(ErrorCode.CHT_092)
        val scheme = uri.scheme?.lowercase()
        val host = uri.host ?: throw CodedIllegalArgumentException(ErrorCode.CHT_563)
        requireCoded(scheme == "https" || scheme == "http", ErrorCode.CHT_093)
        requireCoded(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null, ErrorCode.CHT_094)
        requireCoded(scheme == "https" || isLocalHost(host), ErrorCode.CHT_095)
        val port = if (uri.port == -1) "" else ":${uri.port}"
        val path = (uri.rawPath ?: "").trimEnd('/')
        return "$scheme://${if (host.contains(':') && !host.startsWith("[")) "[$host]" else host}$port$path"
    }

    fun isLocal(url: String): Boolean = runCatching { URI(url).host?.let(::isLocalHost) == true }.getOrDefault(false)

    fun isLocalHost(raw: String): Boolean {
        val host = raw.trim('[', ']').lowercase()
        if (host == "localhost" || host.endsWith(".local")) return true
        val literal = host.isNotEmpty() && (host.all { it.isDigit() || it == '.' } && host.count { it == '.' } == 3 || host.contains(':'))
        if (!literal) return false
        val address = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
        if (address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress) return true
        if (address is Inet4Address) {
            val b = address.address
            return (b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xC0) == 64
        }
        return (address.address[0].toInt() and 0xFE) == 0xFC
    }

    fun decode(raw: String): List<OtherApi> = runCatching {
        val a = JSONArray(raw.ifBlank { "[]" })
        (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("id"); val url = runCatching { address(o.optString("url")) }.getOrNull()
            if (!ID.matches(id) || url == null) null
            else OtherApi(id, o.optString("name").take(40).ifBlank { "다른 API" }, url, o.optString("kind").ifBlank { "custom" })
        }.distinctBy { it.id }
    }.getOrDefault(emptyList())

    fun encode(list: List<OtherApi>): String = JSONArray(list.map {
        JSONObject().put("id", it.id).put("name", it.name).put("url", it.baseUrl).put("kind", it.kind)
    }).toString()
}
