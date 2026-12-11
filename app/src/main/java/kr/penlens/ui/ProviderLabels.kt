package kr.penlens.ui

import android.content.Context
import kr.penlens.R
import kr.penlens.provider.OtherApis
import kr.penlens.provider.TaskModels

internal object ProviderLabels {
    fun task(context: Context, task: TaskModels.Task): String = context.getString(when (task) {
        TaskModels.Task.TRANSLATE -> R.string.task2_translate
        TaskModels.Task.OCR -> R.string.task2_ocr
        TaskModels.Task.SUMMARY -> R.string.task2_summary
        TaskModels.Task.SUGGEST -> R.string.task_suggest
        TaskModels.Task.NAME -> R.string.task_name
        TaskModels.Task.TUTOR -> R.string.task_tutor
        TaskModels.Task.TUTOR_POINT -> R.string.task_tutor_point
    })

    fun kindName(context: Context, kind: OtherApis.Kind): String = when (kind.id) {
        "local" -> context.getString(R.string.kind2_local)
        "custom" -> context.getString(R.string.kind2_custom)
        else -> kind.name
    }

    fun kindAbout(context: Context, kind: OtherApis.Kind): String = when (kind.id) {
        "deepseek" -> context.getString(R.string.kind2_about_deepseek)
        "openrouter" -> context.getString(R.string.kind2_about_openrouter)
        "wiro" -> context.getString(R.string.kind2_about_wiro)
        "groq" -> context.getString(R.string.kind2_about_groq)
        "together" -> context.getString(R.string.kind2_about_together)
        "mistral" -> context.getString(R.string.kind2_about_mistral)
        "xai" -> context.getString(R.string.kind2_about_xai)
        "moonshot" -> context.getString(R.string.kind2_about_moonshot)
        "local" -> context.getString(R.string.kind2_about_local)
        "custom" -> context.getString(R.string.kind2_about_custom)
        else -> kind.about
    }
}
