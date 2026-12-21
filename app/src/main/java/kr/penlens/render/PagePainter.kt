package kr.penlens.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import kr.penlens.domain.Region
import kr.penlens.domain.Stroke
import kr.penlens.domain.TypedBlock

internal object PagePainter {
    class Page(
        val aspect: Float,
        val template: PaperTemplate?,
        pdf: Bitmap? = null,
        val text: List<TypedBlock> = emptyList(),
        val ink: List<Stroke> = emptyList(),
        val broken: Boolean = false,
        val images: List<Pair<Region, Bitmap>> = emptyList(),
        val background: Int = Color.WHITE,
        val dark: Boolean = false,
        val replay: InkReplay? = null,
        val translations: List<TranslationOverlay.Item> = emptyList(),
        val pdfDark: Boolean = false,
    ) {
        private val sourcePdf = pdf
        val pdf: Bitmap? by lazy { sourcePdf?.let { if (dark == pdfDark) it else PdfPagePictures.turned(it, dark) } }
    }

    fun draw(c: Canvas, rect: RectF, page: Page, paint: Paint, typed: TypedBlockPainter,
             cache: MutableMap<Stroke, StrokePath>? = null, tile: Bitmap? = null, tileArea: RectF? = null,
             ink: List<Stroke> = page.ink) {
        paint.reset(); paint.isAntiAlias = true; paint.isFilterBitmap = true
        val dark = page.dark
        paint.color = NoteColors.shown(if (page.pdf == null) page.background else Color.WHITE, dark)
        c.drawRect(rect, paint)
        val pdf = page.pdf
        if (pdf != null) c.drawBitmap(pdf, null, rect, paint)
        if (tile != null && tileArea != null) c.drawBitmap(tile, null, RectF(rect.left + tileArea.left * rect.width(),
            rect.top + tileArea.top * rect.height(), rect.left + tileArea.right * rect.width(),
            rect.top + tileArea.bottom * rect.height()), paint)
        if (pdf == null && page.template != null) page.template.draw(c, rect, paint, dark)
        if (page.translations.isNotEmpty()) TranslationOverlay.draw(c, rect, page.translations, dark)
        if (page.images.isNotEmpty()) {
            paint.alpha = 255
            c.save(); c.clipRect(rect)
            for ((at, bitmap) in page.images) {
                if (bitmap.isRecycled) continue
                c.drawBitmap(bitmap, null, RectF(rect.left + at.left * rect.width(), rect.top + at.top * rect.height(),
                    rect.left + at.right * rect.width(), rect.top + at.bottom * rect.height()), paint)
            }
            c.restore()
        }
        if (pdf == null && page.broken) {
            paint.color = NoteColors.shown(Color.DKGRAY, dark); paint.textAlign = Paint.Align.CENTER; paint.textSize = rect.width() / 32f
            c.drawText("이 쪽을 표시하지 못했어요.", rect.centerX(), rect.centerY(), paint)
            paint.textAlign = Paint.Align.LEFT
        }
        val replay = page.replay
        val later = if (replay == null) emptyList() else page.text.filter { replay.ahead(it.createdAt) }
        if (later.isEmpty()) typed.draw(c, rect, page.text, dark)
        else {
            typed.draw(c, rect, page.text - later.toSet(), dark)
            val layer = c.saveLayerAlpha(rect, (255 * InkReplay.FAINT).toInt())
            typed.draw(c, rect, later, dark)
            c.restoreToCount(layer)
        }
        StrokeRenderer.draw(c, rect, page.aspect, ink, cache, paint, dark = dark, replay = replay)
    }

    fun image(page: Page, area: Region = Region(0f, 0f, 1f, 1f), width: Int = 1450): Bitmap {
        val asked = width * (area.right - area.left) * (width / page.aspect) * (area.bottom - area.top)
        val fit = if (asked > MAX_PIXELS) kotlin.math.sqrt(MAX_PIXELS / asked) else 1f
        val w = width * fit; val h = w / page.aspect
        val bitmap = Bitmap.createBitmap(((area.right - area.left) * w).toInt().coerceAtLeast(1),
            ((area.bottom - area.top) * h).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val rect = RectF(-area.left * w, -area.top * h, (1 - area.left) * w, (1 - area.top) * h)
        draw(Canvas(bitmap), rect, page, Paint(), TypedBlockPainter())
        return bitmap
    }

    private const val MAX_PIXELS = 24_000_000f
}
