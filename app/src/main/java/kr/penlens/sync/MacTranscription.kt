package kr.penlens.sync

import android.content.Context
import android.os.Handler
import android.os.Looper
import kr.penlens.storage.LocalNotebooks
import kr.penlens.storage.NoteRecordings
import kr.penlens.storage.NotebookChanges
import kr.penlens.storage.RecordingNames
import java.io.IOException
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode
import kr.penlens.error.requireCoded

class MacTranscription(context: Context, private val connected: () -> Boolean = {
    context.getSharedPreferences("penlens_connections_v1", Context.MODE_PRIVATE).getString("pref.drive.id", "").orEmpty().isNotBlank()
}) {
    private val context = context.applicationContext
    private val prefs = context.getSharedPreferences("mac-transcription-v1", Context.MODE_PRIVATE)
    private val recordings = NoteRecordings(context)
    private val storage = LocalNotebooks(context)
    private val main = Handler(Looper.getMainLooper())
    sealed interface State {
        object None : State
        data class Requested(val at: Long) : State
        data class Done(val attachment: String) : State
    }
    @Volatile var onImported: ((noteId: String, item: NoteRecordings.Item, attachment: String) -> Unit)? = null
    fun available(): Boolean = connected()
    fun request(noteId: String, item: NoteRecordings.Item, language: String) = synchronized(lock) {
        requireCoded(available(), ErrorCode.TRN_544)
        require(item.noteId == noteId && TranscriptionProtocol.language(language))
        requireCoded(recordings.register(noteId, item.file) != null, ErrorCode.TRN_532)
        val key = key(scope(), noteId, item.file.name)
        requireCoded(prefs.getString(key, null)?.let { it != "-" } == true || prefs.all.count {
            it.key.startsWith("request/${scope()}/") && it.value != "-"
        } < TranscriptionProtocol.MAX_ENTRIES, ErrorCode.TRN_545)
        val request = TranscriptionProtocol.Request(noteId, item.file.name, language, System.currentTimeMillis(), host())
        commit(key, TranscriptionProtocol.encodeRequests(listOf(request)).toString(Charsets.UTF_8))
        kr.penlens.storage.NotebookChanges.wakeSync(context.filesDir)
    }
    fun cancel(noteId: String, item: NoteRecordings.Item) = synchronized(lock) {
        require(item.noteId == noteId && RecordingNames.ID.matches(noteId) && RecordingNames.recording(item.file.name))
        commit(key(scope(), noteId, item.file.name), "-")
        kr.penlens.storage.NotebookChanges.wakeSync(context.filesDir)
    }
    fun state(noteId: String, item: NoteRecordings.Item): State = synchronized(lock) {
        require(item.noteId == noteId)
        val saved = prefs.getString(key(scope(), noteId, item.file.name), null)
        if (saved != null && saved != "-") return@synchronized State.Requested(TranscriptionProtocol.requests(saved.toByteArray(Charsets.UTF_8)).single().at)
        recordings.register(noteId, item.file)?.transcripts?.lastOrNull { it.engine == "mac" }
            ?.let { State.Done(it.attachment) } ?: State.None
    }
    private fun host(): String = SyncInstallation.host(context)
    private fun scope(): String {
        val account = context.getSharedPreferences("penlens_connections_v1", Context.MODE_PRIVATE).getString("pref.drive.id", "").orEmpty()
        return if (account.isBlank()) prefs.getString("scope", "").orEmpty() else java.security.MessageDigest.getInstance("SHA-256")
            .digest("google-drive\n$account".toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
    private fun key(scope: String, id: String, recording: String) = "request/$scope/$id/$recording"
    private fun commit(key: String, value: String) {
        if (!prefs.edit().putString(key, value).commit()) throw CodedIOException(ErrorCode.TRN_546)
    }
    internal fun exchange(folder: RemoteFolder, scope: String, onPublished: (String) -> Unit = {}): Int = SyncGate.run {
        synchronized(lock) {
            val edit = prefs.edit().putString("scope", scope)
            prefs.all.filterKeys { it.startsWith("request//") }.forEach { (k, v) ->
                edit.putString(k.replaceFirst("request//", "request/$scope/"), v as String).remove(k)
            }
            if (!edit.commit()) throw CodedIOException(ErrorCode.TRN_546)
        }
        var imported = 0
        val completed = prefs.all.filterKeys { it.startsWith("receipt/$scope/") }.values.flatMap {
            TranscriptionProtocol.requests((it as String).toByteArray(Charsets.UTF_8))
        }.toMutableList()
        val local = storage.notebooks().filter { !java.io.File(context.filesDir, "drive-only/${it.id}.json").exists() }
        val present = folder.presence()
        for (note in local) for (file in java.io.File(context.filesDir, "recordings/${note.id}").listFiles().orEmpty()
            .filter { it.isFile && RecordingNames.recording(it.name) }) {
            val name = TranscriptionProtocol.resultName(note.id, file.name)
            if (!present(name)) continue
            val reply = folder.get(name, TranscriptionProtocol.MAX_BYTES.toLong())
            if (reply.code == 404) continue
            val result = try { TranscriptionProtocol.result(reply.data, name) }
                catch (e: Exception) { throw CodedIOException(ErrorCode.TRN_547, cause = e) }
            val (item, attachment) = synchronized(NotebookChanges.lock) publication@{
                if (storage.notebooks().none { it.id == note.id } ||
                    java.io.File(context.filesDir, "drive-only/${note.id}.json").exists()) return@publication null
                val item = recordings.register(note.id, file) ?: return@publication null
                item to recordings.saveTranscriptOnce(note.id, item, result.text(), "mac", result.at)
            } ?: continue
            onPublished(note.id)
            val receipt = TranscriptionProtocol.Request(result.id, result.recording, result.language, result.at, host())
            commit("receipt/$scope/${result.id}/${result.recording}", TranscriptionProtocol.encodeRequests(listOf(receipt)).toString(Charsets.UTF_8))
            completed += receipt
            folder.acknowledge(name, reply.tag)
            synchronized(lock) {
                val localKey = key(scope, note.id, item.file.name)
                val queued = prefs.getString(localKey, null)?.takeIf { it != "-" }?.let { TranscriptionProtocol.requests(it.toByteArray(Charsets.UTF_8)).single() }
                if (queued == null || (queued.language == result.language && queued.at <= result.at)) commit(localKey, "-")
            }
            imported++
            if (item.transcripts.none { it.attachment == attachment }) main.post { onImported?.invoke(note.id, item, attachment) }
        }
        val mine = host()
        repeat(4) {
            val before = folder.get(TranscriptionProtocol.REQUESTS, TranscriptionProtocol.MAX_BYTES.toLong())
            val old = if (before.code == 404) emptyList() else TranscriptionProtocol.requests(before.data)
            val (values, desired) = synchronized(lock) {
                val values = prefs.all.filterKeys { it.startsWith("request/$scope/") }
                val desired = values.mapNotNull { (_, value) -> (value as? String)?.takeIf { it != "-" } }
                    .flatMap { TranscriptionProtocol.requests(it.toByteArray(Charsets.UTF_8)) }.filter { request ->
                        val exists = completed.none { it.id == request.id && it.recording == request.recording && it.language == request.language && it.at >= request.at } &&
                            storage.notebooks().any { it.id == request.id } &&
                            (java.io.File(context.filesDir, "drive-only/${request.id}.json").exists() || java.io.File(context.filesDir, "recordings/${request.id}/${request.recording}").isFile)
                        if (!exists) commit(key(scope, request.id, request.recording), "-")
                        exists
                    }
                values to desired
            }
            val merged = old.filter { request ->
                !(request.host == mine && key(scope, request.id, request.recording) in values) &&
                    completed.none { it.id == request.id && it.recording == request.recording && it.language == request.language && it.at >= request.at }
            } + desired
            if (merged == old) return@run imported
            val bytes = TranscriptionProtocol.encodeRequests(merged)
            if (folder.putIndex(TranscriptionProtocol.REQUESTS, bytes, before.tag) != 412) {
                val verify = TranscriptionProtocol.requests(folder.get(TranscriptionProtocol.REQUESTS, TranscriptionProtocol.MAX_BYTES.toLong()).data)
                if (verify.toSet() == merged.toSet()) return@run imported
            }
        }
        throw CodedIOException(ErrorCode.TRN_548)
    }

    internal fun migrate(from: RemoteFolder, to: RemoteFolder, transition: String): List<String> = SyncGate.run {
        val request = from.get(TranscriptionProtocol.REQUESTS, TranscriptionProtocol.MAX_BYTES.toLong())
        val entries = if (request.code == 404) emptyList() else TranscriptionProtocol.requests(request.data)
        val names = (storage.notebooks().flatMap { book -> java.io.File(context.filesDir, "recordings/${book.id}").listFiles().orEmpty()
            .filter { it.isFile && RecordingNames.recording(it.name) }.map { TranscriptionProtocol.resultName(book.id, it.name) } } +
            entries.map { TranscriptionProtocol.resultName(it.id, it.recording) } +
            ((from as? DriveFolder)?.names().orEmpty().filter { TranscriptionProtocol.RESULT_NAME.matches(it) })).toSet()
        val copied = mutableListOf<String>()
        for (name in names) {
            val source = from.get(name, TranscriptionProtocol.MAX_BYTES.toLong())
            if (source.code == 404) continue
            TranscriptionProtocol.result(source.data, name)
            val existing = to.get(name, TranscriptionProtocol.MAX_BYTES.toLong())
            if (existing.code == 404 && to.putIndex(name, source.data, null) == 412) throw CodedIOException(ErrorCode.TRN_549)
            if (existing.code != 404 && !existing.data.contentEquals(source.data)) throw CodedIOException(ErrorCode.TRN_550)
            copied += name
        }
        if (request.code != 404) {
            migrateRequests(entries, to, transition)
            copied += TranscriptionProtocol.REQUESTS
        }
        copied
    }

    private fun migrateRequests(source: List<TranscriptionProtocol.Request>, to: RemoteFolder, transition: String) {
        fun hash(bytes: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val prefix = "transition/${hash(transition.toByteArray(Charsets.UTF_8))}"
        fun rows(key: String) = prefs.getString("$prefix/$key", null)?.let { TranscriptionProtocol.requests(it.toByteArray(Charsets.UTF_8)) }
        fun encoded(rows: List<TranscriptionProtocol.Request>) = TranscriptionProtocol.encodeRequests(rows).toString(Charsets.UTF_8)
        fun checked(edit: android.content.SharedPreferences.Editor) {
            if (!edit.commit()) throw CodedIOException(ErrorCode.TRN_551)
        }
        fun finishPlan() = checked(prefs.edit()
            .putString("$prefix/source", checkNotNull(prefs.getString("$prefix/plan-source", null)))
            .putString("$prefix/target", checkNotNull(prefs.getString("$prefix/plan-target", null)))
            .remove("$prefix/before").remove("$prefix/plan-source").remove("$prefix/plan-target"))
        fun rowKey(row: TranscriptionProtocol.Request) = Triple(row.id, row.recording, row.host)
        repeat(4) {
            val reply = to.get(TranscriptionProtocol.REQUESTS, TranscriptionProtocol.MAX_BYTES.toLong())
            val current = if (reply.code == 404) emptyList() else TranscriptionProtocol.requests(reply.data)
            val fingerprint = if (reply.code == 404) "missing" else "${reply.tag.orEmpty()}/${hash(reply.data)}"
            val prepared = prefs.getString("$prefix/before", null)
            if (prepared != null) {
                if (prepared == fingerprint) {
                    val bytes = checkNotNull(prefs.getString("$prefix/plan-target", null)).toByteArray(Charsets.UTF_8)
                    if (to.putIndex(TranscriptionProtocol.REQUESTS, bytes, reply.tag) == 412) return@repeat
                }
                finishPlan()
                return@repeat
            }
            val beforeSource = rows("source")?.associateBy(::rowKey)
            val beforeTarget = rows("target")?.associateBy(::rowKey).orEmpty()
            val desired = current.associateBy(::rowKey).toMutableMap()
            val incoming = source.associateBy(::rowKey)
            if (beforeSource == null) {
                incoming.forEach { (key, row) ->
                    if (desired[key]?.at?.let { it >= row.at } != true) desired[key] = row
                }
            } else {
                for (key in beforeSource.keys + incoming.keys) {
                    if (beforeSource[key] != incoming[key] && desired[key] == beforeTarget[key]) {
                        incoming[key]?.let { desired[key] = it } ?: desired.remove(key)
                    }
                }
            }
            val target = desired.values.toList()
            val sourceText = encoded(source); val targetText = encoded(target)
            if (target.toSet() == current.toSet() && reply.code != 404) {
                checked(prefs.edit().putString("$prefix/source", sourceText).putString("$prefix/target", targetText))
                return
            }
            checked(prefs.edit().putString("$prefix/plan-source", sourceText).putString("$prefix/plan-target", targetText)
                .putString("$prefix/before", fingerprint))
            if (to.putIndex(TranscriptionProtocol.REQUESTS, targetText.toByteArray(Charsets.UTF_8), reply.tag) == 412) {
                checked(prefs.edit().remove("$prefix/before").remove("$prefix/plan-source").remove("$prefix/plan-target"))
                return@repeat
            }
            finishPlan()
            return
        }
        throw CodedIOException(ErrorCode.TRN_548)
    }
    companion object { private val lock = Any() }
}
