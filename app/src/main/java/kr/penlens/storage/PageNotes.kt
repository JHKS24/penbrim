package kr.penlens.storage

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal data class PageNote(
    val id: String,
    val slot: Int,
    val y: Float,
    val title: String,
    val body: String,
    val color: String,
    val updatedAt: Long,
) {
    val label: String get() = title.trim().ifEmpty { body.trim().lineSequence().firstOrNull().orEmpty() }.ifEmpty { if (java.util.Locale.getDefault().language == "en") "Note" else "메모" }
}

internal class PageNotes(private val documents: File) {
    constructor(context: Context) : this(File(context.applicationContext.filesDir, "documents"))

    fun read(id: String): List<PageNote> {
        val file = File(directory(id), NAME)
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || file.length() > MAX_BYTES) return emptyList()
        return runCatching { decode(file.readText(Charsets.UTF_8)) }.getOrDefault(emptyList())
    }

    fun exists(id: String): Boolean = runCatching { File(directory(id), NAME).exists() }.getOrDefault(true)

    fun save(id: String, notes: List<PageNote>) = synchronized(NotebookChanges.lock) {
        val directory = directory(id)
        if (!directory.isDirectory && !directory.mkdirs()) throw bad()
        if (!Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)) throw bad()
        val staging = File(documents, ".page-note-staging")
        if (!staging.isDirectory && !staging.mkdirs()) throw bad()
        val bytes = encode(notes).toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_BYTES) throw CodedIOException(ErrorCode.EDT_031)
        StoredPageOrder.atomic(File(directory, NAME), bytes, staging)
        NotebookChanges.changed(documents.parentFile!!, id, "attach/$NAME")
    }

    private fun directory(id: String): File {
        if (!Regex("[A-Za-z0-9_-]{1,80}").matches(id)) throw bad()
        val dir = File(documents, "$id-attachments")
        if (Files.isSymbolicLink(dir.toPath()) || Files.isSymbolicLink(documents.toPath())) throw bad()
        return dir
    }

    private fun bad() = CodedIOException(ErrorCode.EDT_555)

    companion object {
        const val NAME = "penlens-page-notes-v1.json"
        private const val MAX_BYTES = 4L * 1024 * 1024
        val COLORS = listOf("#FFF1A8", "#FFD6DE", "#D3E5FF", "#D5F2DB", "#E7DCFF")
        fun isReservedFilename(name: String) = name == NAME || kr.penlens.tutor.TutorLogStore.isReservedFilename(name) || kr.penlens.tutor.LectureTextStore.isReservedFilename(name)

        private val ID = Regex("[A-Za-z0-9_-]{1,64}")
        private val COLOR = Regex("#[0-9A-Fa-f]{6}")

        fun decode(raw: String): List<PageNote> {
            val o = JSONObject(raw)
            if (o.getInt("version") != 1) return emptyList()
            val a = o.getJSONArray("notes")
            return (0 until a.length()).mapNotNull { i ->
                val n = a.optJSONObject(i) ?: return@mapNotNull null
                val id = n.optString("id"); val slot = n.optInt("slot", -1)
                if (!ID.matches(id) || slot !in 0..4999) return@mapNotNull null
                PageNote(id, slot, n.optDouble("y", .1).toFloat().coerceIn(0f, 1f), n.optString("title"), n.optString("body"),
                    n.optString("color").takeIf { COLOR.matches(it) } ?: COLORS[0], n.optLong("updatedAt"))
            }.distinctBy { it.id }.sortedWith(compareBy({ it.slot }, { it.y }))
        }

        fun encode(notes: List<PageNote>): String {
            val a = JSONArray()
            notes.sortedWith(compareBy({ it.slot }, { it.y })).forEach { n ->
                a.put(JSONObject().put("id", n.id).put("slot", n.slot).put("y", n.y.toDouble()).put("title", n.title)
                    .put("body", n.body).put("color", n.color).put("updatedAt", n.updatedAt))
            }
            return JSONObject().put("version", 1).put("notes", a).toString()
        }
    }
}
