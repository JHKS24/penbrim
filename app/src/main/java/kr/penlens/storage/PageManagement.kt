package kr.penlens.storage

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import org.json.JSONArray
import org.json.JSONObject
import kr.penlens.domain.Kind
import kr.penlens.domain.Notebook
import kr.penlens.domain.PageOperation
import kr.penlens.domain.PageOrder
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal class PageManagement internal constructor(private val files: File,
    private val storage: LocalNotebooks, private val typed: TypedBlocks) {
    constructor(context: Context, storage: LocalNotebooks, typed: TypedBlocks) :
        this(context.applicationContext.filesDir, storage, typed)

    private val documents get() = File(files, "documents")
    private val journal get() = File(files, "page-layout-journal")

    fun order(book: Notebook): List<Int> = synchronized(LOCK) {
        if (book.kind == Kind.PDF) {
            val file = File(attachmentDir(book.id), StoredPageOrder.NAME)
            return@synchronized if (file.exists()) StoredPageOrder.read(file, book.pages) else (0 until book.pages).toList()
        }
        val hidden = hidden(book)
        fullOrder(book).filter { it !in hidden }
    }

    private fun fullOrder(book: Notebook): List<Int> =
        StoredPageOrder.read(File(attachmentDir(book.id), StoredPageOrder.NAME), book.pages)

    private fun hidden(book: Notebook): Set<Int> {
        val file = File(attachmentDir(book.id), HIDDEN_NAME)
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || file.length() !in 1L..MANIFEST_CAP.toLong()) return emptySet()
        return runCatching {
            val rows = JSONObject(file.readText()).getJSONArray("slots")
            (0 until rows.length()).map { rows.getInt(it) }.filter { it in 0 until book.pages }.toSet()
        }.getOrDefault(emptySet())
    }

    fun hide(book: Notebook, slot: Int, restoreAt: Int?): Notebook = synchronized(LOCK) {
        if (book.kind != Kind.NOTE) throw CodedIOException(ErrorCode.EDT_049)
        val live = storage.notebooks().firstOrNull { it.id == book.id } ?: throw CodedIOException(ErrorCode.EDT_023)
        val notes = attachmentDir(live.id)
        ensureDirectory(notes)
        val hidden = hidden(live).toMutableSet()
        val full = fullOrder(live)
        val visible = full.filter { it !in hidden }
        val next: List<Int>
        val active: Int
        if (restoreAt == null) {
            if (slot !in visible) throw CodedIOException(ErrorCode.EDT_050)
            if (visible.size <= 1) throw CodedIOException(ErrorCode.EDT_051)
            val index = visible.indexOf(slot)
            val shown = visible - slot
            hidden += slot
            next = shown + full.filter { it in hidden }
            active = shown[index.coerceAtMost(shown.lastIndex)]
        } else {
            if (slot !in hidden) throw CodedIOException(ErrorCode.EDT_549)
            hidden -= slot
            val shown = visible.toMutableList().apply { add(restoreAt.coerceIn(0, size), slot) }
            next = shown + full.filter { it in hidden }
            active = slot
        }
        DocumentTextRevisions.publication(book.id, replacement = false) {
            ensureDirectory(journal)
            StoredPageOrder.atomic(File(notes, StoredPageOrder.NAME), StoredPageOrder.bytes(next), journal)
            val rows = JSONObject().put("version", 1).put("slots", JSONArray(hidden.sorted()))
            StoredPageOrder.atomic(File(notes, HIDDEN_NAME), rows.toString().toByteArray(Charsets.UTF_8), journal)
            val result = live.copy(page = active, modified = System.currentTimeMillis())
            storage.save(result)
            NotebookChanges.changed(files, book.id, "notebook.json", "attach/")
            result
        }
    }

    fun recover() = synchronized(LOCK) {
        if (!journal.exists()) return@synchronized
        ensureDirectory(journal, create = false)
        val known = storage.notebooks().mapTo(HashSet()) { it.id }
        var failure: IOException? = null
        for (dir in journal.listFiles().orEmpty()) {
            if (!BOOK_ID.matches(dir.name)) continue
            try {
                ensureDirectory(dir, create = false)
                when {
                    dir.name !in known -> cleanup(dir)
                    File(dir, "prepared.json").isFile -> finishPrepared(dir)
                    else -> cleanup(dir)
                }
            } catch (e: IOException) {
                if (failure == null) failure = e
            } catch (e: org.json.JSONException) {
                if (failure == null) failure = damaged()
            }
        }
        failure?.let { throw it }
    }

    fun apply(book: Notebook, operation: PageOperation, destination: Int, sourceSlot: Int = book.page): Notebook =
        synchronized(LOCK) {
            val notes = attachmentDir(book.id)
            ensureDirectory(journal)
            val dir = File(journal, book.id)
            if (dir.exists()) {
                if (File(dir, "prepared.json").isFile) finishPrepared(dir)
                else cleanup(dir)
            }
            val live = storage.notebooks().firstOrNull { it.id == book.id }
                ?: throw CodedIOException(ErrorCode.EDT_550)
            if (live.kind != book.kind || live.pages != book.pages)
                throw CodedIOException(ErrorCode.EDT_551)
            val old = fullOrder(live)
            val next = PageOrder.plan(old, operation, destination.coerceAtMost(order(live).size), sourceSlot)
            val result = live.copy(pages = next.slots.size, page = next.activeSlot, modified = System.currentTimeMillis())
            val slot = next.newSlot
            if (slot == null) {
                if (next.slots == old) return@synchronized live
                ensureDirectory(notes)
                DocumentTextRevisions.publication(book.id, replacement = false) {
                        StoredPageOrder.atomic(File(notes, StoredPageOrder.NAME), StoredPageOrder.bytes(next.slots), journal)
                        storage.save(result)
                        NotebookChanges.changed(files, book.id, "notebook.json", "attach/")
                }
                return@synchronized result
            }

            val existingText = typed.all(book.id)
            if (storage.hasInkRecord(book.id, slot) || existingText.any { it.page !in 0 until book.pages })
                throw CodedIOException(ErrorCode.EDT_552)
            val copies = if (operation == PageOperation.DUPLICATE) existingText.filter { it.page == sourceSlot } else emptyList()
            if (existingText.size + copies.size > TypedBlocks.MAX_NOTE_ROWS)
                throw CodedIOException(ErrorCode.EDT_553)
            ensureDirectory(dir)
            try {
                val copyStorage = TypedBlocks(File(dir, "text"))
                val names = copies.map { oldBlock ->
                    val newBlock = copyStorage.append(book.id, slot, oldBlock.bounds, oldBlock.text, oldBlock.rich, oldBlock.role)
                    "penlens-page-text-v1-$slot-${newBlock.id}.json"
                }
                val images = if (operation == PageOperation.DUPLICATE)
                    PageImages(documents).stageCopies(book.id, sourceSlot, slot, File(dir, "images")) else emptyList()
                val ink = if (operation == PageOperation.DUPLICATE) storage.ink(book.id, sourceSlot) else emptyList()
                if (ink.isNotEmpty()) putFile(File(dir, "ink.json"), storage.encodeInk(ink).toByteArray(Charsets.UTF_8), INK_CAP)
                putFile(File(dir, "order.json"), StoredPageOrder.bytes(next.slots, old), MANIFEST_CAP)
                val intent = JSONObject().put("version", 1).put("slot", slot).put("changed", result.modified)
                    .put("hasInk", ink.isNotEmpty()).put("copies", JSONArray(names)).put("images", JSONArray(images))
                if (live.kind == Kind.PDF) {
                    val sources = PdfPageSources.read(File(notes, PdfPageSources.NAME))
                    intent.put("pdfSource", if (operation == PageOperation.DUPLICATE) sources[sourceSlot] ?: sourceSlot else -1)
                }
                StoredPageOrder.atomic(File(dir, "prepared.json"), intent.toString().toByteArray(Charsets.UTF_8), dir)
                finishPrepared(dir)
            } finally {
                if (!File(dir, "prepared.json").exists()) cleanup(dir)
            }
        }

    private fun finishPrepared(dir: File): Notebook {
        val id = dir.name
        return DocumentTextRevisions.publication(id) {
            val metadata = JSONObject(readBounded(File(dir, "prepared.json"), MANIFEST_CAP).toString(Charsets.UTF_8))
            val slot = metadata.opt("slot") as? Int ?: throw damaged()
            val changed = (metadata.opt("changed") as? Number)?.toLong() ?: throw damaged()
            val hasInk = metadata.opt("hasInk") as? Boolean ?: throw damaged()
            val entries = metadata.getJSONArray("copies")
            if (metadata.opt("version") != 1 || slot !in 1 until PageOrder.MAX_PAGES ||
                changed <= 0 || entries.length() > TypedBlocks.MAX_PAGE_ROWS) throw damaged()
            val names = List(entries.length()) { i ->
                (entries.opt(i) as? String)?.takeIf {
                    it.startsWith("penlens-page-text-v1-$slot-") && TypedBlocks.isReservedFilename(it)
                } ?: throw damaged()
            }
            if (names.toSet().size != names.size) throw damaged()
            val pictures = metadata.optJSONArray("images") ?: JSONArray()
            if (pictures.length() > 2 * MAX_PAGE_PICTURES) throw damaged()
            val imageNames = List(pictures.length()) { i ->
                (pictures.opt(i) as? String)?.takeIf {
                    it.startsWith("penlens-page-image-v1-$slot-") && PageImages.isReservedFilename(it)
                } ?: throw damaged()
            }
            if (imageNames.toSet().size != imageNames.size) throw damaged()
            val live = storage.notebooks().firstOrNull { it.id == id } ?: throw damaged()
            if (live.pages != slot && live.pages != slot + 1) throw damaged()
            val intended = File(dir, "order.json")
            val validated = StoredPageOrder.read(intended, slot + 1)
            val old = StoredPageOrder.read(intended, slot)
            if (old.size + 1 != validated.size || validated.filterNot { it == slot } != old || !intended.isFile)
                throw damaged()
            val pendingOrder = readBounded(intended, MANIFEST_CAP)
            val notes = attachmentDir(id)
            ensureDirectory(notes)
            val output = File(notes, StoredPageOrder.NAME)
            if (live.pages == slot + 1) {
                if (!output.isFile || !readBounded(output, MANIFEST_CAP).contentEquals(pendingOrder)) throw damaged()
                storage.confirmPageLayout()
                cleanup(dir)
                DocumentTextRevisions.reloaded(id)
                return@publication live
            }
            if (storage.hasInkRecord(id, slot) || fullOrder(live) != old) throw damaged()
            val ink = if (hasInk) readBounded(File(dir, "ink.json"), INK_CAP).toString(Charsets.UTF_8) else null
            val staged = File(dir, "text/$id-attachments")
            for (name in names) {
                val body = readBounded(File(staged, name), TypedBlocks.MAX_ROW_BYTES)
                val target = File(notes, name)
                if (Files.exists(target.toPath(), NOFOLLOW_LINKS)) {
                    if (!readBounded(target, TypedBlocks.MAX_ROW_BYTES).contentEquals(body)) throw damaged()
                } else {
                    val temp = File.createTempFile("clone-", ".tmp", dir)
                    try {
                        putFile(temp, body, TypedBlocks.MAX_ROW_BYTES)
                        if (Files.exists(target.toPath(), NOFOLLOW_LINKS)) throw damaged()
                        Files.move(temp.toPath(), target.toPath(), ATOMIC_MOVE)
                    } finally { temp.delete() }
                }
            }
            val stagedImages = File(dir, "images")
            for (name in imageNames) {
                val source = File(stagedImages, name)
                val target = File(notes, name)
                val there = Files.exists(target.toPath(), NOFOLLOW_LINKS)
                val waiting = Files.isRegularFile(source.toPath(), NOFOLLOW_LINKS)
                if (there == waiting) throw damaged()
                if (waiting) Files.move(source.toPath(), target.toPath(), ATOMIC_MOVE)
            }
            if (live.kind == Kind.PDF) {
                val original = metadata.opt("pdfSource") as? Int ?: throw damaged()
                if (original !in -1 until slot) throw damaged()
                val file = File(notes, PdfPageSources.NAME)
                StoredPageOrder.atomic(file, PdfPageSources.bytes(PdfPageSources.read(file) + (slot to original)), dir)
            }
            StoredPageOrder.atomic(output, pendingOrder, dir)
            val next = live.copy(pages = slot + 1, page = slot, modified = changed)
            storage.publishPageLayout(live, next, slot, ink)
            cleanup(dir)
            DocumentTextRevisions.reloaded(id)
            next
        }
    }

    private fun attachmentDir(id: String): File {
        if (!BOOK_ID.matches(id)) throw damaged()
        ensureDirectory(documents, create = false)
        return File(documents, "$id-attachments").also { if (it.exists()) ensureDirectory(it, create = false) }
    }

    private fun ensureDirectory(dir: File, create: Boolean = true) {
        if (create && !Files.exists(dir.toPath(), NOFOLLOW_LINKS)) dir.mkdir()
        if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) throw damaged()
    }

    private fun putFile(file: File, bytes: ByteArray, cap: Int) {
        if (bytes.size !in 1..cap) throw damaged()
        file.outputStream().use { it.write(bytes); it.fd.sync() }
    }

    private fun readBounded(file: File, cap: Int): ByteArray {
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || file.length() !in 1L..cap.toLong()) throw damaged()
        return file.inputStream().buffered().use { input ->
            val out = ByteArrayOutputStream()
            val chunk = ByteArray(8192)
            while (true) {
                val n = input.read(chunk)
                if (n < 0) break
                if (out.size() + n > cap) throw damaged()
                out.write(chunk, 0, n)
            }
            out.toByteArray()
        }
    }

    private fun cleanup(ownStaging: File) {
        if (ownStaging.parentFile != journal || !BOOK_ID.matches(ownStaging.name) ||
            !Files.isDirectory(ownStaging.toPath(), NOFOLLOW_LINKS)) return
        val marker = File(ownStaging, "prepared.json")
        if (marker.exists() && !marker.delete()) return
        fun drop(dir: File) {
            dir.listFiles().orEmpty().forEach { child ->
                if (Files.isDirectory(child.toPath(), NOFOLLOW_LINKS)) drop(child)
                child.delete()
            }
        }
        drop(ownStaging)
        ownStaging.delete()
    }

    private fun damaged() = CodedIOException(ErrorCode.EDT_554)

    companion object {
        private val LOCK = DocumentTextRevisions.lock
        private val BOOK_ID = Regex("[A-Za-z0-9_-]{1,80}")
        private const val MANIFEST_CAP = 96 * 1024
        private const val INK_CAP = 16 * 1024 * 1024
        private const val MAX_PAGE_PICTURES = 40
        const val HIDDEN_NAME = "penlens-page-hidden-v1.json"
        fun isReservedFilename(name: String) = name == StoredPageOrder.NAME || name == PdfPageSources.NAME || name == HIDDEN_NAME || name == RecordingNames.NAME || name == RecordingDeletions.NAME
    }
}
