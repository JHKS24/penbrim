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
import kr.penlens.error.requireCoded

internal class ObjectLocks(private val documents: File) {
    constructor(context: Context) : this(File(context.applicationContext.filesDir, "documents"))

    fun read(id: String): Set<String> = runCatching {
        val file = File(directory(id), NAME)
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || file.length() > MAX_BYTES) return emptySet()
        val bytes = file.readBytes()
        if (bytes.size > MAX_BYTES) return emptySet()
        val json = JSONObject(bytes.toString(Charsets.UTF_8))
        if (json.get("version") != 1) return emptySet()
        val rows = json.getJSONArray("ids")
        if (rows.length() > MAX_IDS) return emptySet()
        val ids = List(rows.length()) { rows.get(it) as? String ?: return emptySet() }
        if (ids.any { !ID.matches(it) } || ids != ids.distinct().sorted()) return emptySet()
        ids.toSet()
    }.getOrDefault(emptySet())

    fun write(id: String, ids: Set<String>): Unit = synchronized(NotebookChanges.lock) {
        requireCoded(ids.size <= MAX_IDS && ids.all(ID::matches), ErrorCode.EDT_003)
        val directory = directory(id)
        if (!directory.isDirectory && !directory.mkdirs()) throw bad()
        if (!Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)) throw bad()
        val file = File(directory, NAME)
        if (ids.isEmpty()) {
            NotebookChanges.willPublish(file)
            Files.deleteIfExists(file.toPath())
        } else {
            val bytes = JSONObject().put("version", 1).put("ids", JSONArray(ids.sorted())).toString().toByteArray(Charsets.UTF_8)
            requireCoded(bytes.size <= MAX_BYTES, ErrorCode.EDT_004)
            val staging = File(documents, ".object-lock-staging")
            if (!staging.isDirectory && !staging.mkdirs()) throw bad()
            StoredPageOrder.atomic(file, bytes, staging)
        }
        NotebookChanges.changed(documents.parentFile!!, id, "attach/$NAME")
    }

    private fun directory(id: String): File {
        if (!Regex("[A-Za-z0-9_-]{1,80}").matches(id)) throw bad()
        val dir = File(documents, "$id-attachments")
        if (Files.isSymbolicLink(dir.toPath()) || Files.isSymbolicLink(documents.toPath())) throw bad()
        return dir
    }

    private fun bad() = CodedIOException(ErrorCode.EDT_546)

    companion object {
        const val NAME = "penlens-object-locks-v1.json"
        private const val MAX_BYTES = 256 * 1024
        private const val MAX_IDS = 4_000
        private val ID = Regex("[0-9a-f-]{36}")
        fun isReservedFilename(name: String) = name == NAME
    }
}
