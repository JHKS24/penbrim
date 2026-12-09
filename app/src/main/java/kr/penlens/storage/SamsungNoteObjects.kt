package kr.penlens.storage

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import kr.penlens.domain.PageImage
import kr.penlens.domain.Region
import kr.penlens.domain.TextRole
import kr.penlens.domain.TypedBlock
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.BufferUnderflowException
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlin.math.max
import kotlin.math.roundToInt

internal class SamsungNoteObjects(private val zip: ZipFile, private val attachments: File) : Closeable {
    private val issues = linkedSetOf<String>()
    private val usedMedia = mutableSetOf<String>()
    val warnings: Set<String> get() {
        val other = zip.entries().asSequence().filter { !it.isDirectory && it.name.startsWith("media/") &&
            it.name != "media/mediaInfo.dat" && !it.name.endsWith(".spi", true) && it.name !in usedMedia }.count()
        return if (other == 0) issues else issues + "추가 미디어 ${other}개는 원본 파일에 보관"
    }
    var importedObjects = 0
        private set

    private val media = zip.getEntry("media/mediaInfo.dat")?.let { entry ->
        parse("첨부 파일 목록") {
            if (entry.size !in 0..16_777_216L) throw IOException("첨부 파일 목록이 너무 커요.")
            SamsungObjectData.media(zip.getInputStream(entry).use { it.readNBytes(entry.size.toInt()) })
        }
    }.orEmpty()
    private val pictures = PageImages(attachments.parentFile!!)
    private val texts = TypedBlocks(attachments.parentFile!!)
    private var bodies = emptyList<String>()
    private var bodyBytes: ByteArray? = null
    private val inline = mutableMapOf<Int, MutableList<SamsungObjectData.Record>>()
    private val pdfs = mutableMapOf<Int, PdfRenderer>()
    private var page = 0
    private var width = 0
    private var height = 0
    private var background: SamsungObjectData.Background? = null

    init {
        if (zip.entries().asSequence().any { it.name.substringAfterLast('.').lowercase() in AUDIO })
            issues += "음성 녹음은 원본 파일에 보관"
    }

    fun documentBody(data: ByteArray, start: Int, length: Int, pageCount: Int) {
        if (length == 0) return
        val content = parse("문서 본문") { SamsungObjectData.read(data, start, length) }?.content ?: return
        val sections = content.sections
        val text = content.text
        bodies = when {
            sections.size == pageCount && sections.all { (start, count) -> start in 0..text.length && count in 0..text.length - start } ->
                sections.map { (start, count) -> text.substring(start, start + count) }
            else -> {
                if (text.replace("\uFFFC", "").isNotBlank() && pageCount > 1) issues += "페이지 범위가 없는 본문은 첫 쪽에 모아 가져옴"
                listOf(text)
            }
        }
        for (record in content.children) {
            if (record.type != 2 && record.type != 3) {
                issues += "본문 개체 유형 ${record.type}은 원본 파일에 보관"
                continue
            }
            val owner = if (pageCount == 1) 0 else parse("본문 개체 위치") {
                SamsungObjectData.read(data, record.start, record.length)?.page
            }
            if (owner != null && owner in 0 until pageCount) {
                inline.getOrPut(owner) { mutableListOf() } += record
                bodyBytes = data
            } else issues += "페이지를 확인할 수 없는 본문 개체는 원본 파일에 보관"
        }
    }

