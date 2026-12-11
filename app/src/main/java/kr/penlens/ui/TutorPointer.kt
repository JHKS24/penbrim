package kr.penlens.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RadialGradient
import android.graphics.Shader
import android.view.View
import kr.penlens.domain.Region

internal class PointerStyle(val shape: Shape, val color: Int, val size: Float, val hotX: Float = .5f, val hotY: Float = .5f) {
    enum class Shape(val key: String) { FINGER("finger"), ARROW("arrow"), STICK("stick"), LASER("laser"), RING("ring"), IMAGE("image") }

    fun colorFor(step: Int) = if (color == STEP) step else color

    companion object {
        const val STEP = 0
        const val MIN_SIZE = .75f
        const val MAX_SIZE = 1.75f
        private const val PREFS = "penlens-tutor"

        fun load(context: Context): PointerStyle {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            var shape = Shape.entries.firstOrNull { it.key == p.getString("pointer.shape", null) } ?: Shape.FINGER
            if (shape == Shape.IMAGE && !imageFile(context).isFile) shape = Shape.FINGER
            return PointerStyle(shape, p.getInt("pointer.color", STEP), p.getFloat("pointer.size", 1f).coerceIn(MIN_SIZE, MAX_SIZE),
                p.getFloat("pointer.hotX", .5f).coerceIn(0f, 1f), p.getFloat("pointer.hotY", .5f).coerceIn(0f, 1f))
        }

        fun save(context: Context, style: PointerStyle) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("pointer.shape", style.shape.key).putInt("pointer.color", style.color)
                .putFloat("pointer.size", style.size).putFloat("pointer.hotX", style.hotX).putFloat("pointer.hotY", style.hotY).apply()
        }

        fun imageFile(context: Context) = java.io.File(context.filesDir, "tutor-pointer.png")

        fun keepImage(context: Context, uri: android.net.Uri): Boolean = runCatching {
            val source = android.graphics.ImageDecoder.createSource(context.contentResolver, uri)
            val bitmap = android.graphics.ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                val side = maxOf(info.size.width, info.size.height)
                if (side > 256) decoder.setTargetSize(info.size.width * 256 / side, info.size.height * 256 / side)
                decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
            }
            val file = imageFile(context)
            val staged = java.io.File(file.parentFile, file.name + ".part")
            staged.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            staged.renameTo(file).also { TutorPointer.forget() }
        }.getOrDefault(false)
    }
}

internal object TutorColors {
    private val light = intArrayOf(0xFF3A63C9.toInt(), 0xFFC2641A.toInt(), 0xFF1F8456.toInt(), 0xFF7A4FC4.toInt(), 0xFFC23F69.toInt(), 0xFF13808C.toInt())
    private val dark = intArrayOf(0xFF8EA9F5.toInt(), 0xFFF0A866.toInt(), 0xFF74CDA0.toInt(), 0xFFB9A0F2.toInt(), 0xFFF29AB7.toInt(), 0xFF6CCAD4.toInt())

    fun step(i: Int, darkPage: Boolean = false): Int = (if (darkPage) dark else light)[Math.floorMod(i, light.size)]

    fun alpha(color: Int, a: Int) = (color and 0x00FFFFFF) or (a.coerceIn(0, 255) shl 24)
}

internal object TutorPointer {
    enum class Mark { TEXT, INK, AREA }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
    private val path = Path()

    fun tip(region: Region, mark: Mark, shape: PointerStyle.Shape): PointF {
        val cx = (region.left + region.right) / 2f
        val cy = (region.top + region.bottom) / 2f
        if (mark == Mark.AREA) return PointF(cx, cy)
        return when (shape) {
            PointerStyle.Shape.ARROW, PointerStyle.Shape.STICK -> PointF(minOf(region.right + .004f, .995f), cy)
            PointerStyle.Shape.FINGER -> PointF(cx, minOf(region.bottom + .002f, .995f))
            PointerStyle.Shape.LASER, PointerStyle.Shape.RING, PointerStyle.Shape.IMAGE -> PointF(cx, cy)
        }
    }

    private fun edgeFor(color: Int): Int {
        val r = (color shr 16 and 0xFF) / 255f; val g = (color shr 8 and 0xFF) / 255f; val b = (color and 0xFF) / 255f
        return if (.2126f * r + .7152f * g + .0722f * b > .72f) 0xFF3A3F4A.toInt() else 0xFFFFFFFF.toInt()
    }

