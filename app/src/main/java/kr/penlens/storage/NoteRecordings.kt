package kr.penlens.storage

import android.content.Context
import android.media.MediaMetadataRetriever
import kr.penlens.audio.RecordingSessions
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode
import kr.penlens.error.requireCoded

class NoteRecordings(context: Context) {
    private val context = context.applicationContext
    private val storage = LocalNotebooks(this.context)
    private val lock get() = NotebookChanges.lock
    private val counters = context.getSharedPreferences("recording-numbers-v1", Context.MODE_PRIVATE)
    data class Item(val noteId: String, val file: File, val startedAt: Long, val number: Int, val title: String?,
                    val durationMillis: Long, val bytes: Long, val transcripts: List<Transcript>) {
        val name: String get() = title ?: "녹음 $number"
    }
    data class Transcript(val attachment: String, val engine: String, val at: Long)
    @Suppress("EXTENSION_SHADOWED_BY_MEMBER")
    val Item.name: String get() = title ?: "녹음 $number"

    fun label(item: Item, now: Long = System.currentTimeMillis()): String {
        val zone = ZoneId.systemDefault()
        val date = Instant.ofEpochMilli(item.startedAt).atZone(zone)
        val pattern = if (date.year == Instant.ofEpochMilli(now).atZone(zone).year) "M월 d일 a h:mm" else "yyyy년 M월 d일 a h:mm"
        return date.format(DateTimeFormatter.ofPattern(pattern, Locale.KOREAN))
    }
    fun exportFileName(item: Item): String = RecordingNames.safeTitle(item.name) + " " +
        Instant.ofEpochMilli(item.startedAt).atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH-mm", Locale.ROOT)) + ".m4a"

    fun list(noteId: String): List<Item> = synchronized(lock) {
        checkId(noteId)
        if (File(context.filesDir, "drive-only/$noteId.json").exists()) return@synchronized emptyList()
        val index = load(noteId)
        index.recordings.filter { audio(noteId, it.file).isFile }.sortedBy { it.file.removeSuffix(".m4a").toLong() }
            .map { item(noteId, it) }
    }
    fun nextNumber(noteId: String): Int = synchronized(lock) { checkId(noteId); load(noteId).next }
    fun register(noteId: String, file: File): Item? = synchronized(lock) {
        checkId(noteId)
        if (File(context.filesDir, "drive-only/$noteId.json").exists()) return@synchronized null
        if (!RecordingNames.recording(file.name) || file.canonicalFile != audio(noteId, file.name).canonicalFile || !file.isFile)
            return@synchronized null
        load(noteId).recordings.firstOrNull { it.file == file.name }?.let { item(noteId, it) }
    }
    fun rename(noteId: String, startedAt: Long, title: String?): Item? = synchronized(lock) {
        checkId(noteId)
        val clean = title?.trim()?.ifEmpty { null }
        requireCoded(clean == null || (clean.length <= 120 && clean.none { it.isISOControl() }), ErrorCode.TRN_530)
        val index = load(noteId)
        val row = index.recordings.firstOrNull { it.file == "$startedAt.m4a" && audio(noteId, it.file).isFile } ?: return@synchronized null
        val updated = row.copy(title = clean)
        write(noteId, index.copy(recordings = index.recordings.map { if (it.file == row.file) updated else it }))
        item(noteId, updated)
    }
    fun delete(noteId: String, startedAt: Long): Boolean = synchronized(lock) {
        checkId(noteId)
        val index = load(noteId)
        val file = audio(noteId, "$startedAt.m4a")
        val raw = audio(noteId, "$startedAt.aac")
        val owner = Any()
        if (!RecordingSessions.reserve(raw, owner)) return@synchronized false
        try {
            val row = index.recordings.firstOrNull { it.file == file.name } ?: return@synchronized false
            if (!file.isFile) return@synchronized false
            val journal = deletion(noteId, startedAt)
            publish(journal, RecordingNames.encode(index.copy(recordings = listOf(row))))
            finishDelete(noteId, startedAt, row)
            write(noteId, index.copy(recordings = index.recordings.filter { it.file != row.file }))
            journal.delete()
            true
        } finally { RecordingSessions.release(raw, owner) }
    }