    fun beginPage(slot: Int, bytes: ByteArray, width: Int, height: Int) {
        this.page = slot
        this.width = width
        this.height = height
        background = parse("쪽 배경") { SamsungObjectData.background(bytes) }
        if (background?.other == true) issues += "사용자 지정 용지는 원본 파일에 보관"
        val body = bodies.getOrNull(slot)?.replace("\uFFFC", "").orEmpty()
        if (body.isNotBlank()) {
            val chunks = mutableListOf<String>()
            var from = 0
            while (from < body.length) {
                var end = minOf(from + TypedBlock.MAX_TEXT_POINTS, body.length)
                if (end < body.length) {
                    val newline = body.lastIndexOf('\n', end - 1)
                    if (newline >= from) end = newline + 1
                    else if (body[end - 1].isHighSurrogate()) end--
                }
                chunks += body.substring(from, end)
                from = end
            }
            chunks.forEachIndexed { i, chunk ->
                saveText(chunk, Region(.04f, .035f + .93f * i / chunks.size, .96f, .035f + .93f * (i + 1) / chunks.size),
                    if (i == 0) TextRole.BODY else TextRole.BOX)
            }
        }
        for (record in inline.remove(slot).orEmpty()) {
            if (!objectRecord(record.type, bodyBytes!!, record.start, record.length)) {
                issues += "본문 개체 유형 ${record.type}은 원본 파일에 보관"
            } else if (record.type == 3) {
                issues += "본문 사진은 파일에 저장된 위치로 가져옴"
            }
        }
    }

