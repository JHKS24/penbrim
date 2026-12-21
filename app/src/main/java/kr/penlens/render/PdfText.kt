package kr.penlens.render

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.graphics.Point
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.graphics.pdf.PdfRendererPreV
import android.graphics.pdf.models.selection.PageSelection
import android.graphics.pdf.models.selection.SelectionBoundary
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.ext.SdkExtensions
import java.io.File

internal class PdfTextPage(
    val width: Int, val height: Int,
    private val read: () -> List<Pair<String, List<RectF>>>,
    private val find: (String) -> List<List<RectF>>,
    private val pick: (SelectionBoundary, SelectionBoundary) -> PageSelection? = { _, _ -> null },
) {
    val contents: List<Pair<String, List<RectF>>> by lazy(LazyThreadSafetyMode.NONE, read)
    fun search(phrase: String): List<List<RectF>> = find(phrase)

    fun select(start: PointF, stop: PointF): Pair<String, List<RectF>>? =
        chosen(pick(SelectionBoundary(Point(start.x.toInt(), start.y.toInt())), SelectionBoundary(Point(stop.x.toInt(), stop.y.toInt()))))

    fun selectAll(): Pair<String, List<RectF>>? = chosen(pick(SelectionBoundary(0), SelectionBoundary(Int.MAX_VALUE)))

    fun within(area: RectF): Pair<String, List<RectF>>? {
        val all = selectAll() ?: return null
        if (area.left <= 0f && area.top <= 0f && area.right >= width && area.bottom >= height) return all
        val lines = lineBoxes(all.second)
        val parts = lines.filter { it.centerY() in area.top..area.bottom && it.right > area.left && it.left < area.right }
            .mapNotNull { line ->
                val y = line.centerY()
                select(PointF(maxOf(area.left, line.left) + .5f, y), PointF(minOf(area.right, line.right) - .5f, y))
            }
        if (parts.isEmpty()) return null
        val text = parts.joinToString("\n") { it.first.trim('\r', '\n') }
        return if (text.isBlank()) null else text to parts.flatMap { it.second }
    }

    private fun lineBoxes(boxes: List<RectF>): List<RectF> {
        val lines = mutableListOf<RectF>()
        for (box in boxes) {
            val last = lines.lastOrNull()
            val level = last != null && minOf(last.bottom, box.bottom) - maxOf(last.top, box.top) > .5f * minOf(last.height(), box.height())
            if (level) last!!.union(box) else lines += RectF(box)
        }
        return lines
    }

    fun lines(): List<Pair<String, RectF>> {
        val all = selectAll() ?: return emptyList()
        return lineBoxes(all.second).mapNotNull { line ->
            val y = line.centerY()
            val text = select(PointF(line.left + .5f, y), PointF(line.right - .5f, y))?.first?.trim('\r', '\n', ' ')
            if (text.isNullOrBlank()) null else text.replace('\n', ' ') to line
        }
    }

    private fun chosen(selection: PageSelection?): Pair<String, List<RectF>>? {
        val parts = selection?.selectedTextContents ?: return null
        val text = parts.joinToString("") { it.text.orEmpty() }
        if (text.isBlank()) return null
        return text to parts.flatMap { it.bounds }
    }
}

internal object PdfText {
    @TargetApi(35)
    fun page(page: PdfRenderer.Page) = PdfTextPage(page.width, page.height,
        { page.textContents.map { it.text.orEmpty() to it.bounds } }, { phrase -> page.searchText(phrase).map { it.bounds } },
        { a, b -> page.selectContent(a, b) })

    fun olderAvailable(): Boolean = SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 13

    @SuppressLint("NewApi")
    class Older private constructor(private val fd: ParcelFileDescriptor, private val renderer: PdfRendererPreV) : AutoCloseable {
        fun <T> page(index: Int, read: (PdfTextPage) -> T): T = renderer.openPage(index).use { page ->
            read(PdfTextPage(page.width, page.height,
                { page.textContents.map { it.text.orEmpty() to it.bounds } }, { phrase -> page.searchText(phrase).map { it.bounds } },
                { a, b -> page.selectContent(a, b) }))
        }

        override fun close() { runCatching { renderer.close() }; runCatching { fd.close() } }

        companion object {
            fun open(file: File): Older? {
                if (!olderAvailable()) return null
                val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                return try { Older(fd, PdfRendererPreV(fd)) } catch (t: Throwable) { fd.close(); throw t }
            }
        }
    }
}
