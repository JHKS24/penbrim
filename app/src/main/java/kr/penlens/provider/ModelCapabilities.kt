package kr.penlens.provider

import kr.penlens.domain.Provider

internal data class ApiModel(
    val id: String,
    val label: String = id,
    val effortLevels: List<String>? = null,
    val imageInput: Boolean? = null,
    val adaptiveThinking: Boolean? = null,
    val maxOutputTokens: Int? = null,
    val lifecycle: String? = null,
    private val declaredWebSearch: Boolean? = null,
    val contextWindow: Int? = null,
    val defaultEffort: String? = null,
    val effortDescriptions: Map<String, String> = emptyMap(),
    val supportsSearchTool: Boolean? = null,
    val webSearchToolType: String? = null,
    val enabledThinking: Boolean? = null
) {
    val webSearch: Boolean? get() = declaredWebSearch ?: supportsSearchTool ?: webSearchToolType?.let { it != "none" }
}

internal object ModelCapabilities {
    val claudeEffortOrder = listOf("low", "medium", "high", "xhigh", "max")
    private val lowHigh = claudeEffortOrder.take(3)
    private val throughXhigh = claudeEffortOrder.take(4)
    private val noneThroughXhigh = listOf("none") + throughXhigh
    private val noneThroughMax = listOf("none") + claudeEffortOrder
    private val snapshotSuffix = Regex("-(?:[0-9]{4}-[0-9]{2}-[0-9]{2}|[0-9]{8})$")

    private data class Known(val id: String, val efforts: List<String> = emptyList(), val adaptive: Boolean = false)

    private val openAi = listOf(
        Known("gpt-5.4-mini", noneThroughXhigh), Known("gpt-6.1-terra", noneThroughMax),
        Known("gpt-6.2-sol", claudeEffortOrder), Known("gpt-6-luna", noneThroughMax),
        Known("gpt-5.6-terra", noneThroughMax), Known("gpt-5.6-sol", noneThroughMax),
        Known("gpt-5.6-luna", noneThroughMax), Known("gpt-6.1-sol", claudeEffortOrder),
        Known("gpt-6-sol", noneThroughMax), Known("gpt-5.5", noneThroughXhigh),
        Known("gpt-5.4", noneThroughXhigh), Known("gpt-6.2-astra", claudeEffortOrder),
        Known("gpt-6-astra", claudeEffortOrder), Known("gpt-5.2", noneThroughXhigh),
        Known("gpt-5.4-nano", noneThroughXhigh),
        Known("gpt-5.1", listOf("none") + lowHigh),
        Known("gpt-5-mini", listOf("minimal") + lowHigh),
        Known("gpt-5", listOf("minimal") + lowHigh),
        Known("gpt-5-nano", listOf("minimal") + lowHigh),
        Known("o3", lowHigh)
    )

    private val claude = listOf(
        Known("claude-sonnet-5-5", claudeEffortOrder, true),
        Known("claude-haiku-5-5", claudeEffortOrder, true),
        Known("claude-sonnet-5", claudeEffortOrder, true),
        Known("claude-sonnet-4-6", lowHigh + "max", true),
        Known("claude-opus-5-5", claudeEffortOrder, true),
        Known("claude-opus-5", claudeEffortOrder, true),
        Known("claude-opus-4-8", claudeEffortOrder, true),
        Known("claude-opus-4-7", claudeEffortOrder, true),
        Known("claude-opus-4-6", lowHigh + "max", true),
        Known("claude-fable-5-2", claudeEffortOrder, true),
        Known("claude-fable-5-1", claudeEffortOrder, true),
        Known("claude-fable-5", claudeEffortOrder, true),
        Known("claude-opus-4-5", lowHigh),
        Known("claude-sonnet-4-5"), Known("claude-haiku-4-5")
    )

    private val geminiLevels = listOf("low", "medium", "high")
    private val gemini = listOf(
        Known("gemini-4-carbon", geminiLevels), Known("gemini-4-argon", geminiLevels),
        Known("gemini-4-neon", geminiLevels + "xhigh"), Known("gemini-4-hydrogen", geminiLevels + "xhigh"),
        Known("gemini-3.8-flash", geminiLevels), Known("gemini-3.6-flash", listOf("minimal") + geminiLevels),
        Known("gemini-3.5-flash-lite", listOf("minimal") + geminiLevels),
        Known("gemini-3.1-pro-preview", geminiLevels),
        Known("gemini-3.1-flash-lite", listOf("minimal") + geminiLevels),
        Known("gemini-3-flash-preview", listOf("minimal") + geminiLevels)
    )

    private fun families(provider: Provider) = when (provider) {
        Provider.OPENAI, Provider.CHATGPT -> openAi
        Provider.CLAUDE -> claude
        Provider.GEMINI -> gemini
        Provider.COMPATIBLE -> emptyList()
    }

    private fun familyId(id: String) = snapshotSuffix.replace(id, "")
    private fun known(provider: Provider, id: String) = families(provider).firstOrNull { it.id == familyId(id) }

    fun efforts(provider: Provider, id: String, metadata: ApiModel?): List<String> =
        metadata?.effortLevels ?: known(provider, id)?.efforts.orEmpty()

    fun seesPictures(provider: Provider, id: String, metadata: ApiModel?): Boolean =
        metadata?.imageInput ?: (provider != Provider.CHATGPT || known(provider, id) != null)

    fun adaptive(provider: Provider, id: String, metadata: ApiModel?): Boolean =
        metadata?.adaptiveThinking ?: (known(provider, id)?.adaptive == true)

    private val openAiWeb = setOf(
        "gpt-5.4-mini", "gpt-5.4", "gpt-5.5", "gpt-5.6-sol", "gpt-5.6-terra",
        "gpt-5.6-luna", "gpt-6.1-terra", "gpt-6.2-sol", "gpt-6-luna", "gpt-6.2-astra"
    )

    fun supportsWebSearch(provider: Provider, id: String, metadata: ApiModel?): Boolean {
        if (metadata?.lifecycle == "retired") return false
        return when (provider) {
            Provider.OPENAI -> familyId(id) in openAiWeb
            Provider.CHATGPT -> metadata?.webSearch == true
            Provider.CLAUDE -> metadata?.webSearch ?: (known(provider, id) != null)
            else -> false
        }
    }

    fun outputBudget(provider: Provider, knownEfforts: List<String>, effort: String?, metadata: ApiModel?): Int {
        if (provider == Provider.GEMINI) return minOf(metadata?.maxOutputTokens?.takeIf { it > 0 } ?: 32_768, 32_768)
        if (provider == Provider.COMPATIBLE) return minOf(metadata?.maxOutputTokens?.takeIf { it > 0 } ?: 8_192, 8_192)
        val desired = when (effort) {
            "none", "minimal", "low" -> 4_096
            "medium" -> 8_192
            "high" -> 12_288
            "xhigh" -> 16_384
            "max" -> 24_576
            else -> if (knownEfforts.isNotEmpty()) 8_192 else 4_096
        }
        return metadata?.maxOutputTokens?.takeIf { it > 0 }?.let { minOf(desired, it) } ?: desired
    }
}
