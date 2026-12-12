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

internal class StrokePath(val path: Path, val filled: Boolean, val strokeWidth: Float, val bounds: RectF,
                          val gradient: GradientRun? = null)

internal class GradientRun(val pieces: List<Path>, val widths: FloatArray, val colors: IntArray)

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
            val dot = if (stroke.gradient != 0 && kr.penlens.domain.InkGradients.stops(stroke.gradient).isNotEmpty())
                GradientRun(listOf(Path(path)), floatArrayOf(0f), intArrayOf(kr.penlens.domain.InkGradients.first(stroke.gradient))) else null
            return StrokePath(path, true, 0f, bounds, dot)
        }
        val uniform = highlighter || (stroke.brush == Brush.BALLPOINT && (0 until n).all { ps[it] == ps[0] })
        if (uniform && stroke.gradient == 0) {
            val w = if (highlighter) width else max(.3f, width * StrokeGeometry.factor(stroke.brush, ps[0]))
            val path = Path()
            path.moveTo(xs[0], ys[0])
            for (i in 1 until n - 1) path.quadTo(xs[i], ys[i], (xs[i] + xs[i + 1]) / 2, (ys[i] + ys[i + 1]) / 2)
            path.lineTo(xs[n - 1], ys[n - 1])
            path.computeBounds(bounds, false)
            bounds.inset(-w, -w)
            return StrokePath(path, false, w, bounds)
        }
        if (stroke.gradient != 0 && kr.penlens.domain.InkGradients.stops(stroke.gradient).isNotEmpty()) {
            val w = StrokeGeometry.widths(samples, width, stroke.brush)
            val path = outline(samples, w, bounds)
            return StrokePath(path, true, 0f, bounds, gradientRun(samples, w, stroke.gradient))
        }
        return StrokePath(outline(samples, StrokeGeometry.widths(samples, width, stroke.brush), bounds), true, 0f, bounds)
    }

    private fun gradientRun(s: StrokeSamples, w: FloatArray, id: Int): GradientRun {
        val xs = s.xs; val ys = s.ys; val n = s.n
        val pieces = ArrayList<Path>(n)
        val widths = FloatArray(n)
        val colors = IntArray(n)
        var distance = 0f
        for (i in 0 until n) {
            if (i > 0) distance += hypot(xs[i] - xs[i - 1], ys[i] - ys[i - 1]) / UNIT
            val path = Path()
            val fromX = if (i == 0) xs[0] else (xs[i - 1] + xs[i]) / 2
            val fromY = if (i == 0) ys[0] else (ys[i - 1] + ys[i]) / 2
            val toX = if (i == n - 1) xs[i] else (xs[i] + xs[i + 1]) / 2
            val toY = if (i == n - 1) ys[i] else (ys[i] + ys[i + 1]) / 2
            path.moveTo(fromX, fromY)
            if (i == 0 || i == n - 1) path.lineTo(toX, toY) else path.quadTo(xs[i], ys[i], toX, toY)
            pieces += path
            widths[i] = max(.3f, w[i])
            colors[i] = kr.penlens.domain.InkGradients.colorAt(id, distance)
        }
        return GradientRun(pieces, widths, colors)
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

    fun drawStroke(canvas: Canvas, paint: Paint, stroke: Stroke, shape: StrokePath, dark: Boolean = false, faint: Boolean = false) {
        val run = shape.gradient
        if (run == null) {
            paint(paint, stroke, shape, dark, faint)
            canvas.drawPath(shape.path, paint)
            return
        }
        paint(paint, stroke, shape, dark, faint)
        val alpha = paint.alpha
        val layer = if (alpha < 255) canvas.saveLayerAlpha(shape.bounds, alpha) else -1
        paint.reset()
        paint.isAntiAlias = true
        if (run.pieces.size == 1 && run.widths[0] == 0f) {
            paint.style = Paint.Style.FILL
            paint.color = NoteColors.shown(run.colors[0] or OPAQUE, dark)
            canvas.drawPath(run.pieces[0], paint)
        } else {
            paint.style = Paint.Style.STROKE
            paint.strokeCap = Paint.Cap.ROUND
            paint.strokeJoin = Paint.Join.ROUND
            for (i in run.pieces.indices) {
                paint.color = NoteColors.shown(run.colors[i] or OPAQUE, dark)
                paint.strokeWidth = run.widths[i]
                canvas.drawPath(run.pieces[i], paint)
            }
        }
        if (layer >= 0) canvas.restoreToCount(layer)
    }

    private const val OPAQUE = 0xFF000000.toInt()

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
            drawStroke(canvas, paint, stroke, shape, dark, InkReplay.ahead(replay, stroke.at))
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