    private var image: android.graphics.Bitmap? = null
    private var imageStamp = 0L

    fun forget() { image = null; imageStamp = 0L }

    private fun imageOf(context: Context): android.graphics.Bitmap? {
        val file = PointerStyle.imageFile(context)
        if (!file.isFile) return null
        if (image == null || imageStamp != file.lastModified()) {
            image = android.graphics.BitmapFactory.decodeFile(file.path); imageStamp = file.lastModified()
        }
        return image
    }

    fun draw(c: Canvas, shape: PointerStyle.Shape, x: Float, y: Float, color: Int, dp: Float, scale: Float, tap: Float = 1f,
             context: Context? = null, hotX: Float = .5f, hotY: Float = .5f) {
        val s = dp * scale
        if (tap < 1f) {
            stroke.color = TutorColors.alpha(color, ((1f - tap) * 150).toInt())
            stroke.strokeWidth = 2f * s
            c.drawCircle(x, y, (6f + 18f * tap) * s, stroke)
        }
        when (shape) {
            PointerStyle.Shape.ARROW -> arrow(c, x, y, color, s)
            PointerStyle.Shape.FINGER -> finger(c, x, y + (if (tap < 1f) (1f - tap) * 2.5f * s else 0f), color, s)
            PointerStyle.Shape.STICK -> stick(c, x, y, color, s)
            PointerStyle.Shape.LASER -> laser(c, x, y, color, s)
            PointerStyle.Shape.RING -> ring(c, x, y, color, s)
            PointerStyle.Shape.IMAGE -> {
                val bitmap = context?.let(::imageOf)
                if (bitmap == null) finger(c, x, y, color, s)
                else {
                    val h = 44f * s; val w = h * bitmap.width / bitmap.height
                    val left = x - hotX * w; val top = y - hotY * h
                    c.drawBitmap(bitmap, null, android.graphics.RectF(left, top, left + w, top + h), bitmapPaint)
                }
            }
        }
    }

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private fun stick(c: Canvas, x: Float, y: Float, color: Int, s: Float) {
        val len = 46f * s
        val ex = x + len * .8f; val ey = y + len * .6f
        stroke.color = edgeFor(color); stroke.strokeWidth = 6.5f * s
        c.drawLine(x, y, ex, ey, stroke)
        stroke.color = color; stroke.strokeWidth = 3.5f * s
        c.drawLine(x, y, ex, ey, stroke)
        stroke.color = TutorColors.alpha(0xFF3A3F4A.toInt(), 0xFF); stroke.strokeWidth = 5f * s
        c.drawLine(x + (ex - x) * .72f, y + (ey - y) * .72f, ex, ey, stroke)
        fill.color = color
        c.drawCircle(x, y, 3.2f * s, fill)
        stroke.color = edgeFor(color); stroke.strokeWidth = 1.2f * s
        c.drawCircle(x, y, 3.2f * s, stroke)
    }

    private fun outline(c: Canvas, color: Int, s: Float) {
        fill.color = color
        fill.setShadowLayer(3f * s, 0f, s, 0x44000000)
        c.drawPath(path, fill)
        fill.clearShadowLayer()
        stroke.color = edgeFor(color); stroke.strokeWidth = 1.5f * s
        c.drawPath(path, stroke)
    }

    private fun arrow(c: Canvas, x: Float, y: Float, color: Int, s0: Float) {
        val s = s0 * 1.2f
        path.reset()
        path.moveTo(x, y)
        path.lineTo(x, y + 19 * s); path.lineTo(x + 4.6f * s, y + 14.8f * s); path.lineTo(x + 8f * s, y + 22.4f * s)
        path.lineTo(x + 11.2f * s, y + 21f * s); path.lineTo(x + 7.8f * s, y + 13.6f * s); path.lineTo(x + 13.8f * s, y + 13.6f * s)
        path.close()
        outline(c, color, s0)
    }

