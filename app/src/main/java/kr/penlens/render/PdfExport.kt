package kr.penlens.render

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import kr.penlens.domain.Kind
import kr.penlens.domain.Notebook
import kr.penlens.domain.PaperSize
import kr.penlens.domain.NotebookStore
import kr.penlens.domain.Region
import kr.penlens.domain.TypedBlock
import kr.penlens.storage.PdfPageSources
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlin.math.roundToInt
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal object PdfExport {
    private const val IN_PLACE_LIMIT = 120L * 1024 * 1024

    fun annotated(note: Notebook, source: File, store: NotebookStore, destination: OutputStream,
                  displayOrder: List<Int> = (0 until note.pages).toList(),
                  template: PaperTemplate = PaperTemplate.DEFAULT,
                  size: PaperSize = PaperSize.LANDSCAPE,
                  background: Int = Color.WHITE,
                  pictures: (Int, Int) -> List<Pair<Region, Bitmap>> = { _, _ -> emptyList() },
                  sources: Map<Int, Int> = if (note.kind == Kind.PDF) PdfPageSources.read(PdfPageSources.fileFor(source)) else emptyMap(),
                  typed: (Int) -> List<TypedBlock> = { emptyList() }) {
        if (displayOrder.isEmpty() || displayOrder.toSet().size != displayOrder.size || displayOrder.any { it !in 0 until note.pages })
            throw CodedIOException(ErrorCode.EDT_508)
        if (note.kind == Kind.PDF && source.length() in 1..IN_PLACE_LIMIT) {
            val document = try { PdfIncremental(source.readBytes()) } catch (_: IOException) { null } catch (_: RuntimeException) { null }
            if (document != null) {
                checkSources(displayOrder, sources, document.pages.size)
                val overlays = HashMap<Int, PdfIncremental.Overlay>()
                for (index in displayOrder) {
                    val sourcePage = sources[index] ?: index
                    val page = if (sourcePage == -1) PdfIncremental.BLANK else document.pages[sourcePage].second
                    val shown = if (page.rotate % 180 == 0) page.width else page.height
                    val images = pictures(index, (shown * 2.5).toInt().coerceIn(600, 2400))
                    try {
                        PdfInkOverlay.build(page, store.ink(note.id, index), images, typed(index))?.let { overlays[index] = it }
                    } finally { images.forEach { it.second.recycle() } }
                }
                if (displayOrder.size < note.pages) {
                    val bytes = java.io.ByteArrayOutputStream()
                    document.write(bytes, overlays, displayOrder, sources)
                    PdfMerge(destination).apply { addPdf(bytes.toByteArray(), pruneHiddenPages = true); finish() }
                } else document.write(destination, overlays, displayOrder, sources)
                return
            }
        }
        if (note.kind == Kind.PDF) {
            val fd = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
            val renderer = try { PdfRenderer(fd) } catch (t: Throwable) { fd.close(); throw t }
            renderer.use { render ->
                checkSources(displayOrder, sources, render.pageCount)
                write(note, store, destination, render, displayOrder, sources, template, size, Color.WHITE, pictures, typed)
            }
        } else write(note, store, destination, null, displayOrder, sources, template, size, background, pictures, typed)
    }

    private fun checkSources(order: List<Int>, sources: Map<Int, Int>, originalPages: Int) {
        if (order.any { (sources[it] ?: it) !in -1 until originalPages })
            throw CodedIOException(ErrorCode.EDT_509)
    }

    private fun write(note: Notebook, store: NotebookStore, destination: OutputStream, renderer: PdfRenderer?,
                      displayOrder: List<Int>, sources: Map<Int, Int>, template: PaperTemplate, size: PaperSize, background: Int,
                      pictures: (Int, Int) -> List<Pair<Region, Bitmap>>, typed: (Int) -> List<TypedBlock>) {
        val pdf = PdfDocument()
        val typedPainter = TypedBlockPainter()
        try {
            for ((position,index) in displayOrder.withIndex()) {
                val original = sources[index] ?: index
                val source = if (original == -1) null else renderer?.openPage(original)
                try {
                    val w = source?.width ?: if (renderer != null) PdfIncremental.BLANK.width.toInt() else if (size == PaperSize.PORTRAIT) 595 else 850
                    val h = source?.height ?: if (renderer != null) PdfIncremental.BLANK.height.toInt() else if (size == PaperSize.PORTRAIT) 842 else 568
                    val scalePage = minOf(1f, 5000f / maxOf(w,h))
                    val pageW = (w * scalePage).roundToInt().coerceAtLeast(1)
                    val pageH = (h * scalePage).roundToInt().coerceAtLeast(1)
                    val page = pdf.startPage(PdfDocument.PageInfo.Builder(pageW, pageH, position + 1).create())
                    val edge = kotlin.math.sqrt(90.0 * 1024 * 1024 / (4 * displayOrder.size)).toInt().coerceIn(160, 1500)
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                    val bounds = RectF(0f, 0f, pageW.toFloat(), pageH.toFloat())
                    try {
                        page.canvas.drawColor(if (source == null) background else Color.WHITE)
                        if (source != null) {
                            val scale = edge.toFloat() / maxOf(w, h)
                            val bitmap = Bitmap.createBitmap((w * scale).roundToInt().coerceAtLeast(1),
                                (h * scale).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                            bitmap.eraseColor(Color.WHITE)
                            source.render(bitmap, null, Matrix().apply { setScale(scale, scale) },
                                PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                            page.canvas.drawBitmap(bitmap, null, bounds, paint)
                        } else if (renderer == null) template.draw(page.canvas, bounds, paint)
                        val images = pictures(index, (pageW * 2.5f).roundToInt().coerceIn(600, 2400))
                        page.canvas.save(); page.canvas.clipRect(bounds)
                        for ((at, picture) in images) page.canvas.drawBitmap(picture, null, RectF(at.left * pageW, at.top * pageH,
                            at.right * pageW, at.bottom * pageH), paint)
                        page.canvas.restore()
                        typedPainter.draw(page.canvas,bounds,typed(index))
                        StrokeRenderer.draw(page.canvas, bounds, pageW.toFloat() / pageH, store.ink(note.id, index), null, paint)
                    } finally { pdf.finishPage(page) }
                } finally {
                    source?.close()
                }
            }
            pdf.writeTo(destination)
        } finally { pdf.close() }
    }
}