    internal fun recover(noteId: String, installed: Boolean = false) = synchronized(lock) {
        checkId(noteId)
        if (File(attachments(noteId), RecordingDeletions.NAME).exists() ||
            File(context.filesDir, "recording-deletions/$noteId").listFiles().orEmpty().isNotEmpty() ||
            File(context.filesDir, "recording-imports/$noteId").listFiles().orEmpty().isNotEmpty()) load(noteId, installed)
        Unit
    }
    internal fun mergeDeletions(noteId: String, incoming: Set<String>) = synchronized(lock) {
        checkId(noteId)
        if (File(context.filesDir, "drive-only/$noteId.json").exists()) throw CodedIOException(ErrorCode.TRN_531)
        val old = RecordingDeletions.read(attachments(noteId))
        if (!old.containsAll(incoming)) {
            RecordingDeletions.write(attachments(noteId), old + incoming, staging())
            changed(noteId)
        }
        recover(noteId)
    }
    fun exportCopy(item: Item): File = synchronized(lock) {
        val current = register(item.noteId, item.file) ?: throw CodedIOException(ErrorCode.TRN_532)
        val exports = File(context.cacheDir, "exports")
        val dayAgo = System.currentTimeMillis() - 86_400_000L
        exports.listFiles().orEmpty().filter { it.isDirectory && EXPORT_DIR.matches(it.name) && it.lastModified() < dayAgo }
            .forEach { it.deleteRecursively() }
        val dir = File(exports, java.util.UUID.randomUUID().toString()).apply { mkdirs() }
        File(dir, exportFileName(current)).also { out ->
            try { current.file.inputStream().use { input -> out.outputStream().use { input.copyTo(it) } } }
            catch (e: Exception) { out.delete(); dir.delete(); throw e }
        }
    }
    fun saveTranscript(noteId: String, item: Item, text: String, engine: String): String = synchronized(lock) {
        checkId(noteId)
        var at = System.currentTimeMillis()
        val used = load(noteId).recordings.flatMap { it.transcripts }.map { it.at }.toSet()
        while (at in used) at++
        saveTranscriptOnce(noteId, item, text, engine, at)
    }

    internal fun saveTranscriptOnce(noteId: String, item: Item, text: String, engine: String, at: Long): String = synchronized(lock) {
        checkId(noteId)
        require(item.noteId == noteId && (engine in listOf("device", "mac", "openai") || engine in RecordingNames.servers) && at > 0)
        require(text.isNotBlank() && text.length <= 2_000_000 && text.toByteArray(Charsets.UTF_8).size <= 4 * 1024 * 1024)
        val index = load(noteId)
        val row = index.recordings.firstOrNull { it.file == item.file.name && audio(noteId, it.file).isFile }
            ?: throw CodedIOException(ErrorCode.TRN_533)
        row.transcripts.firstOrNull { it.engine == engine && it.at == at }?.let {
            if (!File(attachments(noteId), it.file).isFile) {
                publish(File(attachments(noteId), it.file), text.toByteArray(Charsets.UTF_8))
                changed(noteId)
            }
            return@synchronized it.file
        }
        requireCoded(row.transcripts.size < RecordingNames.MAX_TRANSCRIPTS, ErrorCode.TRN_534)
        val journal = File(context.filesDir, "recording-imports/$noteId/${item.startedAt}-$engine-$at.json")
        val name = if (journal.exists()) {
            JSONObject(RecordingNames.read(journal, 2048).toString(Charsets.UTF_8)).getString("file").also {
                require(RecordingNames.attachment(it) && it.endsWith(".txt"))
            }
        } else {
            val engineLabel = when (engine) {
                "device" -> "기기"
                "mac" -> "맥"
                "groq" -> "Groq"
                "local" -> "로컬"
                "compatible" -> "호환 API"
                else -> "OpenAI"
            }
            "$at-${RecordingNames.safeTitle(row.title ?: "녹음 ${row.number}")} $engineLabel 전사.txt".also {
                requireCoded(!File(attachments(noteId), it).exists(), ErrorCode.TRN_535)
                publish(journal, JSONObject().put("file", it).toString().toByteArray(Charsets.UTF_8))
            }
        }
        publish(File(attachments(noteId), name), text.toByteArray(Charsets.UTF_8))
        val updated = row.copy(transcripts = row.transcripts + RecordingNames.Link(name, engine, at))
        write(noteId, index.copy(recordings = index.recordings.map { if (it.file == row.file) updated else it }))
        journal.delete()
        name
    }

