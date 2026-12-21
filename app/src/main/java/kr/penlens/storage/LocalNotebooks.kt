package kr.penlens.storage

import android.content.Context
import kr.penlens.domain.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal data class TrashMark(val at: Long, val trashed: Boolean) {
    fun newerThan(old: TrashMark?) = old == null || at > old.at || (at == old.at && !trashed && old.trashed)
}

class LocalNotebooks(context: Context) : NotebookStore {
    private val context = context.applicationContext
    private val prefs = context.getSharedPreferences("notebooks", Context.MODE_PRIVATE)
    private val root = context.filesDir
    private val files = File(root, "documents").apply { mkdirs() }
    internal val inkStore = synchronized(DocumentTextRevisions.lock) {
        inkStores.getOrPut(root.absolutePath) {
            InkStore(File(root, "ink"), prefs) { id, slot -> NotebookChanges.willChange(root, id, "ink/$slot.json") }
        }
    }
    private val lock = DocumentTextRevisions.lock
    init { NotebookChanges.bind(root, context.getSharedPreferences("notebook-revisions-v1", Context.MODE_PRIVATE)) }
    @Volatile private var cache: List<Notebook>? = null
    @Volatile private var cacheGeneration = -1L

    init { kr.penlens.sync.DeltaStore.recover(context, this) }

    fun pdf(id: String) = File(files, "$id.pdf")
    internal fun attachments(id: String) = File(files, "$id-attachments")
    internal fun recordings(id: String) = File(root, "recordings/$id")

    override fun folders(): List<String> {
        val made = prefs.getStringSet("folders", emptySet()).orEmpty()
        val hidden = trashed()
        val used = notebooks().filter { it.id !in hidden }.map { it.folder }
        return kr.penlens.domain.FolderPath.tree(made + used)
    }

    override fun addFolder(name: String) {
        val clean = name.trim()
        if (clean.isEmpty() || clean in prefs.getStringSet("folders", emptySet()).orEmpty()) return
        prefs.edit().putStringSet("folders", prefs.getStringSet("folders", emptySet()).orEmpty() + clean).apply()
    }

    fun renameFolder(from: String, to: String) = synchronized(lock) {
        val clean = to.trim()
        if (clean.isEmpty() || clean == from) return@synchronized
        val path = kr.penlens.domain.FolderPath
        val moved = HashSet<String>()
        val books = notebooks().map {
            val next = path.rename(it.folder, from, clean)
            if (next == it.folder) it else { moved.add(it.id); it.copy(folder = next) }
        }
        val made = prefs.getStringSet("folders", emptySet()).orEmpty().map { path.rename(it, from, clean) }.toSet() + clean
        moved.forEach { NotebookChanges.willChange(root, it, "notebook.json") }
        write(books, prefs.edit().putStringSet("folders", made))
        moved.forEach { NotebookChanges.changed(root, it, "notebook.json") }
    }

    fun removeFolder(name: String) = synchronized(lock) {
        if (name.isBlank()) return@synchronized
        val path = kr.penlens.domain.FolderPath
        notebooks().filter { it.folder.isNotEmpty() && path.within(it.folder, name) }.forEach { moveToTrash(it.id) }
        val made = prefs.getStringSet("folders", emptySet()).orEmpty().filterNot { path.within(it, name) }.toSet()
        prefs.edit().putStringSet("folders", made).apply()
    }

    override fun notebooks(): List<Notebook> {
        cache?.takeIf { cacheGeneration == libraryGeneration.get() }?.let { return it }
        synchronized(lock) {
            cache?.takeIf { cacheGeneration == libraryGeneration.get() }?.let { return it }
            cacheGeneration = libraryGeneration.get()
            val raw = prefs.getString("library", null) ?: return emptyList<Notebook>().also { cache = it }
            val records = JSONArray(raw)
            return List(records.length()) { i ->
                val item = records.getJSONObject(i)
                Notebook(item.getString("id"), item.getString("name"), Kind.valueOf(item.getString("kind")),
                    item.getString("folder"), item.getInt("pages"), item.getInt("page"), item.getLong("modified"))
            }.also { cache = it }
        }
    }

    override fun save(notebook: Notebook) = synchronized(lock) {
        val previous = notebooks().firstOrNull { it.id == notebook.id }
        if (previous == null || previous.copy(page = notebook.page, modified = notebook.modified) != notebook)
            NotebookChanges.willChange(root, notebook.id, "notebook.json")
        write(notebooks().filter { it.id != notebook.id } + notebook, prefs.edit())
        if (previous == null || previous.pages != notebook.pages) DocumentTextRevisions.order(notebook.id)
        if (previous == null || previous.copy(page = notebook.page, modified = notebook.modified) != notebook)
            NotebookChanges.changed(root, notebook.id, "notebook.json")
    }

