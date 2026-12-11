package kr.penlens.provider

import kr.penlens.domain.Provider

internal object TaskModels {
    enum class Task(val key: String, val label: String) {
        TRANSLATE("translate", "번역"), OCR("ocr", "글자 읽기"), SUMMARY("summary", "요약과 정리"), SUGGEST("suggest", "질문 추천"),
        NAME("name", "이름 추천"), TUTOR("tutor", "과외 선생"),
        TUTOR_POINT("tutor-point", "위치 보조")
    }

    data class Choice(val provider: Provider?, val model: String = "", val effort: String = "")

    fun get(credentials: Credentials, task: Task): Choice? {
        val raw = credentials.value("task.${task.key}")
        if (raw.isBlank()) return null
        if (raw == DEVICE) return Choice(null)
        val parts = raw.split('|', limit = 3)
        val provider = Provider.entries.firstOrNull { it.name == parts[0] } ?: return null
        return Choice(provider, parts.getOrElse(1) { "" }, parts.getOrElse(2) { "" })
    }

    fun set(credentials: Credentials, task: Task, choice: Choice?) = credentials.setValue("task.${task.key}", when {
        choice == null -> ""
        choice.provider == null -> DEVICE
        choice.effort.isNotBlank() -> "${choice.provider.name}|${choice.model}|${choice.effort}"
        else -> "${choice.provider.name}|${choice.model}"
    })

    fun suggestOn(credentials: Credentials) = credentials.value("suggest.on") == "1"
    fun setSuggestOn(credentials: Credentials, on: Boolean) = credentials.setValue("suggest.on", if (on) "1" else "")

    fun nameOn(credentials: Credentials) = credentials.value("name.on") == "1"
    fun setNameOn(credentials: Credentials, on: Boolean) = credentials.setValue("name.on", if (on) "1" else "")

    fun tutorOn(credentials: Credentials) = credentials.value("tutor.on") == "1"
    fun setTutorOn(credentials: Credentials, on: Boolean) = credentials.setValue("tutor.on", if (on) "1" else "")

    private const val DEVICE = "device"
}