    private fun load(id: String, installed: Boolean = false): RecordingNames.Index {
        if (!installed && File(context.filesDir, "drive-only/$id.json").exists()) throw CodedIOException(ErrorCode.TRN_531)
        val pending = File(context.filesDir, "recording-deletions/$id").listFiles().orEmpty().filter { it.name.matches(Regex("[0-9]{10,19}[.]json")) }
        for (journal in pending) {
            val row = RecordingNames.parse(RecordingNames.read(journal)).recordings.single()
            reservedDelete(id, row.file.removeSuffix(".m4a").toLong()) { finishDelete(id, row.file.removeSuffix(".m4a").toLong(), row) }
        }
        val names = File(attachments(id), RecordingNames.NAME)
        val old = runCatching { RecordingNames.parse(RecordingNames.read(names)) }.getOrNull()
        val deleted = RecordingDeletions.read(attachments(id))
        val present = storage.recordings(id).listFiles().orEmpty().map { it.name.substringBefore('.') + ".m4a" }.toSet() +
            old?.recordings.orEmpty().map { it.file }
        for (file in deleted.intersect(present)) {
            val start = file.removeSuffix(".m4a").toLong()
            val row = old?.recordings?.firstOrNull { it.file == file } ?: RecordingNames.Row(file, 1, null, emptyList())
            reservedDelete(id, start) { finishDelete(id, start, row, remember = false) }
        }
        val files = storage.recordings(id).listFiles().orEmpty().filter {
            it.isFile && RecordingNames.recording(it.name) && it.canonicalFile.parentFile == it.parentFile.canonicalFile
        }.sortedBy { it.name.removeSuffix(".m4a").toLong() }
        require(files.size <= RecordingNames.MAX_RECORDINGS)
        var next = old?.next ?: 1
        var rows = files.map { f ->
            old?.recordings?.firstOrNull { it.file == f.name } ?: run {
                requireCoded(next < Int.MAX_VALUE, ErrorCode.TRN_536)
                RecordingNames.Row(f.name, next++, null, legacyLinks(id, f))
            }
        }
        next = maxOf(next, counters.getString(id, "1")?.toIntOrNull() ?: 1)
        val imports = imports(id)
        for (saved in imports) {
            val row = rows.firstOrNull { it.file == "${saved.start}.m4a" }
            val attachment = File(attachments(id), saved.name)
            if (row == null) {
                if (attachment.exists()) { removeTree(attachment); changed(id) }
            } else if (attachment.isFile && row.transcripts.none { it.file == saved.name }) {
                require(row.transcripts.size < RecordingNames.MAX_TRANSCRIPTS)
                require(rows.none { r -> r.transcripts.any { it.file == saved.name } })
                val recovered = row.copy(transcripts = row.transcripts + RecordingNames.Link(saved.name, saved.engine, saved.at))
                rows = rows.map { if (it.file == row.file) recovered else it }
            }
        }
        val index = RecordingNames.Index(next, rows)
        if (old != index && (files.isNotEmpty() || names.exists() || pending.isNotEmpty()))
            write(id, index, touch = pending.isNotEmpty() || imports.isNotEmpty() || deleted.isNotEmpty())
        pending.forEach(::removeTree)
        imports.forEach { removeTree(it.journal) }
        return index
    }
    private fun legacyLinks(id: String, file: File): List<RecordingNames.Link> = attachments(id).listFiles().orEmpty()
        .filter { it.isFile && it.name.matches(Regex("[0-9]{10,19}-${Regex.escape(file.nameWithoutExtension)}-전사[.]txt")) }
        .take(RecordingNames.MAX_TRANSCRIPTS).map { RecordingNames.Link(it.name, "openai", it.name.substringBefore('-').toLong()) }
    private fun item(id: String, row: RecordingNames.Row): Item {
        val file = audio(id, row.file)
        val duration = runCatching {
            MediaMetadataRetriever().use { it.setDataSource(file.path); it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0 }
        }.getOrDefault(0).coerceAtLeast(0)
        return Item(id, file, row.file.removeSuffix(".m4a").toLong(), row.number, row.title, duration, file.length(),
            row.transcripts.map { Transcript(it.file, it.engine, it.at) })
    }
    private fun write(id: String, index: RecordingNames.Index, touch: Boolean = true) {
        publish(File(attachments(id), RecordingNames.NAME), RecordingNames.encode(index))
        changed(id)
        if (!counters.edit().putString(id, index.next.toString()).commit()) throw CodedIOException(ErrorCode.TRN_537)
        if (touch) storage.notebooks().firstOrNull { it.id == id }?.let { storage.save(it.copy(modified = maxOf(System.currentTimeMillis(), it.modified + 1))) }
    }
    private fun changed(id: String) {
        context.getSharedPreferences("cloud-notebooks-v1", Context.MODE_PRIVATE).edit().remove("snap/$id").apply()
        NotebookChanges.changed(context.filesDir, id, "attach/${RecordingNames.NAME}", "attach/${RecordingDeletions.NAME}")
    }
    private data class SavedImport(val journal: File, val start: Long, val engine: String, val at: Long, val name: String)
    private fun imports(id: String): List<SavedImport> = File(context.filesDir, "recording-imports/$id").listFiles().orEmpty().mapNotNull { file ->
        val match = Regex("([0-9]{10,19})-(device|mac|openai|groq|local|compatible)-([0-9]{1,19})[.]json").matchEntire(file.name) ?: return@mapNotNull null
        val start = match.groupValues[1].toLong(); val at = match.groupValues[3].toLong()
        require(start > 0 && at > 0)
        val name = RecordingNames.string(RecordingNames.json(RecordingNames.read(file, 2048)).get("file"))
        require(RecordingNames.attachment(name) && name.endsWith(".txt"))
        SavedImport(file, start, match.groupValues[2], at, name)
    }
    private fun reservedDelete(id: String, start: Long, body: () -> Unit) {
        val raw = audio(id, "$start.aac"); val owner = Any()
        if (!RecordingSessions.reserve(raw, owner)) throw CodedIOException(ErrorCode.TRN_538)
        try { body() } finally { RecordingSessions.release(raw, owner) }
    }
    private fun finishDelete(id: String, start: Long, row: RecordingNames.Row, remember: Boolean = true) {
        val unfinished = imports(id).filter { it.start == start }
        if (remember) {
            val deleted = RecordingDeletions.read(attachments(id))
            if (row.file !in deleted) RecordingDeletions.write(attachments(id), deleted + row.file, staging())
        }
        val folder = storage.recordings(id)
        folder.listFiles().orEmpty().filter {
            it.name == "$start.m4a" || it.name == "$start.aac" || it.name.startsWith("$start.m4a.") || it.name.startsWith("$start.aac.")
        }.forEach { removeTree(it) }
        (row.transcripts.map { it.file } + unfinished.map { it.name }).distinct().forEach { name ->
            val f = File(attachments(id), name)
            if (f.exists() && !f.delete()) throw CodedIOException(ErrorCode.TRN_539)
        }
        unfinished.forEach { removeTree(it.journal) }
        changed(id)
    }
    private fun staging() = File(context.filesDir, "recording-staging")
    private fun publish(file: File, bytes: ByteArray) = RecordingNames.atomic(file, bytes, staging())
    private fun deletion(id: String, start: Long) = File(context.filesDir, "recording-deletions/$id/$start.json")
    private fun removeTree(file: File) {
        if (!java.nio.file.Files.isSymbolicLink(file.toPath()) && file.isDirectory) file.listFiles().orEmpty().forEach(::removeTree)
        if (!file.delete() && file.exists()) throw CodedIOException(ErrorCode.TRN_540)
    }
    private fun attachments(id: String) = storage.attachments(id)
    private fun audio(id: String, name: String) = File(storage.recordings(id), name)
    private fun checkId(id: String) { require(RecordingNames.ID.matches(id)) }

    private companion object {
        val EXPORT_DIR = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}