    private fun write(all: List<Notebook>, edit: android.content.SharedPreferences.Editor) {
        cache = all
        cacheGeneration = libraryGeneration.incrementAndGet()
        edit.putString("library", encodeLibrary(all)).apply()
    }

    private fun encodeLibrary(all: List<Notebook>): String {
        val records = JSONArray()
        all.forEach { item ->
            records.put(JSONObject().put("id", item.id).put("name", item.name).put("kind", item.kind.name)
                .put("folder", item.folder).put("pages", item.pages).put("page", item.page).put("modified", item.modified))
        }
        return records.toString()
    }

    internal fun publishPageLayout(old: Notebook, next: Notebook, newSlot: Int, preparedInk: String?) = synchronized(lock) {
        val books = notebooks()
        val current = books.firstOrNull { it.id == old.id }
            ?: throw CodedIOException(ErrorCode.EDT_530)
        if (current.pages != old.pages || current.kind != old.kind || old.id != next.id)
            throw CodedIOException(ErrorCode.EDT_538)
        val all = books.filter { it.id != next.id } + next
        val editor = prefs.edit().putString("library", encodeLibrary(all))
        if (newSlot != current.pages || next.pages != current.pages + 1 || inkStore.exists(next.id, newSlot))
            throw CodedIOException(ErrorCode.EDT_539)
        if (preparedInk != null) editor.putString("${next.id}/$newSlot", preparedInk)
        NotebookChanges.willChange(root, next.id, "notebook.json", "ink/$newSlot.json", "attach/penlens-page-order-v1.json")
        if (!editor.commit()) throw CodedIOException(ErrorCode.EDT_540)
        cache = all
        cacheGeneration = libraryGeneration.incrementAndGet()
        DocumentTextRevisions.order(next.id)
        NotebookChanges.changed(root, next.id, "notebook.json", "attach/penlens-page-order-v1.json")
        if (preparedInk != null) runCatching { InkCodec.decodeJson(preparedInk) }.getOrNull()
            ?.let { inkStore.write(next.id, newSlot, it) }
    }

    internal fun confirmPageLayout() = synchronized(lock) {
        if (!prefs.edit().putString("library", encodeLibrary(notebooks())).commit())
            throw CodedIOException(ErrorCode.EDT_540)
    }

    internal fun hasInkRecord(id: String, slot: Int) = inkStore.exists(id, slot)

    override fun ink(id: String, page: Int): List<Stroke> = inkStore.read(id, page)

    override fun saveInk(id: String, page: Int, strokes: List<Stroke>) = synchronized(lock) {
        inkStore.write(id, page, strokes)
        NotebookChanges.changed(root, id, "ink/$page.json")
    }

    fun flush(timeoutMs: Long = 15_000) = inkStore.flush(timeoutMs)

    internal fun encodeInk(strokes: List<Stroke>): String = InkCodec.wire(strokes)

    internal fun publishImported(book: Notebook, source: File, ink: File, stagedAttachments: File) = synchronized(lock) {
        val pdfTarget = pdf(book.id)
        val inkTarget = inkStore.file(book.id, 0).parentFile!!
        val attachmentTarget = attachments(book.id)
        inkTarget.parentFile!!.mkdirs()
        var published = false
        try {
            Files.move(source.toPath(), pdfTarget.toPath(), ATOMIC_MOVE)
            Files.move(ink.toPath(), inkTarget.toPath(), ATOMIC_MOVE)
            Files.move(stagedAttachments.toPath(), attachmentTarget.toPath(), ATOMIC_MOVE)
            save(book)
            published = true
        } finally {
            if (!published) {
                pdfTarget.delete()
                inkTarget.deleteRecursively()
                attachmentTarget.deleteRecursively()
            }
        }
    }