    private fun finger(c: Canvas, x: Float, y: Float, color: Int, s0: Float) {
        val u = s0 * 1.25f
        fun px(v: Float) = x + (v - 8f) * u
        fun py(v: Float) = y + (v - 1.5f) * u
        path.reset()
        path.moveTo(px(6.5f), py(3f))
        path.cubicTo(px(6.5f), py(2.17f), px(7.17f), py(1.5f), px(8f), py(1.5f))
        path.cubicTo(px(8.83f), py(1.5f), px(9.5f), py(2.17f), px(9.5f), py(3f))
        path.lineTo(px(9.5f), py(9.3f))
        path.cubicTo(px(9.5f), py(8.6f), px(10.1f), py(8f), px(11f), py(8f))
        path.cubicTo(px(11.9f), py(8f), px(12.5f), py(8.6f), px(12.5f), py(9.3f))
        path.lineTo(px(12.5f), py(10f))
        path.cubicTo(px(12.5f), py(9.3f), px(13.1f), py(8.8f), px(14f), py(8.8f))
        path.cubicTo(px(14.9f), py(8.8f), px(15.5f), py(9.4f), px(15.5f), py(10.1f))
        path.lineTo(px(15.5f), py(10.8f))
        path.cubicTo(px(15.5f), py(10.2f), px(16.1f), py(9.7f), px(17f), py(9.7f))
        path.cubicTo(px(17.9f), py(9.7f), px(18.5f), py(10.3f), px(18.5f), py(11f))
        path.lineTo(px(18.5f), py(15.5f))
        path.cubicTo(px(18.5f), py(19f), px(16f), py(21.5f), px(12.5f), py(21.5f))
        path.lineTo(px(11f), py(21.5f))
        path.cubicTo(px(8.6f), py(21.5f), px(7.2f), py(20.6f), px(5.9f), py(19.1f))
        path.lineTo(px(2.9f), py(15.6f))
        path.cubicTo(px(2.3f), py(14.9f), px(2.4f), py(13.9f), px(3.1f), py(13.4f))
        path.cubicTo(px(3.8f), py(12.9f), px(4.7f), py(13f), px(5.3f), py(13.6f))
        path.lineTo(px(6.5f), py(14.8f))
        path.close()
        outline(c, color, s0)
        stroke.color = TutorColors.alpha(edgeFor(color), 0xCC); stroke.strokeWidth = 1.1f * s0
        c.drawLine(px(9.5f), py(9.6f), px(9.5f), py(12.6f), stroke)
        c.drawLine(px(12.5f), py(10.3f), px(12.5f), py(12.9f), stroke)
        c.drawLine(px(15.5f), py(11.1f), px(15.5f), py(13.2f), stroke)
    }

    private fun laser(c: Canvas, x: Float, y: Float, color: Int, s: Float) {
        val r = 18f * s
        fill.shader = RadialGradient(x, y, r, intArrayOf(TutorColors.alpha(color, 0x70), TutorColors.alpha(color, 0x22), TutorColors.alpha(color, 0)),
            floatArrayOf(0f, .45f, 1f), Shader.TileMode.CLAMP)
        c.drawCircle(x, y, r, fill)
        fill.shader = null
        fill.color = color
        c.drawCircle(x, y, 5.5f * s, fill)
        stroke.color = edgeFor(color); stroke.strokeWidth = 1.5f * s
        c.drawCircle(x, y, 5.5f * s, stroke)
    }

    private fun ring(c: Canvas, x: Float, y: Float, color: Int, s: Float) {
        stroke.color = TutorColors.alpha(edgeFor(color), 0xE6); stroke.strokeWidth = 5.5f * s
        c.drawCircle(x, y, 15f * s, stroke)
        stroke.color = color; stroke.strokeWidth = 3f * s
        c.drawCircle(x, y, 15f * s, stroke)
        fill.color = color
        c.drawCircle(x, y, 2.5f * s, fill)
    }

    class Preview(context: Context, var shape: PointerStyle.Shape, var color: Int, var scale: Float = 1f,
                  var hotX: Float = .5f, var hotY: Float = .5f) : View(context) {
        override fun onDraw(canvas: Canvas) {
            val dp = resources.displayMetrics.density
            val (x, y) = when (shape) {
                PointerStyle.Shape.ARROW -> width * .4f to height * .2f
                PointerStyle.Shape.FINGER -> width * .48f to height * .16f
                PointerStyle.Shape.STICK -> width * .3f to height * .28f
                else -> width / 2f to height / 2f
            }
            draw(canvas, shape, x, y, color, dp, scale, context = context, hotX = hotX, hotY = hotY)
        }
    }
}
