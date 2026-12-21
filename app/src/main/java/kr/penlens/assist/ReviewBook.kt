package kr.penlens.assist

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kr.penlens.storage.NotebookChanges
import kr.penlens.sync.ReviewFiles
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal data class TextRevision(val at: Long, val text: String)

internal data class ReviewSession(
    val id: String,
    val at: Long,
    val origin: String,
    val original: String,
    val events: List<StudyTerm>,
    val edits: List<TextRevision> = emptyList(),
) {
    val latest get() = buildMap<String, StudyTerm> {
        for (term in events) {
            val key = term.heard.lowercase()
            if (term.action == "search" || term.action == "lookup" && get(key)?.action in listOf("save", "hold")) continue
            put(key, term)
        }
    }.values
    val lastChange get() = maxOf(at, events.maxOfOrNull { it.at } ?: 0, edits.lastOrNull()?.at ?: 0)
    val revised: String get() {
        val edit = edits.lastOrNull()
        val text = edit?.text ?: original
        val changes = latest.filter { it.saved && it.corrected && (edit == null || it.at > edit.at) }.associateBy { it.heard.lowercase() }
        if (changes.isEmpty()) return text
        val keys = changes.keys.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
        val token = Regex("(?<![\\p{L}\\d])(?:$keys)(?=(?:이란|이라는|에서|으로|은|는|가|이|을|를|에|와|과|의|도|란)?(?:[^\\p{L}\\d]|$))", RegexOption.IGNORE_CASE)
        return token.replace(text) { changes.getValue(it.value.lowercase()).word }
    }

    fun json(): JSONObject = JSONObject().put("id", id).put("at", at).put("origin", origin)
        .put("original", original).put("history", JSONArray(events.map { it.json() }))
        .put("edits", JSONArray(edits.map { JSONObject().put("at", it.at).put("text", it.text) }))
}

private fun StudyTerm.json() = JSONObject().put("at", at).put("action", action)
    .put("heard", heard).put("word", word).put("alternate", alternate)
    .put("sentence", sentence).put("meaning", meaning).put("source", source).put("link", link)

internal class ReviewBook(
    private val files: File, private val note: String,
    private val unreadable: (JSONException) -> Unit = { throw it },
) {
    private val dir = File(files, "documents/$note-attachments")

    fun list(): List<ReviewSession> = synchronized(NotebookChanges.lock) {
        ReviewFiles.migrate(files, note)
        dir.listFiles().orEmpty().filter { it.name.startsWith(ReviewFiles.PREFIX) }
            .groupBy { ReviewFiles.session(it.name) }.mapNotNull { (id, parts) ->
                if (id == null) null else read(id, parts)
            }.sortedWith(compareByDescending<ReviewSession> { it.at }.thenBy { it.id })
    }

    private fun read(id: String, parts: List<File>): ReviewSession? {
        val base = parts.firstOrNull { it.name == "${ReviewFiles.PREFIX}$id.json" } ?: return null
        val events = mutableListOf<StudyTerm>()
        val edits = mutableListOf<TextRevision>()
        val changes = mutableListOf<StudyTerm>()
        var session: ReviewSession? = null
        for (file in parts.sortedBy { it.name }) {
            try {
                val data = JSONObject(file.readText())
                if (file == base) session = ReviewSession(id, data.getLong("at"), data.getString("origin"),
                    data.getString("original"), events, edits)
                val history = data.getJSONArray("history")
                val target = if (file == base) events else changes
                for (i in 0 until history.length()) {
                    val item = history.getJSONObject(i)
                    target += StudyTerm(item.getString("heard"), item.getString("word"), item.getString("sentence"),
                        item.getString("meaning"), item.getString("alternate"), item.getString("source"),
                        item.getString("action"), item.getLong("at"))
                }
                data.optJSONArray("edits")?.let { revisions ->
                    for (i in 0 until revisions.length()) {
                        val item = revisions.getJSONObject(i)
                        edits += TextRevision(item.getLong("at"), item.getString("text"))
                    }
                }
            } catch (error: JSONException) { unreadable(error) }
        }
        events += changes.sortedBy { it.at }
        edits.sortBy { it.at }
        return session
    }

    fun add(origin: String, original: String, context: String, at: Long = System.currentTimeMillis()): ReviewSession {
        val learned = list().flatMap { it.latest }.filter { it.saved }.sortedBy { it.at }
        val session = ReviewSession(UUID.randomUUID().toString(), at, origin, original,
            StudyTerms.suggest(original, context, learned))
        write(session)
        return session
    }

    fun addWord(origin: String, entry: StudyTerm) =
        write(ReviewSession(UUID.randomUUID().toString(), entry.at, origin, "", listOf(entry)))

    private fun write(name: String, value: JSONObject) = synchronized(NotebookChanges.lock) {
        dir.mkdirs()
        val temp = File.createTempFile("speech-", ".tmp", dir.parentFile)
        try {
            temp.writeText(value.toString())
            NotebookChanges.willChange(files, note, "attach/$name")
            Files.move(temp.toPath(), dir.resolve(name).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            NotebookChanges.changed(files, note, "attach/$name")
        } finally { temp.delete() }
    }

    private fun write(session: ReviewSession) = write("${ReviewFiles.PREFIX}${session.id}.json", session.json())

    fun update(id: String, change: StudyTerm) = append(id, change, null)
    fun revise(id: String, text: String) = append(id, null, text.trim())

    private fun append(id: String, change: StudyTerm?, text: String?) = synchronized(NotebookChanges.lock) {
        val session = read(id, dir.listFiles().orEmpty().filter { ReviewFiles.session(it.name) == id }) ?: return
        val name = "${ReviewFiles.PREFIX}$id.$writer.json"
        val file = dir.resolve(name)
        val delta = if (file.exists()) JSONObject(file.readText())
            else JSONObject().put("history", JSONArray()).put("edits", JSONArray())
        val next = session.lastChange + 1
        if (change != null) {
            if (change.action == "lookup" && session.latest.any {
                it.heard.equals(change.heard, true) && (it.at > change.at || it.saved || it.action == "hold")
            }) return
            delta.getJSONArray("history").put(change.copy(at = maxOf(change.at, next)).json())
        } else {
            if (text.isNullOrBlank() || text == session.revised) return
            delta.getJSONArray("edits").put(JSONObject().put("at", maxOf(System.currentTimeMillis(), next)).put("text", text))
        }
        write(name, delta)
    }

    fun remove(id: String) = synchronized(NotebookChanges.lock) {
        val parts = dir.listFiles().orEmpty().filter { ReviewFiles.session(it.name) == id }
        if (parts.isEmpty()) return
        val paths = parts.map { "attach/${it.name}" }.toTypedArray()
        NotebookChanges.willChange(files, note, *paths)
        for (file in parts.sortedBy { it.name.length }) Files.deleteIfExists(file.toPath())
        NotebookChanges.changed(files, note, *paths)
    }

    fun export(): String {
        val sessions = list()
        return JSONObject().put("sessions", JSONArray(sessions.map { it.json().put("revised", it.revised) })).toString(2)
    }

    companion object {
        private val writer = UUID.randomUUID()
    }
}