    override fun writePdf(id: String, input: InputStream) {
        val target = pdf(id)
        val temp = File(files, ".$id.pdf.part")
        try {
            temp.outputStream().use { out -> input.copyTo(out); out.fd.sync() }
            if (temp.length() < 5) throw CodedIOException(ErrorCode.EDT_541)
            synchronized(lock) {
                NotebookChanges.willChange(root, id, "source.pdf")
                Files.move(temp.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                DocumentTextRevisions.pdf(id)
                NotebookChanges.changed(root, id, "source.pdf")
            }
        } finally { temp.delete() }
    }

    override fun removePdf(id: String) { synchronized(lock) { NotebookChanges.willChange(root, id, "source.pdf"); if (pdf(id).delete()) { DocumentTextRevisions.pdf(id); NotebookChanges.changed(root, id, "source.pdf") } } }

    override fun attach(id: String, filename: String, input: InputStream) {
        val temp = File.createTempFile("attachment-", ".part", files)
        try {
            temp.outputStream().use { out -> input.copyTo(out); out.fd.sync() }
            synchronized(lock) {
                val dir = attachments(id).apply { mkdirs() }
                val local = File(dir, "${System.currentTimeMillis()}-${filename.substringAfterLast('/')}")
                NotebookChanges.willChange(root, id, "attach/${local.name}")
                Files.move(temp.toPath(), local.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                NotebookChanges.changed(root, id, "attach/${local.name}")
            }
        } finally { temp.delete() }
    }

    internal fun stage(id: String, parent: File, captured: (Notebook) -> Unit = {}, select: ((String, String) -> Boolean)? = null): NotebookStage {
        inkStore.flush(id = id)
        val copies = NotebookStage.Copies()
        val source = try { synchronized(lock) {
            NoteRecordings(context).recover(id)
            val book = notebooks().firstOrNull { it.id == id } ?: throw CodedIOException(ErrorCode.CHT_017)
            if (DocumentTextRevisions.requiresRecovery(id)) throw CodedIOException(ErrorCode.EDT_542)
            val dir = File(parent, "note-${java.util.UUID.randomUUID()}").apply { mkdirs() }
            try {
                val revisions = linkedMapOf<String, String>()
                val selected = linkedSetOf<String>()
                fun wanted(path: String): Boolean {
                    val revision = NotebookChanges.pathRevision(root, id, path)
                    revisions[path] = revision
                    return (select?.invoke(path, revision) != false).also { if (it) selected += path }
                }
                wanted("notebook.json")
                if (pdf(id).isFile && wanted("source.pdf")) copies.link(pdf(id), dir.resolve("source.pdf"))
                attachments(id).listFiles().orEmpty().forEach { if (wanted("attach/${it.name}")) copies.link(it, dir.resolve("attach/${it.name}")) }
                recordings(id).listFiles().orEmpty().filter { it.name.matches(Regex("[0-9]{10,19}[.]m4a")) }
                    .forEach { if (wanted("audio/${it.name}")) copies.link(it, dir.resolve("audio/${it.name}")) }
                val slots = (0 until book.pages).filterTo(mutableSetOf()) { page -> inkStore.exists(id, page) && wanted("ink/$page.json") }
                val ink = inkStore.stage(id, dir.resolve("ink"), slots, copies)
                captured(book)
                NotebookStage(book, dir, ink.first, ink.second, revisions, selected)
            } catch (error: Throwable) { dir.deleteRecursively(); throw error }
        } } catch (error: Throwable) { copies.close(); throw error }
        try { copies.finish() } catch (error: Throwable) { source.close(); throw error }
        return source
    }

    private fun dates(key: String): Map<String, Long> {
        val obj = JSONObject(prefs.getString(key, "{}")!!)
        return obj.keys().asSequence().associateWith { obj.getLong(it) }
    }

    internal fun regularTrash() = dates("trash")
    internal fun recoveryCopies() = dates("recovery-copies")
    fun trashed(): Map<String, Long> = regularTrash() + recoveryCopies()

    internal fun trashMarks() = synchronized(lock) {
        regularTrash().mapValues { TrashMark(it.value, true) } + dates("restored").mapValues { TrashMark(it.value, false) }
    }

    private fun writeMarks(marks: Map<String, TrashMark>, copies: Map<String, Long>) {
        val trash = JSONObject()
        val restored = JSONObject()
        marks.forEach { (id, mark) -> (if (mark.trashed) trash else restored).put(id, mark.at) }
        prefs.edit().putString("trash", trash.toString()).putString("restored", restored.toString())
            .putString("recovery-copies", JSONObject(copies).toString()).apply()
    }

    internal fun applyTrash(remote: Map<String, TrashMark>): Int = synchronized(lock) {
        val local = trashMarks().toMutableMap()
        val copies = recoveryCopies()
        val ids = notebooks().mapTo(hashSetOf()) { it.id }
        var changed = 0
        for ((id, mark) in remote) {
            if (id !in ids || id in copies || !mark.newerThan(local[id])) continue
            local[id] = mark
            changed++
        }
        if (changed > 0) writeMarks(local, copies)
        changed
    }

    internal fun archiveCopy(id: String) = synchronized(lock) {
        val copies = recoveryCopies()
        if (id in copies) return@synchronized
        val local = trashMarks()
        writeMarks(local - id, copies + (id to (local[id]?.at ?: System.currentTimeMillis())))
    }

    private fun visibility(id: String, trash: Boolean) = synchronized(lock) {
        val local = trashMarks()
        val copies = recoveryCopies()
        if ((local[id]?.trashed == true || id in copies) == trash) return@synchronized
        val at = maxOf(System.currentTimeMillis(), (local[id]?.at ?: 0) + 1)
        writeMarks(local + (id to TrashMark(at, trash)), copies - id)
        NotebookChanges.signal(root, id)
    }

    fun moveToTrash(id: String) = visibility(id, true)
    fun restoreFromTrash(id: String) = visibility(id, false)

    fun purge(id: String) {
        require(Regex("[A-Za-z0-9_-]{1,80}").matches(id))
        inkStore.settle(id)
        purgeSettled(id)
    }

    internal fun purgeSettled(id: String) {
        require(Regex("[A-Za-z0-9_-]{1,80}").matches(id))
        synchronized(lock) {
            NotebookChanges.willChange(root, id)
            inkStore.deleteNote(id)
            pdf(id).delete()
            val conversationFile = attachments(id).resolve(kr.penlens.context.ConversationWire.NAME)
            if (conversationFile.isFile) {
                val space = kr.penlens.context.ConversationWire.decode(conversationFile.readBytes(), null)
                kr.penlens.context.OpenAIConversationDeletions(root).enqueue(space.conversations.mapNotNull { it.openaiConversation })
            }
            attachments(id).deleteRecursively()
            recordings(id).deleteRecursively()
            File(root, "speech-history/$id").deleteRecursively()
            write(notebooks().filter { it.id != id }, prefs.edit())
            writeMarks(trashMarks() - id, recoveryCopies() - id)
            DocumentTextRevisions.replace(id)
            NotebookChanges.changed(root, id)
            NotebookChanges.forget(root, id)
        }
    }

    fun duplicate(book: Notebook, name: String): Notebook {
        flush()
        val copy = book.copy(id = java.util.UUID.randomUUID().toString(), name = name, modified = System.currentTimeMillis())
        var visible = false
        try {
            pdf(book.id).takeIf { it.isFile }?.copyTo(pdf(copy.id))
            attachments(book.id).takeIf { it.isDirectory }?.copyRecursively(attachments(copy.id))
            recordings(book.id).takeIf { it.isDirectory }?.copyRecursively(recordings(copy.id))
            for (slot in 0 until book.pages) {
                val ink = ink(book.id, slot)
                if (ink.isNotEmpty()) saveInk(copy.id, slot, ink)
            }
            flush()
            save(copy)
            visible = true
            return copy
        } finally {
            if (!visible) {
                inkStore.deleteNote(copy.id)
                pdf(copy.id).delete()
                attachments(copy.id).deleteRecursively()
                recordings(copy.id).deleteRecursively()
            }
        }
    }

    fun removeUntouchedSamples() = synchronized(lock) {
        if (prefs.getBoolean("samples-removed", false)) return@synchronized
        val samples = mapOf("demo" to 5, "starter" to 1, "linear" to 1)
        val keep = notebooks().filter { book ->
            val pages = samples[book.id] ?: return@filter true
            val touched = (0 until maxOf(pages, book.pages)).any { inkStore.read(book.id, it).isNotEmpty() } ||
                attachments(book.id).exists() || recordings(book.id).exists()
            touched
        }
        val removed = notebooks().map { it.id }.toSet() - keep.map { it.id }.toSet()
        if (removed.isNotEmpty() || prefs.getString("library", null) != null) write(keep, prefs.edit())
        if ("demo" in removed || keep.none { it.id == "demo" }) pdf("demo").delete()
        val defaults = setOf("가상 강의", "개인 노트", "보관")
        val made = prefs.getStringSet("folders", emptySet()).orEmpty() - defaults
        prefs.edit().putStringSet("folders", made).putBoolean("samples-removed", true).apply()
    }
    private companion object {
        val libraryGeneration = java.util.concurrent.atomic.AtomicLong()
        val inkStores = mutableMapOf<String, InkStore>()
    }

}
