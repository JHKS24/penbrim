package kr.penlens.provider

import android.content.SharedPreferences
import kr.penlens.domain.Provider
import org.json.JSONObject
import java.time.YearMonth
import java.util.Locale

internal object ApiPrices {
    class Tokens(val input: Double, val cachedInput: Double, val output: Double)

    const val CHECKED = "2026-12-08"

    val audioPerMinute: Map<String, Double> = mapOf(
        "gpt-transcribe" to 0.0045,
        "gpt-live-transcribe" to 0.017,
    )

    val tokens: Map<String, Tokens> = mapOf(
        "gpt-6.2-astra" to Tokens(8.00, 0.40, 40.00),
        "gpt-6.2-sol" to Tokens(2.00, 0.10, 10.00),
        "gpt-6-astra" to Tokens(10.00, 1.00, 50.00),
        "gpt-6.1-sol" to Tokens(2.00, 0.10, 10.00),
        "gpt-6.1-terra" to Tokens(1.00, 0.05, 5.00),
        "gpt-6-luna" to Tokens(0.10, 0.01, 0.50),
        "gpt-6-sol" to Tokens(2.00, 0.20, 10.00),
        "gpt-5.6-sol" to Tokens(5.00, 0.50, 30.00),
        "gpt-5.6-terra" to Tokens(2.00, 0.20, 12.00),
        "gpt-5.6-luna" to Tokens(0.20, 0.02, 1.20),
        "gpt-5.5" to Tokens(5.00, 0.50, 30.00),
        "gpt-5.5-pro" to Tokens(30.00, 30.00, 180.00),
        "gpt-5.4" to Tokens(2.50, 0.25, 15.00),
        "gpt-5.4-pro" to Tokens(30.00, 30.00, 180.00),
        "gpt-5.4-mini" to Tokens(0.75, 0.075, 4.50),
        "gpt-5.4-nano" to Tokens(0.20, 0.02, 1.25),
        "gpt-5.2" to Tokens(1.75, 0.175, 14.00),
        "gpt-5.2-pro" to Tokens(21.00, 21.00, 168.00),
        "gpt-5.1" to Tokens(1.25, 0.125, 10.00),
        "gpt-5" to Tokens(1.25, 0.125, 10.00),
        "gpt-5-mini" to Tokens(0.25, 0.025, 2.00),
        "gpt-5-nano" to Tokens(0.05, 0.005, 0.40),
        "gpt-5-pro" to Tokens(15.00, 15.00, 120.00),
        "gpt-4.1" to Tokens(2.00, 0.50, 8.00),
        "gpt-4.1-mini" to Tokens(0.40, 0.10, 1.60),
        "gpt-4o" to Tokens(2.50, 1.25, 10.00),
        "gpt-4o-mini" to Tokens(0.15, 0.075, 0.60),
        "chat-latest" to Tokens(5.00, 0.50, 30.00),
        "claude-fable-5-2" to Tokens(8.00, 0.20, 40.00),
        "claude-opus-5-5" to Tokens(4.00, 0.20, 20.00),
        "claude-sonnet-5-5" to Tokens(2.00, 0.10, 10.00),
        "claude-haiku-5-5" to Tokens(0.10, 0.01, 0.50),
        "claude-fable-5-1" to Tokens(10.00, 0.25, 50.00),
        "claude-fable-5" to Tokens(10.00, 1.00, 50.00),
        "claude-opus-5" to Tokens(5.00, 0.50, 25.00),
        "claude-opus-4-8" to Tokens(5.00, 0.50, 25.00),
        "claude-opus-4-7" to Tokens(5.00, 0.50, 25.00),
        "claude-opus-4-6" to Tokens(5.00, 0.50, 25.00),
        "claude-opus-4-5" to Tokens(5.00, 0.50, 25.00),
        "claude-sonnet-5" to Tokens(2.00, 0.20, 10.00),
        "claude-sonnet-4-6" to Tokens(3.00, 0.30, 15.00),
        "claude-haiku-4-5" to Tokens(1.00, 0.10, 5.00),
        "gemini-4-carbon" to Tokens(4.00, 4.00, 20.00),
        "gemini-4-neon" to Tokens(3.00, 3.00, 15.00),
        "gemini-4-hydrogen" to Tokens(1.50, 1.50, 7.50),
        "gemini-4-argon" to Tokens(4.00, 4.00, 20.00),
        "gemini-3.8-flash" to Tokens(0.75, 0.75, 3.75),
        "gemini-3.6-flash" to Tokens(0.75, 0.75, 3.75),
        "gemini-3.5-flash-lite" to Tokens(0.30, 0.30, 2.50),
        "gemini-3.1-flash-lite" to Tokens(0.25, 0.25, 1.50),
        "gemini-3.1-pro-preview" to Tokens(2.00, 2.00, 12.00),
        "gemini-3-flash-preview" to Tokens(0.50, 0.50, 3.00),
        "gemini-2.5-flash-lite" to Tokens(0.10, 0.10, 0.40),
    )

    fun tokensFor(model: String): Tokens? = tokens[model]
        ?: tokens.entries.filter { model.startsWith(it.key + "-") }.maxByOrNull { it.key.length }?.value

    fun audio(model: String, seconds: Double): Double? = audioPerMinute[model]?.let { it * seconds / 60.0 }

