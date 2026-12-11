package kr.penlens.tutor

import kr.penlens.assist.LecturePlace
import kr.penlens.storage.NotebookChanges
import kr.penlens.storage.StoredPageOrder
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.Charset
import java.util.UUID

internal data class LectureLine(val startMs: Long?, val endMs: Long?, val text: String)
internal data class LectureTextFile(val id: String, val name: String, val importedAt: Long, val lines: List<LectureLine>)

internal object LectureText {
    const val MAX_TEXT = 2 * 1024 * 1024
    const val MAX_LINES = 40_000
    private val TIME = Regex("(?:(\\d+):)?(\\d{1,2}):(\\d{2})(?:[.,](\\d{1,3}))?")
    private val LEADING = Regex("^\\[?((?:\\d+:)?\\d{1,2}:\\d{2}(?:[.,]\\d{1,3})?)\\]?\\s*")
    private fun time(s: String): Long? = TIME.matchEntire(s)?.let {
        val (h, m, sec, ms) = it.destructured
        ((h.toLongOrNull() ?: 0) * 3600 + m.toLong() * 60 + sec.toLong()) * 1000 + ms.padEnd(3, '0').toLong()
    }
    fun parse(fileName: String, bytes: ByteArray): List<LectureLine> {
        val decoded = when {
            bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            else -> runCatching { Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString() }
                .getOrElse { String(bytes, Charset.forName("MS949")) }
        }.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        val out = mutableListOf<LectureLine>()
        var used = 0
        fun add(start: Long?, end: Long?, body: String): Boolean {
            val text = body.replace(Regex("</?[A-Za-z][^>]*>"), "").replace(Regex("\\{\\\\[^}]*\\}"), "").trim()
            if (text.isEmpty()) return true
            if (out.lastOrNull()?.text == text) { out[out.lastIndex] = out.last().copy(endMs = end); return true }
            val size = text.toByteArray(Charsets.UTF_8).size
            if (out.size >= MAX_LINES || used + size > MAX_TEXT) return false
            out += LectureLine(start, end, text); used += size; return true
        }
        val timed = fileName.substringAfterLast('.', "").lowercase() in listOf("srt", "vtt")
        for (block in decoded.split(Regex("\n[\\t ]*\n+"))) {
            val lines = block.lines()
            if (timed) {
                if (lines.firstOrNull()?.trim()?.let { it == "NOTE" || it.startsWith("NOTE ") || it.startsWith("NOTE\t") } == true) continue
                val index = lines.indexOfFirst { "-->" in it }
                if (index < 0) continue
                val times = lines[index].split("-->", limit = 2)
                val start = time(times[0].trim()) ?: continue
                val end = time(times[1].trim().substringBefore(' ').substringBefore('\t')) ?: continue
                if (!add(start, end, lines.drop(index + 1).joinToString("\n"))) break
            } else {
                var start: Long? = null
                var body = ""
                var full = false
                for (line in lines) {
                    val m = LEADING.find(line)
                    if (m != null && body.isNotBlank()) { if (!add(start, null, body)) { full = true; break }; body = "" }
                    if (m != null) start = time(m.groupValues[1])
                    val text = if (m != null) line.substring(m.value.length) else line
                    body += (if (body.isEmpty()) "" else "\n") + text
                }
                if (full || !add(start, null, body)) break
            }
        }
        return out
    }

    fun passagesFor(pageText: String, files: List<LectureTextFile>, budget: Int = 3000): String {
        if (pageText.isBlank()) return ""
        data class Window(val file: Int, val center: Int, val indices: IntRange)
        val windows = files.flatMapIndexed { f, file -> file.lines.indices.map { i -> Window(f, i, maxOf(0, i - 1)..minOf(file.lines.lastIndex, i + 1)) } }
        val pages = windows.mapIndexed { i, w -> LecturePlace.Page(i, i, w.indices.joinToString(" ") { files[w.file].lines[it].text }) }
        val ranked = LecturePlace.rank(pages, pageText)
        val selected = mutableListOf<Window>()
        fun render(chosen: List<Window>) = chosen.sortedWith(compareBy({ it.file }, { files[it.file].lines[it.center].startMs ?: it.center.toLong() })).groupBy { it.file }
            .entries.joinToString("\n\n") { (f, ws) -> files[f].name + "\n" + ws.joinToString("\n\n") { w -> w.indices.joinToString("\n") { i ->
                val line = files[f].lines[i]; (line.startMs?.let { "[${stamp(it)}] " } ?: "") + line.text
            } } }
        for (guess in ranked) {
            val w = windows[guess.page.slot]
            if (selected.any { it.file == w.file && it.indices.any { i -> i in w.indices } }) continue
            if (render(selected + w).length <= budget) selected += w
        }
        return render(selected)
    }
    private fun stamp(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(java.util.Locale.ROOT, s / 3600, s / 60 % 60, s % 60)
            else "%02d:%02d".format(java.util.Locale.ROOT, s / 60, s % 60)
    }
}

internal class LectureTextStore(private val documents: File) {
    fun add(noteId: String, name: String, bytes: ByteArray): LectureTextFile = synchronized(NotebookChanges.lock) {
        val file = LectureTextFile(UUID.randomUUID().toString(), name, System.currentTimeMillis(), LectureText.parse(name, bytes))
        val target = File(documents, "$noteId-attachments/${filename(file.id)}")
        target.parentFile!!.mkdirs()
        StoredPageOrder.atomic(target, encode(file).toByteArray(Charsets.UTF_8), File(documents, ".lecture-text-staging").apply { mkdirs() })
        NotebookChanges.changed(documents.parentFile!!, noteId, "attach/${target.name}")
        file
    }
    fun list(noteId: String): List<LectureTextFile> = File(documents, "$noteId-attachments").listFiles().orEmpty()
        .filter { isReservedFilename(it.name) }.map { decode(it.readText(Charsets.UTF_8)) }.sortedWith(compareBy({ it.importedAt }, { it.id }))
    fun remove(noteId: String, id: String) = synchronized(NotebookChanges.lock) {
        val name = filename(id); val file = File(documents, "$noteId-attachments/$name")
        java.nio.file.Files.deleteIfExists(file.toPath())
        NotebookChanges.changed(documents.parentFile!!, noteId, "attach/$name")
    }
    companion object {
        private const val PREFIX = "penlens-lecture-text-v1-"
        fun filename(id: String) = "$PREFIX$id.json"
        fun isReservedFilename(name: String) = name.startsWith(PREFIX) && name.endsWith(".json")
        fun encode(file: LectureTextFile): String = JSONObject().put("version", 1).put("id", file.id).put("name", file.name).put("importedAt", file.importedAt)
            .put("lines", JSONArray().also { a -> file.lines.forEach { a.put(JSONArray().put(it.startMs ?: JSONObject.NULL).put(it.endMs ?: JSONObject.NULL).put(it.text)) } }).toString()
        fun decode(raw: String): LectureTextFile {
            val o = JSONObject(raw)
            require(o.getInt("version") == 1)
            val a = o.getJSONArray("lines")
            return LectureTextFile(o.getString("id"), o.getString("name"), o.getLong("importedAt"), (0 until a.length()).map { i ->
                val line = a.getJSONArray(i); LectureLine(if (line.isNull(0)) null else line.getLong(0), if (line.isNull(1)) null else line.getLong(1), line.getString(2))
            })
        }
    }
}