    fun objectRecord(type: Int, data: ByteArray, start: Int, length: Int): Boolean {
        if (type != 2 && type != 3) return false
        val item = parse("글상자·사진") { SamsungObjectData.read(data, start, length) } ?: return false
        if (!item.box.usable() || !item.angle.isFinite()) return false
        val box = Region(item.box.left / width, item.box.top / height, item.box.right / width, item.box.bottom / height)
        if (type == 2) {
            if (item.angle != 0f) issues += "회전 글상자는 저장된 위치에 가로 글상자로 가져옴"
            val content = item.content ?: return false
            if (content.children.isNotEmpty()) issues += "글상자 안의 중첩 개체는 원본 파일에 보관"
            return saveText(content.text.replace("\uFFFC", ""), box, TextRole.BOX)
        }
        if (item.imageTransform) return false
        val asset = item.media?.let(::asset) ?: return false
        val probe = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        zip.getInputStream(asset).use { BitmapFactory.decodeStream(it, null, probe) }
        val ext = when (probe.outMimeType) {
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            else -> return false
        }
        val id = UUID.randomUUID().toString()
        val timestamp = System.currentTimeMillis()
        if (item.angle == 0f && item.crop == null) {
            val image = PageImage(id, page, box, timestamp, ext)
            pictures.stage(attachments, image) { output -> zip.getInputStream(asset).use { it.copyTo(output) } }
        } else {
            val area = RectF(item.box.left, item.box.top, item.box.right, item.box.bottom)
            val pivot = item.pivot ?: (area.centerX() to area.centerY())
            val rotation = Matrix().apply { setRotate(item.angle, pivot.first, pivot.second) }
            val rotated = RectF(area).also { rotation.mapRect(it) }
            val region = Region(rotated.left / width, rotated.top / height, rotated.right / width, rotated.bottom / height)
            val crop = item.crop
            if (crop != null && (!crop.usable() || crop.left < 0 || crop.top < 0 ||
                crop.right > probe.outWidth || crop.bottom > probe.outHeight)) return false
            val decode = BitmapFactory.Options()
            while (max(probe.outWidth, probe.outHeight) / decode.inSampleSize.coerceAtLeast(1) > 4096)
                decode.inSampleSize = decode.inSampleSize.coerceAtLeast(1) * 2
            val bitmap = zip.getInputStream(asset).use { BitmapFactory.decodeStream(it, null, decode) } ?: return false
            try {
                val sx = bitmap.width.toFloat() / probe.outWidth
                val sy = bitmap.height.toFloat() / probe.outHeight
                val source = crop?.let { Rect((it.left * sx).roundToInt(), (it.top * sy).roundToInt(),
                    (it.right * sx).roundToInt(), (it.bottom * sy).roundToInt()) }
                val density = minOf((source?.width() ?: bitmap.width) / area.width(),
                    (source?.height() ?: bitmap.height) / area.height(), 3072f / max(rotated.width(), rotated.height()))
                val output = Bitmap.createBitmap((rotated.width() * density).roundToInt().coerceAtLeast(1),
                    (rotated.height() * density).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                try {
                    Canvas(output).apply {
                        scale(output.width / rotated.width(), output.height / rotated.height())
                        translate(-rotated.left, -rotated.top)
                        concat(rotation)
                        drawBitmap(bitmap, source, area, PDF_PAINT)
                    }
                    pictures.stage(attachments, PageImage(id, page, region, timestamp, "png")) { stream ->
                        if (!output.compress(Bitmap.CompressFormat.PNG, 100, stream)) throw IOException("사진을 저장하지 못했어요.")
                    }
                } finally { output.recycle() }
            } finally { bitmap.recycle() }
        }
        usedMedia += asset.name
        importedObjects++
        return true
    }

    private fun saveText(value: String, bounds: Region, role: TextRole): Boolean {
        val normalized = value.replace("\r\n", "\n").replace('\r', '\n')
        if (normalized.isBlank()) return true
        val block = TypedBlock(UUID.randomUUID().toString(), page, bounds, normalized, System.currentTimeMillis(), role = role)
        if (!block.isValid()) {
            issues += "Penbrim 글상자 범위를 넘는 텍스트는 원본 파일에 보관"
            return false
        }
        texts.stage(attachments, block)
        issues += "삼성 글꼴·문단 서식은 기본 서식으로 가져옴"
        importedObjects++
        return true
    }

    fun drawBackgroundAndFinish(canvas: Canvas) {
        val bg = background ?: return
        bg.color?.let(canvas::drawColor)
        for (placement in bg.pdf) {
            val renderer = pdfs[placement.media] ?: openPdf(placement.media)?.also { pdfs[placement.media] = it }
            val box = placement.box
            if (renderer == null || placement.index !in 0 until renderer.pageCount || !box.usable()) {
                issues += "읽을 수 없는 PDF 배경은 원본 파일에 보관"
                continue
            }
            renderer.openPage(placement.index).use { source ->
                val scale = minOf(1f, 1800f / max(box.width, box.height))
                val bitmap = Bitmap.createBitmap((box.width * scale).roundToInt().coerceAtLeast(1),
                    (box.height * scale).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                try {
                    bitmap.eraseColor(Color.WHITE)
                    source.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                    canvas.drawBitmap(bitmap, null, RectF(box.left, box.top, box.right, box.bottom), PDF_PAINT)
                } finally { bitmap.recycle() }
            }
            importedObjects++
        }
        if (bg.pdf.isNotEmpty()) issues += "내장 PDF는 페이지 배경 이미지로 가져옴"
    }

    private fun asset(id: Int): ZipEntry? = media[id]?.let { zip.getEntry("media/$it") }

    private fun openPdf(id: Int): PdfRenderer? {
        val entry = asset(id) ?: return null
        val file = File.createTempFile("samsung-pdf-", ".pdf", attachments.parentFile)
        try {
            zip.getInputStream(entry).use { input -> file.outputStream().use { input.copyTo(it) } }
            val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            try {
                return PdfRenderer(descriptor).also { usedMedia += entry.name }
            } catch (_: IOException) {
                descriptor.close()
            } catch (_: SecurityException) {
                descriptor.close()
            }
            return null
        } finally { file.delete() }
    }

    private inline fun <T> parse(label: String, read: () -> T): T? {
        try {
            return read()
        } catch (_: IOException) {
            issues += "$label 일부는 원본 파일에 보관"
        } catch (_: BufferUnderflowException) {
            issues += "$label 일부는 원본 파일에 보관"
        } catch (_: IllegalArgumentException) {
            issues += "$label 일부는 원본 파일에 보관"
        }
        return null
    }

    override fun close() { pdfs.values.forEach { it.close() } }

    private companion object {
        val AUDIO = setOf("m4a", "aac", "mp3", "wav", "ogg", "amr")
        val PDF_PAINT = Paint(Paint.FILTER_BITMAP_FLAG)
    }
}
