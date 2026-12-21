package kr.penlens.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.PathIterator
import android.graphics.RectF
import kr.penlens.domain.Brush
import kr.penlens.domain.Region
import kr.penlens.domain.Stroke
import kr.penlens.domain.Tool
import kr.penlens.domain.TypedBlock
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

internal object PdfInkOverlay {
    private val UNIT = StrokeRenderer.UNIT

    fun build(page: PdfIncremental.Geometry, strokes: List<Stroke>, pictures: List<Pair<Region, Bitmap>>,
              typed: List<TypedBlock>): PdfIncremental.Overlay? {
        if (strokes.isEmpty() && pictures.isEmpty() && typed.isEmpty()) return null
        val aspect = page.aspect.toFloat()
        val unitH = UNIT / aspect
        val out = StringBuilder(4096)
        val resources = ArrayList<PdfIncremental.Resource>()
        val states = HashMap<String, String>()
        out.append(PdfIncremental.displayMatrix(page, UNIT.toDouble())).append('\n')

        fun image(bitmap: Bitmap, at: Region) {
            if (bitmap.isRecycled || bitmap.width < 1 || bitmap.height < 1) return
            val name = "PLIm${resources.size}"
            resources += encode(bitmap, name)
            val x = at.left * UNIT; val w = (at.right - at.left) * UNIT
            val bottom = at.bottom * unitH; val h = (at.bottom - at.top) * unitH
            out.append("q ").num(w).append(" 0 0 ").num(-h).append(' ').num(x).append(' ').num(bottom).append(" cm /").append(name).append(" Do Q\n")
        }
        for ((at, bitmap) in pictures) image(bitmap, at)
        if (typed.isNotEmpty()) {
            val shown = if (page.rotate % 180 == 0) page.width else page.height
            val requestedWidth = (shown * 2.5).roundToInt().coerceIn(600, 2400)
            val w = minOf(requestedWidth, kotlin.math.sqrt(8_000_000.0 * aspect).toInt()).coerceAtLeast(1)
            val h = (w / aspect).roundToInt().coerceAtLeast(1)
            val layer = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            try {
                TypedBlockPainter().draw(Canvas(layer), RectF(0f, 0f, w.toFloat(), h.toFloat()), typed)
                image(layer, Region(0f, 0f, 1f, 1f))
            } finally { layer.recycle() }
        }

        val points = FloatArray(8)
        for (stroke in strokes) {
            val shape = StrokeRenderer.build(stroke, aspect)
            if (shape.path.isEmpty) continue
            val highlighter = stroke.tool == Tool.HIGHLIGHTER
            val color = if (stroke.brush == Brush.PENCIL && !highlighter)
                (stroke.color and 0x00FFFFFF) or (minOf(stroke.color ushr 24, 0xD8) shl 24) else stroke.color
            val alpha = ((color ushr 24) and 0xFF) / 255.0
            out.append("q ")
            if (alpha < .999 || highlighter) {
                val key = "${PdfIncremental.num(alpha)}:$highlighter"
                val gs = states.getOrPut(key) {
                    val n = "PLGs${states.size}"
                    val body = "<< /Type /ExtGState /ca ${PdfIncremental.num(alpha)} /CA ${PdfIncremental.num(alpha)}" +
                        (if (highlighter) " /BM /Multiply" else "") + " >>"
                    resources += PdfIncremental.Resource("ExtGState", n, body.toByteArray(Charsets.ISO_8859_1))
                    n
                }
                out.append('/').append(gs).append(" gs ")
            }
            val run = shape.gradient
            if (run != null) {
                out.append("1 J 1 j\n")
                for (i in run.pieces.indices) {
                    val c = run.colors[i]
                    val pr = ((c shr 16) and 0xFF) / 255.0; val pg = ((c shr 8) and 0xFF) / 255.0; val pb = (c and 0xFF) / 255.0
                    if (run.widths[i] == 0f) {
                        out.num(pr).append(' ').num(pg).append(' ').num(pb).append(" rg\n")
                        path(out, run.pieces[i], points); out.append("f\n")
                    } else {
                        out.num(pr).append(' ').num(pg).append(' ').num(pb).append(" RG\n")
                        out.num(run.widths[i]).append(" w\n")
                        path(out, run.pieces[i], points); out.append("S\n")
                    }
                }
                out.append("Q\n")
                continue
            }
            val r = ((color shr 16) and 0xFF) / 255.0; val g = ((color shr 8) and 0xFF) / 255.0; val b = (color and 0xFF) / 255.0
            out.num(r).append(' ').num(g).append(' ').num(b).append(if (shape.filled) " rg\n" else " RG\n")
            if (!shape.filled) {
                out.num(shape.strokeWidth).append(" w ").append(if (highlighter) 2 else 1).append(" J 1 j\n")
            }
            path(out, shape.path, points)
            out.append(if (shape.filled) "f" else "S").append(" Q\n")
        }
        return PdfIncremental.Overlay(out.toString().toByteArray(Charsets.ISO_8859_1), resources)
    }

    private fun path(out: StringBuilder, path: Path, p: FloatArray) {
        if (android.os.Build.VERSION.SDK_INT >= 34) iterated(out, path, p) else approximated(out, path)
    }

