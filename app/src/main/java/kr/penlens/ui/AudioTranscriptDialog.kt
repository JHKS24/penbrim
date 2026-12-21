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
import kr.penlens.assist.TranscriptionRequest
import kr.penlens.assist.TranscriptionTarget

internal object AudioTranscriptDialog {
    fun show(activity: Activity, audio: File, target: TranscriptionTarget,
             save: (suggestedName: String, text: String) -> Unit) {
        val validation = runCatching { AudioTranscription.validateRecording(audio, target.engine) }
        if (validation.isFailure) {
            tell(activity, (validation.exceptionOrNull() as? AudioTranscription.Failure)?.shown(activity) ?: activity.getString(R.string.ui_could_not_open_the_recording))
            return
        }
        val approvedLength = audio.length()
        val price = when {
            target.peer != null -> R.string.speech_mac_price
            target.address.startsWith("http:") -> R.string.speech_local_http
            else -> R.string.speech_remote_price
        }
        val detail = activity.getString(R.string.audio_request_metadata, audio.name,
            NumberFormat.getIntegerInstance(activity.resources.configuration.locales[0]).format(approvedLength), target.destination)
        PenDialog.Builder(activity).setTitle(activity.getString(R.string.ui_transcribe_recording))
            .setMessage(detail + "\n\n" + activity.getString(R.string.speech_send_file, target.destination) + "\n" + activity.getString(price))
            .setNegativeButton(activity.getString(R.string.c_cancel), null)
            .setPositiveButton(activity.getString(R.string.speech_send)) { _, _ -> run(activity, audio, target, approvedLength, save) }.show()
    }

    private fun run(activity: Activity, audio: File, target: TranscriptionTarget, approvedLength: Long,
                    save: (String, String) -> Unit) {
        val request = TranscriptionRequest(target)
        val progress = PenDialog.Builder(activity).setTitle(activity.getString(R.string.speech_sending_title, target.name))
            .setMessage(activity.getString(R.string.ui_stopping_cannot_recall_data_already_sent))
            .setNegativeButton(activity.getString(R.string.ui_stop)) { _, _ -> request.cancel() }
            .setOnCancelListener { request.cancel() }.create()
        progress.show()
        Thread({
            val result = runCatching { request.transcribe(audio, approvedLength) }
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