    fun chat(model: String, input: Long, cached: Long, output: Long): Double? = tokensFor(model)?.let {
        val fresh = (input - cached).coerceAtLeast(0)
        (fresh * it.input + cached.coerceAtLeast(0) * it.cachedInput + output.coerceAtLeast(0) * it.output) / 1_000_000.0
    }

    fun dollars(amount: Double): String = when {
        amount <= 0.0 -> "$0"
        amount < 0.01 -> "$0.01 미만"
        else -> String.format(Locale.US, "$%.2f", amount)
    }
}

internal class ApiUsage(private val prefs: SharedPreferences) {
    class Month(val audioSeconds: Map<String, Double>, val tokens: Map<String, LongArray>) {
        val audioMinutes get() = audioSeconds.values.sum() / 60.0
        val tokenCount get() = tokens.values.sumOf { it[0] + it[2] }
        fun cost(): Pair<Double, List<String>> {
            var sum = 0.0
            val unpriced = ArrayList<String>()
            audioSeconds.forEach { (model, seconds) -> ApiPrices.audio(model, seconds)?.let { sum += it } ?: unpriced.add(model) }
            tokens.forEach { (model, t) -> ApiPrices.chat(model, t[0], t[1], t[2])?.let { sum += it } ?: unpriced.add(model) }
            return sum to unpriced
        }
    }

    @Synchronized fun addAudio(model: String, seconds: Double) {
        if (seconds <= 0.0) return
        edit { json -> val audio = json.optJSONObject("audio") ?: JSONObject().also { json.put("audio", it) }
            audio.put(model, audio.optDouble(model, 0.0) + seconds) }
    }

    @Synchronized fun addTokens(model: String, input: Long, cached: Long, output: Long) {
        if (model.isBlank() || input + output <= 0) return
        edit { json -> val all = json.optJSONObject("tokens") ?: JSONObject().also { json.put("tokens", it) }
            val row = all.optJSONArray(model)
            val now = longArrayOf((row?.optLong(0) ?: 0) + input, (row?.optLong(1) ?: 0) + cached, (row?.optLong(2) ?: 0) + output)
            all.put(model, org.json.JSONArray(now.toList())) }
    }

    @Synchronized fun month(month: YearMonth = YearMonth.now()): Month {
        val json = runCatching { JSONObject(prefs.getString(month.toString(), null) ?: "{}") }.getOrElse { JSONObject() }
        val audio = json.optJSONObject("audio")?.let { a -> a.keys().asSequence().associateWith { a.optDouble(it, 0.0) } }.orEmpty()
        val tokens = json.optJSONObject("tokens")?.let { t -> t.keys().asSequence().associateWith { key ->
            val row = t.optJSONArray(key); LongArray(3) { row?.optLong(it) ?: 0 } } }.orEmpty()
        return Month(audio, tokens)
    }

    @Synchronized fun clearMonth(month: YearMonth = YearMonth.now()) {
        prefs.edit().remove(month.toString()).apply()
    }

    private fun edit(change: (JSONObject) -> Unit) {
        val key = YearMonth.now().toString()
        val json = runCatching { JSONObject(prefs.getString(key, null) ?: "{}") }.getOrElse { JSONObject() }
        change(json)
        prefs.edit().putString(key, json.toString()).apply()
    }

    companion object {
        @Volatile var shared: ApiUsage? = null

        fun mediaSeconds(file: java.io.File): Double = runCatching {
            android.media.MediaMetadataRetriever().use { it.setDataSource(file.path)
                (it.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) / 1000.0 }
        }.getOrDefault(0.0)

        fun record(provider: Provider, body: JSONObject) {
            val usage = shared ?: return
            if (provider == Provider.CHATGPT) return
            turn(provider, body, "")?.let { usage.addTokens(it.model, it.input, it.cached, it.output) }
        }

        fun turn(provider: Provider, body: JSONObject, fallbackModel: String): TurnUsage? = runCatching {
            fun model(key: String) = body.optString(key).ifEmpty { fallbackModel }
            when (provider) {
                Provider.OPENAI, Provider.CHATGPT -> body.optJSONObject("usage")?.let { u ->
                    TurnUsage(model("model"), u.optLong("input_tokens"),
                        u.optJSONObject("input_tokens_details")?.optLong("cached_tokens") ?: 0, u.optLong("output_tokens"),
                        plan = provider == Provider.CHATGPT)
                }
                Provider.CLAUDE -> body.optJSONObject("usage")?.let { u ->
                    val read = u.optLong("cache_read_input_tokens")
                    TurnUsage(model("model"), u.optLong("input_tokens") + read + u.optLong("cache_creation_input_tokens"), read, u.optLong("output_tokens"))
                }
                Provider.COMPATIBLE -> body.optJSONObject("usage")?.let { u ->
                    val cached = u.optJSONObject("prompt_tokens_details")?.optLong("cached_tokens")?.takeIf { it > 0 } ?: u.optLong("prompt_cache_hit_tokens")
                    TurnUsage(model("model"), u.optLong("prompt_tokens"), cached, u.optLong("completion_tokens"))
                }
                Provider.GEMINI -> body.optJSONObject("usageMetadata")?.let { u ->
                    TurnUsage(model("modelVersion"), u.optLong("promptTokenCount"), u.optLong("cachedContentTokenCount"),
                        u.optLong("candidatesTokenCount") + u.optLong("thoughtsTokenCount"))
                }
            }?.takeIf { it.input > 0 || it.output > 0 }
        }.getOrNull()
    }
}
