package kr.penlens.assist

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal object GoogleWebTranslate {
    private val NETWORK = ErrorCode.WRD_004
    private val BUSY = ErrorCode.WRD_005
    private val INVALID = ErrorCode.WRD_006

    fun code(language: String?): String {
        val value = language?.trim().orEmpty()
        return when (value.lowercase(Locale.ROOT)) {
            "", "auto", "automatic", "자동", "자동 감지" -> "auto"
            "korean", "한국어" -> "ko"
            "english", "영어" -> "en"
            "japanese", "일본어", "日本語" -> "ja"
            "simplified chinese", "chinese", "chinese (simplified)", "중국어", "중국어 간체", "简体中文", "zh-hans" -> "zh-CN"
            "spanish", "스페인어" -> "es"
            "french", "프랑스어" -> "fr"
            "german", "독일어" -> "de"
            else -> value
        }
    }
    private fun encoded(text: String) = URLEncoder.encode(text, "UTF-8")
    internal fun url(text: String, source: String?, target: String): URL {
        val src = encoded(code(source)); val dst = encoded(code(target))
        return URL("https://translate.googleapis.com/translate_a/single?client=gtx&sl=$src&tl=$dst&hl=$dst&dt=t&dt=bd&dt=rm&dj=1&q=${encoded(text)}")
    }

    fun lookup(text: String, source: String?, target: String): WordLookup.Lookup = Client().lookup(text, source, target)
    fun translate(texts: List<String>, source: String?, target: String, active: () -> Boolean) =
        Client().translate(texts, source, target, active)

    internal class Client(private val open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }) {
        private fun request(text: String, source: String?, target: String): WordLookup.Lookup {
            val connection = try { open(url(text, source, target)) } catch (_: Exception) { throw CodedIOException(NETWORK) }
            val raw: String
            try {
                connection.requestMethod = "GET"
                connection.connectTimeout = 8000; connection.readTimeout = 8000
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.setRequestProperty("User-Agent", "Mozilla/5.0")
                connection.setRequestProperty("Cookie", "")
                val status = connection.responseCode
                if (status == 429 || status == 503) throw StatusFailure(BUSY)
                if (status !in 200..299) throw StatusFailure(NETWORK)
                raw = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } catch (e: StatusFailure) { throw CodedIOException(e.errorCode) }
            catch (_: Exception) { throw CodedIOException(NETWORK) }
            finally { connection.disconnect() }
            return parse(raw)
        }
        fun lookup(text: String, source: String?, target: String): WordLookup.Lookup = request(text, source, target)
        fun translate(texts: List<String>, source: String?, target: String, active: () -> Boolean = { true }): List<String> = texts.map { text ->
            parts(text).joinToString("") { part ->
                if (part.isBlank() || !active()) part else {
                    val first = part.indexOfFirst { !it.isWhitespace() }
                    val last = part.indexOfLast { !it.isWhitespace() } + 1
                    part.substring(0, first) + request(part.substring(first, last), source, target).translation + part.substring(last)
                }
            }
        }
    }
    private class StatusFailure(code: ErrorCode) : CodedIOException(code)

    internal fun parse(raw: String): WordLookup.Lookup {
        try {
            val root = JSONObject(raw)
            val rows = root.getJSONArray("sentences")
            val translation = StringBuilder(); val reading = StringBuilder()
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                if (row.has("trans")) translation.append(row.getString("trans"))
                if (row.has("src_translit")) reading.append(row.getString("src_translit"))
            }
            if (translation.isBlank()) throw CodedIOException(INVALID)
            if (root.has("dict") && root.optJSONArray("dict") == null) throw CodedIOException(INVALID)
            val dict = root.optJSONArray("dict")
            val senses = (0 until (dict?.length() ?: 0)).mapNotNull { i ->
                val row = dict!!.getJSONObject(i)
                val terms = row.getJSONArray("terms")
                val meaning = (0 until minOf(4, terms.length())).map { terms.getString(it) }.joinToString(", ")
                if (meaning.isBlank()) null else WordLookup.Sense(row.optString("pos", ""), meaning)
            }.take(3)
            return WordLookup.Lookup(translation.toString(), senses, reading.toString())
        } catch (_: Exception) { throw CodedIOException(INVALID) }
    }

    internal fun parts(text: String): List<String> {
        val result = mutableListOf<String>()
        val lines = Regex("\\r\\n|\\r|\\n")
        fun chunks(line: String) {
            var start = 0
            while (start < line.length) {
                var end = start; var cost = 0; var boundary = start
                while (end < line.length) {
                    val next = end + Character.charCount(line.codePointAt(end))
                    val n = encoded(line.substring(end, next)).length
                    if (cost + n > 1700) break
                    cost += n; end = next
                    if (line.substring(end - Character.charCount(line.codePointBefore(end)), end).isBlank()) boundary = end
                }
                if (end < line.length && boundary > start) end = boundary
                result.add(line.substring(start, end)); start = end
            }
        }
        var start = 0
        for (match in lines.findAll(text)) {
            chunks(text.substring(start, match.range.first)); result.add(match.value); start = match.range.last + 1
        }
        chunks(text.substring(start))
        return result
    }
}
