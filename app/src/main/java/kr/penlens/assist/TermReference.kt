package kr.penlens.assist

import java.net.URL
import java.net.URLEncoder
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject

internal object TermReference {
    private fun query(parameters: String): JSONObject {
        val url = URL("https://www.wikidata.org/w/api.php?format=json&$parameters")
        val connection = url.openConnection() as HttpsURLConnection
        connection.setRequestProperty("User-Agent", "Penbrim/1.0 (https://github.com/JHKS24/penbrim)")
        connection.connectTimeout = 5000
        connection.readTimeout = 8000
        connection.instanceFollowRedirects = false
        return try {
            connection.inputStream.bufferedReader().use { JSONObject(it.readText()) }
        } finally { connection.disconnect() }
    }

    fun lookup(term: StudyTerm, language: String): List<StudyTerm> {
        val started = System.currentTimeMillis()
        val word = term.word.trim()
        if (!word.matches(Regex("[가-힣a-zA-Z0-9+ -]{2,64}"))) return emptyList()
        val input = if (word.any { it in '가'..'힣' }) "ko" else "en"
        val words = query("action=wbsearchentities&limit=3&language=$input&search=" + URLEncoder.encode(word, "UTF-8"))
            .getJSONArray("search")
        val ids = mutableListOf<String>()
        for (i in 0 until words.length()) {
            val row = words.getJSONObject(i)
            val match = row.getJSONObject("match").getString("text")
            if (!match.replace(" ", "").equals(word.replace(" ", ""), true)) continue
            val id = row.getString("id")
            if (id.matches(Regex("Q[0-9]+"))) ids += id
        }
        if (ids.isEmpty()) return emptyList()
        val entities = query("action=wbgetentities&ids=${ids.joinToString("%7C")}&props=labels%7Cdescriptions&languages=ko%7Cen").getJSONObject("entities")
        return ids.mapNotNull { id ->
            val entity = entities.getJSONObject(id)
            fun value(field: String, lang: String) = entity.optJSONObject(field)?.optJSONObject(lang)?.optString("value").orEmpty()
            val alternate = value("labels", if (input == "ko") "en" else "ko").takeUnless { it.equals(word, true) }.orEmpty()
            val description = value("descriptions", language).ifBlank { value("descriptions", if (language == "ko") "en" else "ko") }
            if (description.isBlank() && alternate.isBlank()) return@mapNotNull null
            term.copy(alternate = alternate, meaning = description, source = id, action = "lookup", at = started)
        }
    }
}
