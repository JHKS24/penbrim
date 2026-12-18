package kr.penlens.storage

import android.content.Context
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.net.Uri
import kr.penlens.domain.Kind
import kr.penlens.domain.Notebook
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import java.util.zip.ZipException
import java.util.zip.ZipFile
import kotlin.math.roundToInt
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode
import kr.penlens.error.ErrorLine
import kr.penlens.error.line

internal object SamsungNoteImport {
    data class Imported(val notebook: Notebook, val strokes: Int, val warnings: List<ErrorLine>, val reopened: Boolean = false)

    fun read(context: Context, storage: LocalNotebooks, uri: Uri, name: String, folder: String, external: Boolean = false): Imported {
        val stage = Files.createTempDirectory(context.cacheDir.toPath(), "samsung-note-").toFile()
        try {
            val attachments = File(stage, "attach").apply { mkdir() }
            val ink = File(stage, "ink").apply { mkdir() }
            val safeName = name.substringAfterLast('/').substringAfterLast('\\').filterNot { it.isISOControl() }
            val title = RecordingNames.safeTitle(safeName.replace(Regex("(?i)\\.sdocx$"), "").ifBlank { "삼성 노트" })
            val archive = File(attachments, "${System.currentTimeMillis()}-${title}.sdocx")
            val input = context.contentResolver.openInputStream(uri) ?: throw CodedIOException(ErrorCode.EDT_556)
            val digest = if (external) java.security.MessageDigest.getInstance("SHA-256") else null
            input.use { source ->
                archive.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var size = 0L
                    while (true) {
                        val n = source.read(buffer)
                        if (n < 0) break
                        size += n
                        if (size > 192L * 1024 * 1024) throw CodedIOException(ErrorCode.EDT_557)
                        digest?.update(buffer, 0, n)
                        output.write(buffer, 0, n)
                    }
                }
            }
            val key = digest?.let { "$uri#" + android.util.Base64.encodeToString(it.digest(), android.util.Base64.NO_WRAP) }
            val views = context.getSharedPreferences("samsung-note-view-sources", Context.MODE_PRIVATE)
            if (key != null) {
                val existing = views.getString(key, null)
                storage.notebooks().firstOrNull { it.id == existing && it.id !in storage.trashed() }?.let {
                    return Imported(it, 0, emptyList(), reopened = true)
                }
            }
            val warnings = LinkedHashMap<String, ErrorLine>()
            fun warn(line: ErrorLine) { warnings.putIfAbsent(line.korean, line) }
            val skipped = sortedMapOf<Int, Int>()
            var strokes = 0
            var extraObjects = 0
            val pdf = PdfDocument()
            val backing = File(stage, "source.pdf")
            val document = try {
                val pages = try { ZipFile(archive) } catch (e: ZipException) { throw CodedIOException(ErrorCode.EDT_597, cause = e) }.use { zip ->
                    SamsungNoteObjects(zip, attachments).use { objects ->
                        SamsungNoteReader.read(zip, objects::documentBody) { slot, data, page ->
                            objects.beginPage(slot, data, page.width, page.height)
                            for (record in page.other) {
                                if (!objects.objectRecord(record.type, data, record.start, record.length)) skipped[record.type] = (skipped[record.type] ?: 0) + 1
                            }
                            val scale = minOf(1.0, 12000.0 / maxOf(page.width, page.height))
                            val width = (page.width * scale).roundToInt().coerceAtLeast(1)
                            val height = (page.height * scale).roundToInt().coerceAtLeast(1)
                            val sheet = pdf.startPage(PdfDocument.PageInfo.Builder(width, height, slot + 1).create())
                            try {
                                sheet.canvas.drawColor(Color.WHITE)
                                sheet.canvas.scale(width.toFloat() / page.width, height.toFloat() / page.height)
                                objects.drawBackgroundAndFinish(sheet.canvas)
                            } finally { pdf.finishPage(sheet) }
                            if (page.strokes.isNotEmpty()) File(ink, "$slot.pli").writeBytes(InkCodec.encode(page.strokes))
                            strokes += page.strokes.size
                        }.also { extraObjects = objects.importedObjects; objects.warnings.forEach(::warn) }
                    }
                }
                backing.outputStream().use(pdf::writeTo)
                pages
            } finally { pdf.close() }
            if (skipped.isNotEmpty()) {
                val labels = mapOf(1 to ErrorCode.EDT_616, 2 to ErrorCode.EDT_617, 3 to ErrorCode.EDT_618, 7 to ErrorCode.EDT_619,
                    8 to ErrorCode.EDT_620, 10 to ErrorCode.EDT_621, 13 to ErrorCode.EDT_622, 14 to ErrorCode.EDT_623, 15 to ErrorCode.EDT_616)
                val known = linkedMapOf<ErrorCode, Int>()
                for ((type, count) in skipped) labels[type]?.let { known[it] = (known[it] ?: 0) + count }
                known.forEach { (code, count) -> warn(code.line(count)) }
                for ((type, count) in skipped) if (type !in labels) warn(ErrorCode.EDT_624.line(type, count))
            }
            if (strokes == 0 && extraObjects == 0 && warnings.isNotEmpty()) {
                throw CodedIOException(ErrorCode.EDT_558, warnings.keys.joinToString("\n"))
            }
            val book = Notebook(UUID.randomUUID().toString(), document.title.ifBlank { title }, Kind.PDF, folder, document.pages, modified = System.currentTimeMillis())
            storage.publishImported(book, backing, ink, attachments)
            if (key != null) views.edit().putString(key, book.id).apply()
            return Imported(book, strokes, warnings.values.toList())
        } finally { stage.deleteRecursively() }
    }
}
