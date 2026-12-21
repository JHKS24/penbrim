package kr.penlens.tutor

import kr.penlens.domain.Region
import kr.penlens.storage.NotebookChanges
import kr.penlens.storage.StoredPageOrder
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal data class TutorSession(val id: String, val at: Long, val slot: Int, val page: Int, val kind: String,
    val question: String, val by: String, val raw: String, val steps: List<TutorLogStep>, val pinned: Boolean = false)
internal data class TutorLogStep(val region: Region?, val mark: String)
internal data class TutorMemoryEntry(val id: String, val at: Long, val tag: String, val text: String)
internal data class TutorLog(val keep: Boolean? = null, val sessions: List<TutorSession> = emptyList(),
    val memory: List<TutorMemoryEntry> = emptyList())

internal class TutorLogStore(private val documents: File, private val onChoice: (String, Boolean) -> Unit = { _, _ -> }) {
    fun read(noteId: String): TutorLog = runCatching {
        val f = File(documents, "$noteId-attachments/$NAME")
        if (!f.isFile || f.length() > MAX_BYTES) TutorLog() else decode(f.readText(Charsets.UTF_8))
    }.getOrDefault(TutorLog())

    fun choose(noteId: String, keep: Boolean) {
        update(noteId) { it.copy(keep = keep, sessions = if (keep) it.sessions else emptyList()) }
        onChoice(noteId, keep)
    }
    fun append(noteId: String, session: TutorSession): Boolean = synchronized(NotebookChanges.lock) {
        val log = read(noteId)
        if (log.keep != true) return false
        val sessions = log.sessions.toMutableList()
        val index = sessions.indexOfFirst { it.id == session.id }
        if (index < 0) sessions.add(session) else sessions[index] = session
        save(noteId, log.copy(sessions = sessions)); true
    }
    fun pin(noteId: String, sessionId: String, pinned: Boolean) = synchronized(NotebookChanges.lock) {
        val log = read(noteId)
        val sessions = log.sessions.toMutableList()
        val index = sessions.indexOfFirst { it.id == sessionId }
        if (index < 0) return@synchronized
        sessions[index] = sessions[index].copy(pinned = pinned)
        save(noteId, log.copy(sessions = sessions))
    }
    fun removeSession(noteId: String, id: String) = update(noteId) { it.copy(sessions = it.sessions.filterNot { s -> s.id == id }) }
    fun remember(noteId: String, tag: String, text: String): TutorMemoryEntry = synchronized(NotebookChanges.lock) {
        val entry = TutorMemoryEntry(UUID.randomUUID().toString(), System.currentTimeMillis(), tag, text)
        val log = read(noteId)
        if (log.memory.size >= 200) throw CodedIOException(ErrorCode.CHT_580)
        save(noteId, log.copy(memory = log.memory + entry)); entry
    }
    fun forget(noteId: String, memoryId: String) = update(noteId) { it.copy(memory = it.memory.filterNot { m -> m.id == memoryId }) }
    fun memoryEverywhere(allNoteIds: List<String>): List<TutorMemoryEntry> = allNoteIds.flatMap { read(it).memory }
    fun contextFor(log: TutorLog, slot: Int, budget: Int = 3000, excludingSessionIds: Set<String> = emptySet()) = Companion.contextFor(log, slot, budget, excludingSessionIds)

    private fun update(noteId: String, change: (TutorLog) -> TutorLog) = synchronized(NotebookChanges.lock) { save(noteId, change(read(noteId))) }
    private fun save(noteId: String, log: TutorLog) {
        var kept = log.copy(sessions = cappedSessions(log.sessions), memory = log.memory.sortedBy { it.at })
        var bytes = encode(kept).toByteArray(Charsets.UTF_8)
        while (bytes.size > MAX_BYTES && kept.sessions.isNotEmpty()) {
            kept = kept.copy(sessions = kept.sessions.toMutableList().apply { removeAt(indices.minBy { get(it).at }) })
            bytes = encode(kept).toByteArray(Charsets.UTF_8)
        }
        if (bytes.size > MAX_BYTES) throw CodedIOException(ErrorCode.CHT_581)
        val target = File(documents, "$noteId-attachments/$NAME")
        target.parentFile!!.mkdirs()
        val staging = File(documents, ".tutor-staging").apply { mkdirs() }
        StoredPageOrder.atomic(target, bytes, staging)
        NotebookChanges.changed(documents.parentFile!!, noteId, "attach/$NAME")
    }
    companion object {
        const val NAME = "penlens-tutor-v1.json"
        const val MAX_BYTES = 4 * 1024 * 1024
        fun isReservedFilename(name: String) = name == NAME
        private fun cappedSessions(sessions: List<TutorSession>): List<TutorSession> = sessions.toMutableList().apply {
            while (size > 300) removeAt(indices.minBy { get(it).at })
        }
        fun contextFor(log: TutorLog, slot: Int, budget: Int = 3000, excludingSessionIds: Set<String> = emptySet()): String {
            var out = ""
            for (s in log.sessions.filterNot { it.id in excludingSessionIds }.sortedWith(compareByDescending<TutorSession> { it.slot == slot }.thenByDescending { it.at })) {
                val part = "Q: ${s.question}\nA: ${TutorScript.plain(s.raw)}"
                val next = if (out.isEmpty()) part else "$out\n\n$part"
                if (next.length > budget) break
                out = next
            }
            return out
        }
        fun encode(log: TutorLog): String {
            val o = JSONObject().put("version", 1)
            log.keep?.let { o.put("keep", it) }
            o.put("sessions", JSONArray().also { a -> log.sessions.forEach { s ->
                a.put(JSONObject().put("id", s.id).put("at", s.at).put("slot", s.slot).put("page", s.page).put("kind", s.kind)
                    .put("question", s.question).put("by", s.by).put("raw", s.raw).put("steps", JSONArray().also { steps -> s.steps.forEach { step ->
                        steps.put(JSONObject().put("mark", step.mark).put("region", step.region?.let { r -> JSONArray(listOf(r.left, r.top, r.right, r.bottom)) } ?: JSONObject.NULL))
                    } }).also { if (s.pinned) it.put("pinned", true) })
            } })
            o.put("memory", JSONArray().also { a -> log.memory.forEach { m -> a.put(JSONObject().put("id", m.id).put("at", m.at).put("tag", m.tag).put("text", m.text)) } })
            return o.toString()
        }
        fun decode(raw: String): TutorLog {
            val o = JSONObject(raw)
            if (o.getInt("version") != 1) return TutorLog()
            fun rows(key: String): List<JSONObject> = o.getJSONArray(key).let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
            val sessions = rows("sessions").map { s ->
                val a = s.getJSONArray("steps")
                TutorSession(s.getString("id"), s.getLong("at"), s.getInt("slot"), s.getInt("page"), s.getString("kind"),
                    s.getString("question"), s.getString("by"), s.getString("raw"), (0 until a.length()).map { i ->
                        val step = a.getJSONObject(i); val r = step.optJSONArray("region")
                        TutorLogStep(r?.let { Region(it.getDouble(0).toFloat(), it.getDouble(1).toFloat(), it.getDouble(2).toFloat(), it.getDouble(3).toFloat()) }, step.getString("mark"))
                    }, if (s.has("pinned")) s.getBoolean("pinned") else false)
            }
            return TutorLog(if (o.has("keep")) o.getBoolean("keep") else null, cappedSessions(sessions),
                rows("memory").map { TutorMemoryEntry(it.getString("id"), it.getLong("at"), it.getString("tag"), it.getString("text")) }.sortedBy { it.at }.takeLast(200))
        }
    }
}
