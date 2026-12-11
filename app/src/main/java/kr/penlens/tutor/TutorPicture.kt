package kr.penlens.tutor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import kotlin.math.max
import kotlin.math.min

internal object TutorPicture {
    private const val GRID_LINE = 0x2E1F5FBF
    private const val GRID_TEXT = 0xFF1F4FA6.toInt()
    private const val INK_BOX = 0xFFC8286E.toInt()

    fun band(page: Bitmap): Int = band(page.width, page.height)
    fun band(width: Int, height: Int): Int = (min(width, height) * .032f).toInt().coerceIn(22, 44)

    fun mark(page: Bitmap, anchors: PageAnchors): Bitmap {
        val w = page.width; val h = page.height
        val band = band(w, h)
        val out = Bitmap.createBitmap(w + 2 * band, h + 2 * band, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.WHITE)
        c.drawBitmap(page, band.toFloat(), band.toFloat(), null)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        val grid = anchors.grid
        val cw = w / grid.columns.toFloat(); val ch = h / grid.rows.toFloat()
        paint.color = GRID_LINE; paint.strokeWidth = max(1f, band / 22f)
        for (i in 1 until grid.columns) { val x = band + i * cw; c.drawLine(x, band.toFloat(), x, (band + h).toFloat(), paint) }
        for (j in 1 until grid.rows) { val y = band + j * ch; c.drawLine(band.toFloat(), y, (band + w).toFloat(), y, paint) }
        paint.color = GRID_TEXT; paint.textAlign = Paint.Align.CENTER
        paint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD); paint.textSize = band * .58f
        val mid = -(paint.ascent() + paint.descent()) / 2f
        for (i in 0 until grid.columns) {
            val x = band + (i + .5f) * cw
            c.drawText(grid.column(i), x, band / 2f + mid, paint)
            c.drawText(grid.column(i), x, band + h + band / 2f + mid, paint)
        }
        for (j in 0 until grid.rows) {
            val y = band + (j + .5f) * ch + mid
            c.drawText((j + 1).toString(), band / 2f, y, paint)
            c.drawText((j + 1).toString(), band + w + band / 2f, y, paint)
        }

        val box = RectF()
        paint.textAlign = Paint.Align.LEFT; paint.textSize = max(14f, min(w, h) * .016f)
        val pad = max(3f, w * .004f)
        for (a in anchors.written) {
            box.set(band + a.region.left * w - pad, band + a.region.top * h - pad, band + a.region.right * w + pad, band + a.region.bottom * h + pad)
            paint.style = Paint.Style.STROKE; paint.strokeWidth = max(2f, w / 600f); paint.color = INK_BOX
            c.drawRoundRect(box, pad, pad, paint)
            val label = a.id
            val tw = paint.measureText(label) + pad * 2
            val th = paint.textSize + pad
            val top = if (box.top - th >= 0f) box.top - th else box.top
            paint.style = Paint.Style.FILL
            c.drawRoundRect(RectF(box.left, top, box.left + tw, top + th), pad, pad, paint)
            paint.color = Color.WHITE
            c.drawText(label, box.left + pad, top + th - pad * .5f - paint.descent() / 2f, paint)
        }
        return out
    }
}
