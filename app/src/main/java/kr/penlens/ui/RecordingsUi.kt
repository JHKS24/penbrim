package kr.penlens.ui

import kr.penlens.R

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle
import android.text.InputType
import android.text.format.DateFormat
import android.view.WindowManager
import android.widget.EditText
import android.widget.ScrollView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import kr.penlens.assist.DeviceFileTranscriber
import kr.penlens.assist.LiveSpeech
import kr.penlens.storage.NoteRecordings
import kr.penlens.sync.MacTranscription

internal class RecordingsUi(
    private val activity: Activity,
    private val store: NoteRecordings,
    private val device: DeviceFileTranscriber,
    private val mac: MacTranscription,
    private val host: Host,
) {
    interface Host {
        fun recordingIn(noteId: String): Long?
        fun stopRecording()
        fun play(file: File)
        fun release(file: File)
        fun saveAs(item: NoteRecordings.Item)
        fun openAi(noteId: String, item: NoteRecordings.Item)
        fun lectureTranscript(file: File): Boolean
        fun attachment(noteId: String, name: String): File
        fun <T> work(job: () -> T, done: (Result<T>) -> Unit)
        fun changed(noteId: String, now: Boolean = false)
    }

    private var running: DeviceFileTranscriber.Job? = null

    fun dispose() { running?.cancel(); running = null }

    fun rows(noteId: String, items: List<NoteRecordings.Item>, next: Int): List<Pair<String, () -> Unit>> {
        val rows = ArrayList<Pair<String, () -> Unit>>()
        host.recordingIn(noteId)?.let { start ->
            rows += activity.getString(R.string.recording_active, next, clock(start)) to { confirmStop() }
        }
        items.forEach { item ->
            val length = duration(item.durationMillis)
            val waiting = mac.state(noteId, item) is MacTranscription.State.Requested
            rows += buildString {
                append(displayName(item)).append(", ").append(clock(item.startedAt, includeDate = true))
                if (length.isNotEmpty()) append(" (").append(length).append(')')
                if (waiting) append(activity.getString(R.string.recording_waiting_suffix))
            } to { actions(noteId, item) }
        }
        return rows
    }

    fun linkedAttachments(items: List<NoteRecordings.Item>): Set<String> =
        items.flatMap { item -> item.transcripts.map { it.attachment } }.toSet()

    private fun confirmStop() {
        PenDialog.Builder(activity).setTitle(activity.getString(R.string.insert_stop_record))
            .setMessage(activity.getString(R.string.ui_finish_this_recording_and_save_it_on_the_device))
            .setNegativeButton(activity.getString(R.string.ui_keep_recording), null)
            .setPositiveButton(activity.getString(R.string.ui_finish)) { _, _ -> host.stopRecording() }.show()
    }

    fun actions(noteId: String, item: NoteRecordings.Item) {
        val entries = ArrayList<Pair<String, () -> Unit>>()
        entries += activity.getString(R.string.ui_play) to { host.play(item.file) }
        entries += activity.getString(R.string.c_rename) to { rename(noteId, item) }
        entries += activity.getString(R.string.ui_export_to_file) to { host.saveAs(item) }
        entries += activity.getString(R.string.library_sel_share) to { share(item) }
        entries += activity.getString(R.string.ui_transcribe_on_this_device_free_offline) to { transcribeHere(noteId, item) }
        entries += when (val state = mac.state(noteId, item)) {
            is MacTranscription.State.Requested -> activity.getString(R.string.recording_waiting_request, clock(state.at)) to { cancelMac(noteId, item) }
            else -> activity.getString(R.string.ui_transcribe_on_mac) to { transcribeOnMac(noteId, item) }
        }
        entries += activity.getString(R.string.ui_transcribe_with_openai_api_charges) to { host.openAi(noteId, item) }
        item.transcripts.sortedBy { it.at }.forEach { t ->
            entries += activity.getString(R.string.recording_view_transcript, engine(t.engine), clock(t.at)) to { openTranscript(noteId, item, t) }
        }
        if (kr.penlens.assist.TranscriptFile.of(item.file).isFile)
            entries += activity.getString(R.string.ui_view_lecture_transcript) to { host.lectureTranscript(item.file) }
        entries += activity.getString(R.string.ui_delete) to { delete(noteId, item) }
        val length = duration(item.durationMillis)
        PenDialog.Builder(activity).setTitle(displayName(item))
            .setMessage(clock(item.startedAt, includeDate = true) + if (length.isEmpty()) "" else ", $length")
            .setItems(entries.map { it.first }.toTypedArray()) { _, which -> entries[which].second() }
            .setNegativeButton(activity.getString(R.string.c_close), null).show()
    }

    private fun rename(noteId: String, item: NoteRecordings.Item) {
        val field = EditText(activity).apply {
            setText(item.title.orEmpty()); setSelectAllOnFocus(true); isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            hint = activity.getString(R.string.recording_name, item.number)
        }
        val box = Ui(activity).stack().apply { Ui(activity).pad(this, 24, 0, 24, 8); addView(field) }
        val dialog = PenDialog.Builder(activity).setTitle(activity.getString(R.string.c_rename))
            .setMessage(activity.getString(R.string.recording_name_reset, activity.getString(R.string.recording_name, item.number)))
            .setView(box)
            .setNegativeButton(activity.getString(R.string.c_cancel), null)
            .setPositiveButton(activity.getString(R.string.c_save)) { _, _ -> applyName(noteId, item, field.text.toString().trim().ifEmpty { null }) }
            .show()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        field.requestFocus()
    }

    private fun applyName(noteId: String, item: NoteRecordings.Item, title: String?) {
        host.work({ store.rename(noteId, item.startedAt, title) }) { result ->
            val renamed = result.getOrNull()
            tell(if (renamed != null) activity.getString(R.string.ui_renamed) else activity.getString(R.string.ui_could_not_rename_the_recording))
            if (renamed != null) host.changed(noteId)
        }
    }

    private fun share(item: NoteRecordings.Item) {
        host.work({ store.exportCopy(item) }) { result ->
            val copy = result.getOrNull() ?: return@work tell(activity.getString(R.string.ui_could_not_create_a_copy_to_share))
            val uri = androidx.core.content.FileProvider.getUriForFile(activity, "${activity.packageName}.note-files", copy)
            val send = Intent(Intent.ACTION_SEND).setType("audio/mp4").putExtra(Intent.EXTRA_STREAM, uri)
                .putExtra(Intent.EXTRA_TITLE, copy.name).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            send.clipData = ClipData.newRawUri(copy.name, uri)
            try { activity.startActivity(Intent.createChooser(send, activity.getString(R.string.ui_share_recording))) }
            catch (_: android.content.ActivityNotFoundException) { tell(activity.getString(R.string.ui_no_app_is_available_for_sharing)) }
        }
    }

    private fun delete(noteId: String, item: NoteRecordings.Item) {
        if (host.recordingIn(noteId) == item.startedAt) { tell(activity.getString(R.string.ui_finish_this_recording_before_deleting_it)); return }
        val made = item.transcripts.size
        val length = duration(item.durationMillis)
        PenDialog.Builder(activity).setTitle(activity.getString(R.string.recording_delete_title, displayName(item)))
            .setMessage(activity.getString(R.string.recording_delete_message, clock(item.startedAt, includeDate = true), if (length.isEmpty()) "" else " ($length)") +
                (if (made > 0) activity.resources.getQuantityString(R.plurals.recording_delete_transcripts, made, made) else "") +
                activity.getString(R.string.ui_this_cannot_be_undone_export_a_copy_first_if_you_want_to_keep_it))
            .setNegativeButton(activity.getString(R.string.c_cancel), null)
            .setPositiveButton(activity.getString(R.string.ui_delete)) { _, _ ->
                host.release(item.file)
                if (mac.state(noteId, item) is MacTranscription.State.Requested) runCatching { mac.cancel(noteId, item) }
                host.work({ store.delete(noteId, item.startedAt) }) { result ->
                    val gone = result.getOrDefault(false)
                    tell(if (gone) activity.getString(R.string.ui_recording_deleted) else activity.getString(R.string.ui_could_not_delete_the_recording_finish_recording_or_download_the_n))
                    if (gone) host.changed(noteId)
                }
            }.show()
    }

    private val prefs get() = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun pickLanguage(title: String, message: String, then: (String) -> Unit) {
        val last = prefs.getString(LANGUAGE, null) ?: LiveListening.KO
        val choices = listOf(LiveListening.KO to activity.getString(R.string.ui_transcribe_in_korean), LiveListening.EN to activity.getString(R.string.ui_transcribe_in_english)).sortedBy { if (it.first == last) 0 else 1 }
        PenDialog.Builder(activity).setTitle(title).setMessage(message)
            .setItems(choices.map { it.second }.toTypedArray()) { _, which ->
                val language = choices[which].first
                prefs.edit().putString(LANGUAGE, language).apply()
                then(language)
            }.setNegativeButton(activity.getString(R.string.c_cancel), null).show()
    }

    private fun languageName(language: String) = activity.getString(if (language == LiveListening.KO) R.string.set_lang_ko else R.string.set_lang_en)

    private fun transcribeHere(noteId: String, item: NoteRecordings.Item) {
        pickLanguage(activity.getString(R.string.ui_transcribe_on_this_device),
            activity.getString(R.string.ui_the_tablet_converts_speech_to_text_locally_free_of_charge) +
                activity.getString(R.string.ui_longer_recordings_take_more_time_keep_the_screen_on_during_transc)) { language ->
            device.availability(language) { available ->
                if (activity.isFinishing || activity.isDestroyed) return@availability
                when (available) {
                    LiveSpeech.Availability.ON_DEVICE -> runHere(noteId, item, language)
                    LiveSpeech.Availability.DOWNLOADABLE -> offerModel(noteId, item, language)
                    else -> tell(activity.getString(R.string.recording_no_recognizer, languageName(language)))
                }
            }
        }
    }

    private fun offerModel(noteId: String, item: NoteRecordings.Item, language: String) {
        val name = languageName(language)
        PenDialog.Builder(activity).setTitle(activity.getString(R.string.speech_download_title, name))
            .setMessage(activity.getString(R.string.recording_download_model, name) +
                activity.getString(R.string.ui_android_will_ask_you_to_confirm_the_download))
            .setNegativeButton(activity.getString(R.string.c_cancel), null)
            .setPositiveButton(activity.getString(R.string.ui_download)) { _, _ ->
                device.download(language) { ok, why ->
                    activity.runOnUiThread {
                        if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                        if (!ok) { tell(why ?: activity.getString(R.string.ui_could_not_download_the_model)); return@runOnUiThread }
                        device.availability(language) { now ->
                            if (now == LiveSpeech.Availability.ON_DEVICE) runHere(noteId, item, language)
                            else tell(activity.getString(R.string.recording_model_downloading, name))
                        }
                    }
                }
            }.show()
    }

    private fun runHere(noteId: String, item: NoteRecordings.Item, language: String) {
        if (running != null) { tell(activity.getString(R.string.ui_another_recording_is_being_transcribed_try_again_when_it_finishes)); return }
        var job: DeviceFileTranscriber.Job? = null
        var cancelled = false
        var ended = false
        val line = Ui(activity).text(activity.getString(R.string.ui_reading_recording), 15, Palette.muted)
        val progress = PenDialog.Builder(activity).setTitle(activity.getString(R.string.recording_transcribing, displayName(item)))
            .setView(line)
            .setCancelable(false)
            .setNegativeButton(activity.getString(R.string.ui_stop)) { _, _ -> cancelled = true; job?.cancel() }
            .create()
        progress.show()
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        fun finish() {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (progress.isShowing) progress.dismiss()
        }
        job = device.start(item.file, language, { processed, total ->
            if (total > 0) {
                val percent = (processed * 100 / total).coerceIn(0, 100)
                val elapsed = duration(processed).ifEmpty { activity.resources.getQuantityString(R.plurals.recording_seconds, 0, 0) }
                line.text = activity.getString(R.string.recording_transcription_progress, percent, duration(total), elapsed)
            }
        }) { outcome ->
            ended = true
            running = null
            finish()
            if (cancelled || activity.isFinishing || activity.isDestroyed) return@start
            outcome.onFailure { tell(it.message?.takeIf { m -> m.endsWith("요.") } ?: activity.getString(R.string.ui_could_not_transcribe)) }
            outcome.onSuccess { result ->
                val text = result.text().trim()
                if (text.isEmpty()) { tell(activity.getString(R.string.ui_no_speech_recognized_try_another_language)); return@onSuccess }
                host.work({ store.saveTranscript(noteId, item, text, "device") }) { saved ->
                    if (saved.isFailure) tell(activity.getString(R.string.ui_transcription_finished_but_the_transcript_could_not_be_saved)) else host.changed(noteId)
                    showText(activity.getString(R.string.recording_device_transcript, displayName(item)), text, if (saved.isSuccess) activity.getString(R.string.ui_transcript_saved_to_this_note_open_it_in_the_recordings_list) else null)
                }
            }
        }
        if (!ended) running = job
    }

    private fun transcribeOnMac(noteId: String, item: NoteRecordings.Item) {
        if (!mac.available()) {
            PenDialog.Builder(activity).setTitle(activity.getString(R.string.ui_transcribe_on_mac))
                .setMessage(activity.getString(R.string.ui_enable_google_drive_backup_on_this_tablet_to_transcribe_on_your_m) +
                    activity.getString(R.string.ui_connect_penlens_on_your_mac_to_the_same_google_account_the_mac_tr))
                .setPositiveButton(activity.getString(R.string.ui_ok), null).show()
            return
        }
        pickLanguage(activity.getString(R.string.ui_transcribe_on_mac),
            activity.getString(R.string.ui_penlens_transcribes_locally_on_your_mac_for_free_while_the_mac_ap) +
                activity.getString(R.string.ui_the_next_sync_adds_the_transcript_to_this_note)) { language ->
            host.work({ mac.request(noteId, item, language) }) { result ->
                if (result.isSuccess) host.changed(noteId, now = true)
                tell(if (result.isSuccess) activity.getString(R.string.ui_transcription_requested_leave_penlens_open_on_your_mac_to_finish)
                    else activity.getString(R.string.ui_could_not_request_mac_transcription_check_the_drive_connection))
            }
        }
    }

    private fun cancelMac(noteId: String, item: NoteRecordings.Item) {
        PenDialog.Builder(activity).setTitle(activity.getString(R.string.ui_cancel_mac_transcription))
            .setMessage(activity.getString(R.string.recording_cancel_mac, displayName(item)))
            .setNegativeButton(activity.getString(R.string.ui_keep_request), null)
            .setPositiveButton(activity.getString(R.string.ui_cancel_request)) { _, _ ->
                host.work({ mac.cancel(noteId, item) }) { result ->
                    tell(if (result.isSuccess) activity.getString(R.string.ui_mac_transcription_canceled) else activity.getString(R.string.ui_could_not_cancel))
                    if (result.isSuccess) host.changed(noteId, now = true)
                }
            }.show()
    }

    private fun openTranscript(noteId: String, item: NoteRecordings.Item, transcript: NoteRecordings.Transcript) {
        host.work({ host.attachment(noteId, transcript.attachment).readText(Charsets.UTF_8) }) { result ->
            val text = result.getOrNull() ?: return@work tell(activity.getString(R.string.ui_could_not_open_the_transcript))
            showText(activity.getString(R.string.recording_engine_transcript, displayName(item), engine(transcript.engine)), text, null)
        }
    }

    private fun showText(title: String, text: String, note: String?) {
        val ui = Ui(activity)
        val body = ui.text(text, 15).apply { setTextIsSelectable(true); setLineSpacing(0f, 1.2f) }
        val scroll = ScrollView(activity).apply { ui.pad(this, 24, 0, 24, 8); addView(body) }
        PenDialog.Builder(activity).setTitle(title).setMessage(note).setView(scroll).setWidth(PenDialog.ROOMY)
            .setNeutralButton(activity.getString(R.string.tool_copy)) { _, _ ->
                val clip = ClipData.newPlainText(title, text)
                clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
                val clipboard = activity.getSystemService(ClipboardManager::class.java)
                tell(if (runCatching { clipboard.setPrimaryClip(clip) }.isSuccess) activity.getString(R.string.ui_transcript_copied) else activity.getString(R.string.ui_could_not_copy_the_transcript))
            }
            .setPositiveButton(activity.getString(R.string.c_close), null).show()
    }

    private fun engine(name: String) = when (name) { "device" -> activity.getString(R.string.ui_device); "mac" -> activity.getString(R.string.ui_mac); "openai" -> "OpenAI"; else -> name }

    private fun displayName(item: NoteRecordings.Item) = item.title ?: activity.getString(R.string.recording_name, item.number)

    private fun clock(at: Long, includeDate: Boolean = false): String {
        val then = Calendar.getInstance().apply { timeInMillis = at }
        val now = Calendar.getInstance()
        val sameYear = then.get(Calendar.YEAR) == now.get(Calendar.YEAR)
        val sameDay = sameYear && then.get(Calendar.DAY_OF_YEAR) == now.get(Calendar.DAY_OF_YEAR)
        val date = when {
            includeDate && !sameYear -> "yMMMd"
            includeDate || !sameDay -> "MMMd"
            else -> ""
        }
        val locale = activity.resources.configuration.locales[0]
        val time = if (DateFormat.is24HourFormat(activity)) "Hm" else "hm"
        return SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, date + time), locale).format(then.time)
    }

    private fun duration(ms: Long): String {
        if (ms <= 0) return ""
        val total = ms / 1000
        val hours = total / 3600
        val minutes = total % 3600 / 60
        val seconds = total % 60
        fun unit(resource: Int, n: Long) = activity.resources.getQuantityString(resource, n.toInt(), n)
        return buildList {
            if (hours > 0) add(unit(R.plurals.recording_hours, hours))
            if (minutes > 0) add(unit(R.plurals.recording_minutes, minutes))
            if (hours == 0L && (seconds > 0 || minutes == 0L)) add(unit(R.plurals.recording_seconds, seconds))
        }.joinToString(" ")
    }

    private fun tell(message: String) = Toast.makeText(activity, message, Toast.LENGTH_LONG).show()

    companion object {
        private const val PREFS = "penlens-recordings-ui"
        private const val LANGUAGE = "transcribe-language"
    }
}
