package kr.penlens.storage

import kr.penlens.domain.PageOrder
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal object StoredPageOrder {
    const val NAME = "penlens-page-order-v1.json"
    private const val CAP = 96 * 1024

    fun read(file: File, pageCount: Int): List<Int> {
        if (!Files.exists(file.toPath(), NOFOLLOW_LINKS)) return PageOrder.identity(pageCount)
        return readOrThrow(file, pageCount)
    }

    private fun readOrThrow(file: File, pageCount: Int): List<Int> {
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || file.length() !in 1L..CAP.toLong()) throw damaged()
        return try {
            val raw = file.inputStream().buffered().use { input ->
                val out = ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                while (true) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    if (out.size() + n > CAP) throw damaged()
                    out.write(chunk, 0, n)
                }
                out.toString("UTF-8")
            }
            val obj = JSONObject(raw)
            val allKeys = obj.keys().asSequence().toSet()
            if (obj.opt("version") != 1 || allKeys !in setOf(setOf("version", "slots"), setOf("version", "slots", "before")))
                throw damaged()
            val current = list(obj.getJSONArray("slots"))
            val prior = if (obj.has("before")) list(obj.getJSONArray("before")) else null
            if (prior != null && prior.size + 1 != current.size) throw damaged()
            when {
                pageCount <= 0 -> throw damaged()
                pageCount == current.size -> current
                prior != null && pageCount == prior.size -> prior
                pageCount > current.size && pageCount <= PageOrder.MAX_PAGES -> current + (current.size until pageCount)
                else -> throw damaged()
            }
        } catch (_: org.json.JSONException) { throw damaged() }
    }

    fun bytes(next: List<Int>, prior: List<Int>? = null): ByteArray {
        val obj = JSONObject().put("version", 1).put("slots", JSONArray(PageOrder.validate(next)))
        if (prior != null) {
            if (prior.size + 1 != next.size) throw damaged()
            obj.put("before", JSONArray(PageOrder.validate(prior)))
        }
        return obj.toString().toByteArray(Charsets.UTF_8).also { if (it.size > CAP) throw damaged() }
    }

    private fun list(rows: JSONArray): List<Int> {
        if (rows.length() !in 1..PageOrder.MAX_PAGES) throw damaged()
        return PageOrder.validate(List(rows.length()) { index -> rows.opt(index) as? Int ?: throw damaged() })
    }

    fun atomic(file: File, bytes: ByteArray, stage: File) {
        val temporary = File.createTempFile("page-order-", ".tmp", stage)
        try {
            temporary.outputStream().use { it.write(bytes); it.fd.sync() }
            NotebookChanges.willPublish(file)
            Files.move(temporary.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { temporary.delete() }
    }

    private fun damaged() = CodedIOException(ErrorCode.EDT_571)
}
