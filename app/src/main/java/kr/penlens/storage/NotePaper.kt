package kr.penlens.storage

import android.content.Context
import kr.penlens.domain.NoteLayout
import kr.penlens.domain.Kind
import kr.penlens.domain.Notebook
import kr.penlens.domain.PaperSize
import kr.penlens.render.PaperTemplate
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal class NotePaper(private val documents: File) {
    constructor(context: Context) : this(File(context.applicationContext.filesDir,"documents"))

    fun read(book: Notebook): PaperTemplate {
        if(book.kind != Kind.NOTE) return PaperTemplate.DEFAULT
        val file = File(directory(book),NAME)
        if(!Files.exists(file.toPath(),NOFOLLOW_LINKS)) return PaperTemplate.DEFAULT
        if(!Files.isRegularFile(file.toPath(),NOFOLLOW_LINKS)) throw bad()
        val raw = file.inputStream().use { it.readNBytes(25) }.toString(Charsets.UTF_8)
        return PaperTemplate.entries.firstOrNull { raw == "v1:${it.name}\n" } ?: throw bad()
    }

    fun save(book: Notebook, template: PaperTemplate) = synchronized(NotebookChanges.lock) {
        if(book.kind != Kind.NOTE) throw bad()
        read(book)
        val directory = directory(book)
        if(!directory.isDirectory && !directory.mkdirs()) throw bad()
        if(!Files.isDirectory(directory.toPath(),NOFOLLOW_LINKS)) throw bad()
        val staging = File(documents,".paper-staging")
        if(!staging.isDirectory && !staging.mkdirs()) throw bad()
        if(!Files.isDirectory(staging.toPath(),NOFOLLOW_LINKS)) throw bad()
        StoredPageOrder.atomic(File(directory,NAME),"v1:${template.name}\n".toByteArray(Charsets.UTF_8),staging)
        NotebookChanges.changed(documents.parentFile!!, book.id, "attach/$NAME")
    }

    fun size(book: Notebook): PaperSize {
        if(book.kind != Kind.NOTE) return PaperSize.LANDSCAPE
        val file = File(directory(book),SIZE_NAME)
        if(!Files.isRegularFile(file.toPath(),NOFOLLOW_LINKS)) return PaperSize.LANDSCAPE
        val raw = runCatching { file.inputStream().use { it.readNBytes(25) }.toString(Charsets.UTF_8) }.getOrDefault("")
        return PaperSize.entries.firstOrNull { raw == "v1:${it.name}\n" } ?: PaperSize.LANDSCAPE
    }

    fun saveSize(book: Notebook, size: PaperSize) = synchronized(NotebookChanges.lock) {
        if(book.kind != Kind.NOTE) throw bad()
        val directory = directory(book)
        if(!directory.isDirectory && !directory.mkdirs()) throw bad()
        val staging = File(documents,".paper-staging")
        if(!staging.isDirectory && !staging.mkdirs()) throw bad()
        StoredPageOrder.atomic(File(directory,SIZE_NAME),"v1:${size.name}\n".toByteArray(Charsets.UTF_8),staging)
        NotebookChanges.changed(documents.parentFile!!, book.id, "attach/$SIZE_NAME")
    }

    fun layout(book: Notebook): NoteLayout? = runCatching {
        val file = File(directory(book), LAYOUT_NAME)
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) return@runCatching null
        val raw = file.inputStream().use { it.readNBytes(25) }.toString(Charsets.UTF_8)
        NoteLayout.entries.firstOrNull { raw == "v1:${it.name}\n" }
    }.getOrNull()

    fun saveLayout(book: Notebook, layout: NoteLayout) = synchronized(NotebookChanges.lock) {
        val directory = directory(book)
        if (!directory.isDirectory && !directory.mkdirs()) throw bad()
        val staging = File(documents, ".paper-staging")
        if (!staging.isDirectory && !staging.mkdirs()) throw bad()
        if (!Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS) ||
            !Files.isDirectory(staging.toPath(), NOFOLLOW_LINKS)) throw bad()
        StoredPageOrder.atomic(File(directory, LAYOUT_NAME), "v1:${layout.name}\n".toByteArray(Charsets.UTF_8), staging)
        NotebookChanges.changed(documents.parentFile!!, book.id, "attach/$LAYOUT_NAME")
    }

    fun color(book: Notebook): Int {
        if(book.kind != Kind.NOTE) return WHITE
        val file = File(directory(book),COLOR_NAME)
        if(!Files.isRegularFile(file.toPath(),NOFOLLOW_LINKS)) return WHITE
        val raw = runCatching { file.inputStream().use { it.readNBytes(16) }.toString(Charsets.UTF_8) }.getOrDefault("")
        return Regex("v1:#([0-9A-F]{6})\n").matchEntire(raw)?.groupValues?.get(1)?.toInt(16)?.let { it or 0xFF000000.toInt() } ?: WHITE
    }

    fun saveColor(book: Notebook, color: Int) = synchronized(NotebookChanges.lock) {
        if(book.kind != Kind.NOTE) throw bad()
        val directory = directory(book)
        if(!directory.isDirectory && !directory.mkdirs()) throw bad()
        val staging = File(documents,".paper-staging")
        if(!staging.isDirectory && !staging.mkdirs()) throw bad()
        val line = "v1:#" + String.format(java.util.Locale.ROOT, "%06X", color and 0xFFFFFF) + "\n"
        StoredPageOrder.atomic(File(directory,COLOR_NAME),line.toByteArray(Charsets.UTF_8),staging)
        NotebookChanges.changed(documents.parentFile!!, book.id, "attach/$COLOR_NAME")
    }

    private fun directory(book: Notebook): File {
        if(!Regex("[A-Za-z0-9_-]{1,80}").matches(book.id)) throw bad()
        val dir = File(documents,"${book.id}-attachments")
        if(Files.isSymbolicLink(dir.toPath()) || Files.isSymbolicLink(documents.toPath())) throw bad()
        return dir
    }
    private fun bad() = CodedIOException(ErrorCode.EDT_543)
    companion object {
        const val NAME = "penlens-note-paper-v1.txt"
        const val SIZE_NAME = "penlens-note-size-v1.txt"
        const val LAYOUT_NAME = "penlens-note-layout-v1.txt"
        const val COLOR_NAME = "penlens-note-color-v1.txt"
        const val WHITE = 0xFFFFFFFF.toInt()
        val COLORS = intArrayOf(WHITE, 0xFFEDEEF0.toInt(), 0xFFF7EEDF.toInt(), 0xFFF7E3E3.toInt(),
            0xFFDDE9EC.toInt(), 0xFFE3F0E4.toInt(), 0xFFFBF4D5.toInt(), 0xFFECE7F5.toInt())
        fun isReservedFilename(name: String) = name == NAME || name == SIZE_NAME || name == COLOR_NAME || name == LAYOUT_NAME
    }
}
