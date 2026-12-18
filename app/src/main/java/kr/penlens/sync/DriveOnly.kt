package kr.penlens.sync

import android.content.Context
import kr.penlens.domain.FolderPath
import kr.penlens.domain.Notebook
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

class DriveOnlyNotes(context: Context) {
    data class Record(val id: String, val hash: String, val scope: String, val pages: Int, val at: Long, val snapshot: Int = 1,
                      val manifestName: String? = null, val manifestSize: Long = 0, val clock: Map<String, Long> = emptyMap())

    private val dir = context.filesDir.resolve("drive-only")
    private val prefs = context.getSharedPreferences("drive-only", Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = prefs.getBoolean("enabled", false)
        set(value) { prefs.edit().putBoolean("enabled", value).apply() }

    var months: Int
        get() = prefs.getString("months", null)?.toIntOrNull()?.takeIf { it in PERIODS } ?: DEFAULT_MONTHS
        set(value) {
            require(value in PERIODS)
            prefs.edit().putString("months", value.toString()).apply()
        }

    fun marks(): Marks = Marks(prefs.getStringSet("marked-notes", null).orEmpty().toSet(),
        prefs.getStringSet("marked-folders", null).orEmpty().toSet())

    val active: Boolean get() = enabled || !marks().empty

    fun markNotes(ids: Collection<String>, on: Boolean) {
        val now = marks().notes.let { if (on) it + ids.filter(ID::matches) else it - ids.toSet() }
        prefs.edit().putStringSet("marked-notes", now).apply()
    }

    fun markFolder(path: String, on: Boolean) {
        if (path.isEmpty()) return
        val now = marks().folders.let { if (on) it + path else it - path }
        prefs.edit().putStringSet("marked-folders", now).apply()
    }

    fun renameFolder(from: String, to: String) {
        val folders = marks().folders
        if (folders.none { FolderPath.within(it, from) }) return
        prefs.edit().putStringSet("marked-folders",
            folders.mapTo(mutableSetOf()) { if (FolderPath.within(it, from)) FolderPath.rename(it, from, to) else it }).apply()
    }

    fun forgetFolder(path: String) {
        val folders = marks().folders
        if (folders.none { FolderPath.within(it, path) }) return
        prefs.edit().putStringSet("marked-folders", folders.filterTo(mutableSetOf()) { !FolderPath.within(it, path) }).apply()
    }

    fun has(id: String): Boolean = ID.matches(id) && dir.resolve("$id.json").isFile

    fun ids(): Set<String> = dir.listFiles().orEmpty().mapNotNullTo(mutableSetOf()) { file ->
        file.name.removeSuffix(".json").takeIf { file.isFile && it != file.name && ID.matches(it) }
    }

    fun record(id: String): Record? {
        if (!has(id)) return null
        return try {
            val json = JSONObject(dir.resolve("$id.json").readText(StandardCharsets.UTF_8))
            val hash = json.getString("sha256")
            val scope = json.getString("scope")
            val pages = json.getInt("pages")
            if (json.getInt("version") !in 1..2 || json.getString("id") != id || !HASH.matches(hash) ||
                !HASH.matches(scope) || pages !in 1..5_000) unknown(id)
            else if (json.getInt("version") == 2) {
                val reference = DeltaFormat.ref(json.getJSONObject("manifest"), true)
                if (reference.sha256 != hash) DeltaFormat.bad()
                Record(id, hash, scope, pages, json.optLong("at", 0L), 2, reference.name, reference.size, DeltaFormat.clock(json.getJSONObject("clock")))
            } else Record(id, hash, scope, pages, json.optLong("at", 0L))
        } catch (_: JSONException) { unknown(id) } catch (_: IOException) { unknown(id) }
    }

    fun all(): Map<String, Record> = ids().mapNotNull { record(it) }.associateBy { it.id }

    fun cover(id: String): File? = dir.resolve("$id.png").takeIf { ID.matches(id) && it.isFile }

    private fun unknown(id: String) = Record(id, "", "", 1, 0L)

    internal fun write(record: Record, cover: ByteArray?) {
        require(ID.matches(record.id) && HASH.matches(record.hash) && HASH.matches(record.scope))
        if (!dir.isDirectory && !dir.mkdirs()) throw CodedIOException(ErrorCode.BAK_554)
        if (cover != null) place(dir.resolve("${record.id}.png"), cover) else dir.resolve("${record.id}.png").delete()
        val json = JSONObject().put("version", record.snapshot).put("id", record.id).put("sha256", record.hash)
            .put("scope", record.scope).put("pages", record.pages).put("at", record.at)
        if (record.snapshot == 2) json.put("manifest", DeltaFormat.Ref(record.manifestName!!, record.hash, record.manifestSize).json())
            .put("clock", DeltaFormat.clockJson(record.clock))
        place(dir.resolve("${record.id}.json"), json.toString().toByteArray(StandardCharsets.UTF_8))
    }

    internal fun clear(id: String) {
        if (!ID.matches(id)) return
        val record = dir.resolve("$id.json")
        if (record.exists() && !record.delete()) throw CodedIOException(ErrorCode.BAK_555)
        dir.resolve("$id.png").delete()
    }

    private fun place(target: File, bytes: ByteArray) {
        val temp = dir.resolve(".${target.name}.part")
        try {
            temp.outputStream().use { it.write(bytes); it.fd.sync() }
            Files.move(temp.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { temp.delete() }
    }

    companion object {
        val PERIODS = listOf(1, 3, 6)
        const val DEFAULT_MONTHS = 6
        private const val DAY = 24L * 60 * 60 * 1000
        private val ID = Regex("[A-Za-z0-9_-]{1,80}")
        private val HASH = Regex("[0-9a-f]{64}")

        fun period(months: Int): Long = months * 30L * DAY

        fun idle(books: List<Notebook>, now: Long, months: Int, keep: Set<String>): List<Notebook> =
            books.filter { it.id !in keep && it.modified > 0 && now - it.modified >= period(months) }
                .sortedBy { it.modified }

        fun chosen(books: List<Notebook>, now: Long, months: Int?, favorites: Set<String>, held: Set<String>,
                   marks: Marks): List<Notebook> {
            val aged = if (months == null) emptySet() else idle(books, now, months, favorites + held).mapTo(HashSet()) { it.id }
            return books.filter { it.id !in held && (it.id in aged || marks.covers(it)) }.sortedBy { it.modified }
        }
    }

    data class Marks(val notes: Set<String>, val folders: Set<String>) {
        val empty get() = notes.isEmpty() && folders.isEmpty()

        fun folderMark(folder: String): String? =
            if (folder.isEmpty()) null else folders.filter { it.isNotEmpty() && FolderPath.within(folder, it) }.minByOrNull { it.length }

        fun covers(book: Notebook): Boolean = book.id in notes || folderMark(book.folder) != null
    }
}
