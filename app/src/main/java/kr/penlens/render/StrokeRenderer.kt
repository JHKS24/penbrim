package kr.penlens.render

import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import kr.penlens.domain.Brush
import kr.penlens.domain.Stroke
import kr.penlens.domain.Tool
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

internal class StrokePath(val path: Path, val filled: Boolean, val strokeWidth: Float, val bounds: RectF)

internal object StrokeRenderer {
    const val UNIT = StrokeGeometry.UNIT

    fun build(stroke: Stroke, aspect: Float): StrokePath {
        val samples = StrokeGeometry.samples(stroke.points, aspect)
        val xs = samples.xs; val ys = samples.ys; val ps = samples.ps; val n = samples.n
        val width = (if (stroke.width.isFinite()) stroke.width else .0025f).coerceIn(.0001f, .11f) * UNIT
        val bounds = RectF()
        if (n == 0) return StrokePath(Path(), true, 0f, bounds)
        val highlighter = stroke.tool == Tool.HIGHLIGHTER
        if (n == 1) {
            val r = if (highlighter) width / 2 else max(.3f, width * StrokeGeometry.factor(stroke.brush, ps[0]) / 2)
            val path = Path().apply { addCircle(xs[0], ys[0], r, Path.Direction.CW) }
            bounds.set(xs[0] - r, ys[0] - r, xs[0] + r, ys[0] + r)
            return StrokePath(path, true, 0f, bounds)
        }
        val uniform = highlighter || (stroke.brush == Brush.BALLPOINT && (0 until n).all { ps[it] == ps[0] })
        if (uniform) {
            val w = if (highlighter) width else max(.3f, width * StrokeGeometry.factor(stroke.brush, ps[0]))
            val path = Path()
            path.moveTo(xs[0], ys[0])
            for (i in 1 until n - 1) path.quadTo(xs[i], ys[i], (xs[i] + xs[i + 1]) / 2, (ys[i] + ys[i + 1]) / 2)
            path.lineTo(xs[n - 1], ys[n - 1])
            path.computeBounds(bounds, false)
            bounds.inset(-w, -w)
            return StrokePath(path, false, w, bounds)
        }
        return StrokePath(outline(samples, StrokeGeometry.widths(samples, width, stroke.brush), bounds), true, 0f, bounds)
    }

    private fun outline(samples: StrokeSamples, w: FloatArray, bounds: RectF): Path {
        val xs = samples.xs; val ys = samples.ys; val n = samples.n
        val lx = FloatArray(n); val ly = FloatArray(n); val rx = FloatArray(n); val ry = FloatArray(n)
        val path = Path()
        path.fillType = Path.FillType.WINDING
        var prevTx = 0f; var prevTy = 0f
        for (i in 0 until n) {
            val a = max(0, i - 1); val b = min(n - 1, i + 1)
            var tx = xs[b] - xs[a]; var ty = ys[b] - ys[a]
            val len = hypot(tx, ty)
            if (len < 1e-4f) { tx = prevTx; ty = prevTy } else { tx /= len; ty /= len }
            val h = w[i] / 2
            lx[i] = xs[i] - ty * h; ly[i] = ys[i] + tx * h
            rx[i] = xs[i] + ty * h; ry[i] = ys[i] - tx * h
            if (i > 0 && (tx * prevTx + ty * prevTy) < .5f) path.addCircle(xs[i], ys[i], h, Path.Direction.CCW)
            prevTx = tx; prevTy = ty
        }
        path.moveTo(lx[0], ly[0])
        for (i in 1 until n - 1) path.quadTo(lx[i], ly[i], (lx[i] + lx[i + 1]) / 2, (ly[i] + ly[i + 1]) / 2)
        path.lineTo(lx[n - 1], ly[n - 1])
        path.lineTo(rx[n - 1], ry[n - 1])
        for (i in n - 2 downTo 1) path.quadTo(rx[i], ry[i], (rx[i] + rx[i - 1]) / 2, (ry[i] + ry[i - 1]) / 2)
        path.lineTo(rx[0], ry[0])
        path.close()
        path.addCircle(xs[0], ys[0], w[0] / 2, Path.Direction.CCW)
        path.addCircle(xs[n - 1], ys[n - 1], w[n - 1] / 2, Path.Direction.CCW)
        path.computeBounds(bounds, false)
        return path
    }

    fun paint(paint: Paint, stroke: Stroke, shape: StrokePath, dark: Boolean = false, faint: Boolean = false) {
        paint.reset()
        paint.isAntiAlias = true
        val color = NoteColors.shown(stroke.color, dark)
        paint.color = if (stroke.brush == Brush.PENCIL && stroke.tool != Tool.HIGHLIGHTER)
            (color and 0x00FFFFFF) or (minOf(color ushr 24, 0xD8) shl 24) else color
        if (faint) paint.alpha = (paint.alpha * InkReplay.FAINT + .5f).toInt()
        if (stroke.tool == Tool.HIGHLIGHTER) paint.blendMode = if (dark) BlendMode.SCREEN else BlendMode.MULTIPLY
        if (shape.filled) paint.style = Paint.Style.FILL
        else {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = shape.strokeWidth
            paint.strokeCap = if (stroke.tool == Tool.HIGHLIGHTER) Paint.Cap.SQUARE else Paint.Cap.ROUND
            paint.strokeJoin = Paint.Join.ROUND
        }
    }

    fun draw(canvas: Canvas, rect: RectF, aspect: Float, strokes: List<Stroke>, cache: MutableMap<Stroke, StrokePath>?,
             paint: Paint, visible: RectF? = null, dark: Boolean = false, replay: InkReplay? = null) {
        if (strokes.isEmpty() || rect.isEmpty) return
        val save = canvas.save()
        canvas.translate(rect.left, rect.top)
        val scale = rect.width() / UNIT
        canvas.scale(scale, scale)
        for (stroke in strokes) {
            val shape = cache?.getOrPut(stroke) { build(stroke, aspect) } ?: build(stroke, aspect)
            if (visible != null && !RectF.intersects(visible, shape.bounds)) continue
            paint(paint, stroke, shape, dark, InkReplay.ahead(replay, stroke.at))
            canvas.drawPath(shape.path, paint)
        }
        canvas.restoreToCount(save)
        paint.reset()
        paint.isAntiAlias = true
    }

    fun widthFor(tool: Tool, thickness: Float): Float {
        if (tool != Tool.HIGHLIGHTER) return .0025f * thickness / .6f
        val r = (thickness / .6f).coerceAtLeast(.3f)
        return .018f * (if (r <= 3f) r else 3f + (r - 3f) * .5f)
    }

    fun colorFor(tool: Tool, color: Int, opacity: Float = if (tool == Tool.HIGHLIGHTER) .4f else 1f): Int {
        val alpha = (opacity.coerceIn(.08f, 1f) * 255 + .5f).toInt()
        return (color and 0x00FFFFFF) or (alpha shl 24)
    }
}
