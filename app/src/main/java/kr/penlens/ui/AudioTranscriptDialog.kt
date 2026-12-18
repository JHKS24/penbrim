package kr.penlens.ui

import kr.penlens.R

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ClipDescription
import android.os.Build
import android.os.PersistableBundle
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.NumberFormat
import kr.penlens.assist.AudioTranscription

internal object AudioTranscriptDialog {
    fun show(activity: Activity, audio: File, openAiApiKey: () -> String?,
             save: (suggestedName: String, text: String) -> Unit) {
        val validation = runCatching { AudioTranscription.validateRecording(audio) }
        if (validation.isFailure) {
            tell(activity, (validation.exceptionOrNull() as? AudioTranscription.Failure)?.shown(activity) ?: activity.getString(R.string.ui_could_not_open_the_recording))
            return
        }
        val keyAvailable = runCatching { AudioTranscription.validKey(openAiApiKey()?.trim().orEmpty()) }.getOrDefault(false)
        if (!keyAvailable) {
            tell(activity, activity.getString(R.string.ui_enter_an_openai_api_key_in_settings_to_transcribe_a_recording_cha))
            return
        }
        val approvedLength = audio.length()
        PenDialog.Builder(activity).setTitle(activity.getString(R.string.ui_transcribe_recording))
            .setMessage(activity.getString(R.string.audio_request_metadata, audio.name,
                NumberFormat.getIntegerInstance(activity.resources.configuration.locales[0]).format(approvedLength), AudioTranscription.MODEL) + "\n\n" +
                activity.getString(R.string.ui_send_this_recording_to_openai_for_transcription_api_charges_may_a))
            .setNegativeButton(activity.getString(R.string.c_cancel), null)
            .setPositiveButton(activity.getString(R.string.ui_send_to_openai)) { _, _ ->
                val key = runCatching { openAiApiKey()?.trim().orEmpty() }.getOrDefault("")
                if (!AudioTranscription.validKey(key)) tell(activity, activity.getString(R.string.ui_check_your_openai_api_key))
                else run(activity, audio, key, approvedLength, save)
            }.show()
    }

    private fun run(activity: Activity, audio: File, key: String, approvedLength: Long,
                    save: (String, String) -> Unit) {
        val request = AudioTranscription.Request()
        val progress = PenDialog.Builder(activity).setTitle(activity.getString(R.string.ui_transcribing_with_openai))
            .setMessage(activity.getString(R.string.ui_stopping_cannot_recall_data_already_sent))
            .setNegativeButton(activity.getString(R.string.ui_stop)) { _, _ -> request.cancel() }
            .setOnCancelListener { request.cancel() }.create()
        progress.show()
        Thread({
            val result = runCatching { request.transcribe(audio, key, approvedLength) }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed || !progress.isShowing) return@runOnUiThread
                progress.dismiss()
                result.onSuccess { rendered(activity, audio, it, save) }.onFailure {
                    tell(activity, (it as? AudioTranscription.Failure)?.shown(activity) ?: activity.getString(R.string.ui_could_not_transcribe_the_recording))
                }
            }
        }, "penlens-audio-transcribe").apply { isDaemon = true }.start()
    }

    private fun rendered(activity: Activity, audio: File, text: String, save: (String, String) -> Unit) {
        val inset = (20 * activity.resources.displayMetrics.density).toInt()
        val display = TextView(activity).apply {
            this.text = text
            textSize = 15f
            setTextIsSelectable(true)
            setPadding(inset, inset, inset, inset)
        }
        val view = ScrollView(activity).apply { addView(display) }
        val result = PenDialog.Builder(activity).setTitle(activity.getString(R.string.ui_recording_transcript)).setWidth(PenDialog.ROOMY).setView(view)
            .setNegativeButton(activity.getString(R.string.c_close), null).setNeutralButton(activity.getString(R.string.tool_copy), null)
            .setPositiveButton(activity.getString(R.string.ui_save_text), null).create()
        result.show()
        result.getButton(PenDialog.BUTTON_NEUTRAL).setOnClickListener {
            val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            if (clipboard == null) tell(activity, activity.getString(R.string.ui_clipboard_unavailable))
            else {
                val clip = ClipData.newPlainText("Penbrim ${activity.getString(R.string.ui_recording_transcript)}", text)
                if (Build.VERSION.SDK_INT >= 33)
                    clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
                if (runCatching { clipboard.setPrimaryClip(clip) }.isSuccess)
                    tell(activity, activity.getString(R.string.ui_transcript_copied_2))
                else tell(activity, activity.getString(R.string.ui_the_transcript_is_too_large_to_copy_save_it_as_text_instead))
            }
        }
        result.getButton(PenDialog.BUTTON_POSITIVE).setOnClickListener {
            val stem = audio.nameWithoutExtension.filter { it.isLetterOrDigit() || it in " _-" }.trim().take(72)
                .ifBlank { "녹음" }
            save("$stem-전사.txt", text)
        }
    }

    private fun tell(context: Context, message: String?) =
        Toast.makeText(context, message.orEmpty(), Toast.LENGTH_LONG).show()
}