    private fun approximated(out: StringBuilder, path: Path) {
        val a = path.approximate(.05f)
        var startX = 0f; var startY = 0f; var lastX = 0f; var lastY = 0f; var open = false
        var i = 0
        while (i + 2 < a.size) {
            val x = a[i + 1]; val y = a[i + 2]
            if (i == 0 || a[i] == a[i - 3]) {
                if (open && lastX == startX && lastY == startY) out.append("h\n")
                out.num(x).append(' ').num(y).append(" m\n")
                startX = x; startY = y; open = true
            } else out.num(x).append(' ').num(y).append(" l\n")
            lastX = x; lastY = y
            i += 3
        }
        if (open && lastX == startX && lastY == startY) out.append("h\n")
    }

    @android.annotation.TargetApi(34)
    private fun iterated(out: StringBuilder, path: Path, p: FloatArray) {
        val it = path.pathIterator
        while (it.hasNext()) {
            if (it.peek() == PathIterator.VERB_CONIC) {
                val seg = it.next()
                seg.points.copyInto(p, 0, 0, 6)
                val w = seg.conicWeight
                cubic(out, p, 4f / 3f * w / (1f + w))
                continue
            }
            when (it.next(p, 0)) {
                PathIterator.VERB_MOVE -> out.num(p[0]).append(' ').num(p[1]).append(" m\n")
                PathIterator.VERB_LINE -> out.num(p[2]).append(' ').num(p[3]).append(" l\n")
                PathIterator.VERB_QUAD -> cubic(out, p, 2f / 3f)
                PathIterator.VERB_CUBIC -> out.num(p[2]).append(' ').num(p[3]).append(' ').num(p[4]).append(' ').num(p[5])
                    .append(' ').num(p[6]).append(' ').num(p[7]).append(" c\n")
                PathIterator.VERB_CLOSE -> out.append("h\n")
                PathIterator.VERB_DONE -> return
            }
        }
    }

    private fun cubic(out: StringBuilder, p: FloatArray, k: Float) {
        val x0 = p[0]; val y0 = p[1]; val x1 = p[2]; val y1 = p[3]; val x2 = p[4]; val y2 = p[5]
        out.num(x0 + k * (x1 - x0)).append(' ').num(y0 + k * (y1 - y0)).append(' ')
            .num(x2 + k * (x1 - x2)).append(' ').num(y2 + k * (y1 - y2)).append(' ')
            .num(x2).append(' ').num(y2).append(" c\n")
    }

    private fun encode(bitmap: Bitmap, name: String): PdfIncremental.Resource {
        val w = bitmap.width; val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val transparent = bitmap.hasAlpha() && pixels.any { (it ushr 24) != 0xFF }
        if (!transparent) {
            val jpeg = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, jpeg)
            val data = jpeg.toByteArray()
            val head = "<< /Type /XObject /Subtype /Image /Width $w /Height $h /ColorSpace /DeviceRGB /BitsPerComponent 8 " +
                "/Filter /DCTDecode /Length ${data.size} >>\nstream\n"
            return PdfIncremental.Resource("XObject", name, head.toByteArray(Charsets.ISO_8859_1) + data + "\nendstream".toByteArray(Charsets.ISO_8859_1))
        }
        val rgb = ByteArray(w * h * 3); val alpha = ByteArray(w * h)
        for (i in pixels.indices) {
            val c = pixels[i]
            val a = (c ushr 24) and 0xFF
            rgb[i * 3] = ((c shr 16) and 0xFF).toByte(); rgb[i * 3 + 1] = ((c shr 8) and 0xFF).toByte(); rgb[i * 3 + 2] = (c and 0xFF).toByte()
            alpha[i] = a.toByte()
        }
        val z = PdfIncremental.deflate(rgb)
        val zm = PdfIncremental.deflate(alpha)
        val mask = ("<< /Type /XObject /Subtype /Image /Width $w /Height $h /ColorSpace /DeviceGray /BitsPerComponent 8 " +
            "/Filter /FlateDecode /Length ${zm.size} >>\nstream\n").toByteArray(Charsets.ISO_8859_1) + zm + "\nendstream".toByteArray(Charsets.ISO_8859_1)
        val head = "<< /Type /XObject /Subtype /Image /Width $w /Height $h /ColorSpace /DeviceRGB /BitsPerComponent 8 " +
            "/SMask ${PdfIncremental.MASK_REF} /Filter /FlateDecode /Length ${z.size} >>\nstream\n"
        return PdfIncremental.Resource("XObject", name, head.toByteArray(Charsets.ISO_8859_1) + z + "\nendstream".toByteArray(Charsets.ISO_8859_1), mask)
    }

    private fun StringBuilder.num(v: Float): StringBuilder {
        if (!v.isFinite()) return append('0')
        var n = (v * 100f).roundToInt()
        if (n == 0) return append('0')
        if (n < 0) { append('-'); n = -n }
        append(n / 100)
        val f = n % 100
        if (f != 0) { append('.'); if (f < 10) append('0'); append(if (f % 10 == 0) f / 10 else f) }
        return this
    }

    private fun StringBuilder.num(v: Double): StringBuilder = append(PdfIncremental.num(v))
}
