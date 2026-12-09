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
import java.util.zip.ZipFile
import kotlin.math.roundToInt

internal object SamsungNoteImport {
    data class Imported(val notebook: Notebook, val strokes: Int, val warnings: Set<String>, val reopened: Boolean = false)

    fun read(context: Context, storage: LocalNotebooks, uri: Uri, name: String, folder: String, external: Boolean = false): Imported {
        val stage = Files.createTempDirectory(context.cacheDir.toPath(), "samsung-note-").toFile()
        try {
            val attachments = File(stage, "attach").apply { mkdir() }
            val ink = File(stage, "ink").apply { mkdir() }
            val safeName = name.substringAfterLast('/').substringAfterLast('\\').filterNot { it.isISOControl() }
            val title = RecordingNames.safeTitle(safeName.replace(Regex("(?i)\\.sdocx$"), "").ifBlank { "삼성 노트" })
            val archive = File(attachments, "${System.currentTimeMillis()}-${title}.sdocx")
            val input = context.contentResolver.openInputStream(uri) ?: throw IOException("선택한 파일을 열지 못했어요.")
            val digest = if (external) java.security.MessageDigest.getInstance("SHA-256") else null
            input.use { source ->
                archive.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var size = 0L
                    while (true) {
                        val n = source.read(buffer)
                        if (n < 0) break
                        size += n
                        if (size > 192L * 1024 * 1024) throw IOException("192MB를 넘는 삼성 노트 파일이에요.")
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
                    return Imported(it, 0, emptySet(), reopened = true)
                }
            }
            val warnings = linkedSetOf<String>()
            val skipped = sortedMapOf<Int, Int>()
            var strokes = 0
            var extraObjects = 0
            val pdf = PdfDocument()
            val backing = File(stage, "source.pdf")
            val document = try {
                val pages = ZipFile(archive).use { zip ->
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
                        }.also { extraObjects = objects.importedObjects; warnings.addAll(objects.warnings) }
                    }
                }
                backing.outputStream().use(pdf::writeTo)
                pages
            } finally { pdf.close() }
            if (skipped.isNotEmpty()) {
                val labels = mapOf(1 to "필기", 2 to "글상자", 3 to "사진", 7 to "도형", 8 to "선", 10 to "음성",
                    13 to "웹 콘텐츠", 14 to "그림", 15 to "필기")
                warnings += "지원하지 않는 개체 " + skipped.entries.joinToString { (type, count) -> "${labels[type] ?: "유형 $type"} ${count}개" }
            }
            if (strokes == 0 && extraObjects == 0 && warnings.isNotEmpty()) {
                throw IOException("이 문서의 내용을 변환하지 못했어요.\n" + warnings.joinToString("\n"))
            }
            val book = Notebook(UUID.randomUUID().toString(), document.title.ifBlank { title }, Kind.PDF, folder, document.pages, modified = System.currentTimeMillis())
            storage.publishImported(book, backing, ink, attachments)
            if (key != null) views.edit().putString(key, book.id).apply()
            return Imported(book, strokes, warnings)
        } finally { stage.deleteRecursively() }
    }
}
