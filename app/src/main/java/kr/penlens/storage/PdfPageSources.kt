package kr.penlens.storage

import kr.penlens.domain.PageOrder
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal object PdfPageSources {
    const val NAME = "penlens-pdf-pages-v1.json"
    const val BLANK_WIDTH = 595
    const val BLANK_HEIGHT = 842
    fun fileFor(pdf: File) = File(pdf.parentFile, "${pdf.nameWithoutExtension}-attachments/$NAME")

    fun read(file: File): Map<Int, Int> {
        if (!file.exists()) return emptyMap()
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || file.length() > 96 * 1024) throw CodedIOException(INVALID)
        return decode(file.readBytes())
    }

    private val INVALID = ErrorCode.EDT_596

    fun decode(bytes: ByteArray): Map<Int, Int> {
        return try {
            val root = JSONObject(bytes.toString(Charsets.UTF_8))
            if (root.opt("version") != 1) throw CodedIOException(INVALID)
            val rows = root.getJSONObject("sources")
            rows.keys().asSequence().associate { key ->
                val slot = key.toIntOrNull() ?: throw CodedIOException(INVALID)
                val original = rows.opt(key) as? Int ?: throw CodedIOException(INVALID)
                if (slot !in 1 until PageOrder.MAX_PAGES || original !in -1 until slot) throw CodedIOException(INVALID)
                slot to original
            }
        } catch (e: org.json.JSONException) { throw CodedIOException(INVALID, cause = e) }
    }

    fun bytes(sources: Map<Int, Int>): ByteArray {
        val rows = JSONObject()
        sources.forEach { (slot, original) -> rows.put(slot.toString(), original) }
        return JSONObject().put("version", 1).put("sources", rows).toString().toByteArray(Charsets.UTF_8)
    }
}
