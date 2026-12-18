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

internal class PageBookmarks(private val documents: File) {
    constructor(context: Context) : this(File(context.applicationContext.filesDir, "documents"))

    fun read(id: String): Set<Int> {
        val file = File(directory(id), NAME)
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || file.length() > MAX_BYTES) return emptySet()
        return runCatching {
            val o = JSONObject(file.readText(Charsets.UTF_8))
            if (o.getInt("version") != 1) return emptySet()
            val a = o.getJSONArray("slots")
            (0 until a.length()).map { a.getInt(it) }.filter { it in 0..4999 }.toSet()
        }.getOrDefault(emptySet())
    }

    fun save(id: String, slots: Set<Int>) = synchronized(NotebookChanges.lock) {
        val directory = directory(id)
        if (!directory.isDirectory && !directory.mkdirs()) throw bad()
        if (!Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)) throw bad()
        val staging = File(documents, ".bookmark-staging")
        if (!staging.isDirectory && !staging.mkdirs()) throw bad()
        val bytes = JSONObject().put("version", 1).put("slots", JSONArray(slots.sorted())).toString().toByteArray(Charsets.UTF_8)
        StoredPageOrder.atomic(File(directory, NAME), bytes, staging)
        NotebookChanges.changed(documents.parentFile!!, id, "attach/$NAME")
    }

    private fun directory(id: String): File {
        if (!Regex("[A-Za-z0-9_-]{1,80}").matches(id)) throw bad()
        val dir = File(documents, "$id-attachments")
        if (Files.isSymbolicLink(dir.toPath()) || Files.isSymbolicLink(documents.toPath())) throw bad()
        return dir
    }

    private fun bad() = CodedIOException(ErrorCode.EDT_547)

    companion object {
        const val NAME = "penlens-page-bookmarks-v1.json"
        private const val MAX_BYTES = 64L * 1024
        fun isReservedFilename(name: String) = name == NAME
    }
}
