package kr.penlens.provider

import kr.penlens.domain.Provider

internal object TaskModels {
    enum class Task(val key: String, val label: String) {
        TRANSLATE("translate", "번역"), OCR("ocr", "글자 읽기"), SUMMARY("summary", "요약과 정리")
    }

    data class Choice(val provider: Provider?, val model: String = "")

    fun get(credentials: Credentials, task: Task): Choice? {
        val raw = credentials.value("task.${task.key}")
        if (raw.isBlank()) return null
        if (raw == DEVICE) return Choice(null)
        val provider = Provider.entries.firstOrNull { it.name == raw.substringBefore('|') } ?: return null
        return Choice(provider, raw.substringAfter('|', ""))
    }

    fun set(credentials: Credentials, task: Task, choice: Choice?) = credentials.setValue("task.${task.key}", when {
        choice == null -> ""
        choice.provider == null -> DEVICE
        else -> "${choice.provider.name}|${choice.model}"
    })

    private const val DEVICE = "device"
}
