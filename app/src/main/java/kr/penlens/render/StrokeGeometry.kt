package kr.penlens.render

import kr.penlens.domain.Brush
import kr.penlens.domain.Point
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

internal class StrokeSamples(val xs: FloatArray, val ys: FloatArray, val ps: FloatArray, val n: Int)

internal object StrokeGeometry {
    const val UNIT = 1000f

    private const val NIB_X = .7071f
    private const val NIB_Y = -.7071f
    private const val FOUNTAIN_X = .9781f
    private const val FOUNTAIN_Y = -.2079f
    private const val NIB_THIN = .42f
    private const val NIB_SWING = .9f

    fun samples(points: List<Point>, aspect: Float): StrokeSamples {
        val sy = UNIT / aspect
        val n0 = points.size
        val xs = FloatArray(n0); val ys = FloatArray(n0); val ps = FloatArray(n0)
        var n = 0
        val minStep = .04f
        for (p in points) {
            val x = p.x * UNIT; val y = p.y * sy
            if (n > 0 && abs(x - xs[n - 1]) < minStep && abs(y - ys[n - 1]) < minStep) {
                ps[n - 1] = max(ps[n - 1], p.pressure); continue
            }
            xs[n] = x; ys[n] = y; ps[n] = p.pressure; n++
        }
        smooth(xs, ys, n)
        return StrokeSamples(xs, ys, ps, n)
    }

    private fun smooth(xs: FloatArray, ys: FloatArray, n: Int) {
        if (n < 4) return
        var px = xs[0]; var py = ys[0]
        for (i in 1 until n - 1) {
            val cx = xs[i]; val cy = ys[i]
            xs[i] = (px + 2 * cx + xs[i + 1]) / 4
            ys[i] = (py + 2 * cy + ys[i + 1]) / 4
            px = cx; py = cy
        }
    }

    fun factor(brush: Brush, pressure: Float): Float = when (brush) {
        Brush.BALLPOINT -> pressure
        Brush.FOUNTAIN -> .28f + 1.05f * pressure.toDouble().pow(.85).toFloat()
        Brush.PENCIL -> .55f + .5f * pressure
        Brush.BRUSH -> .1f + 1.75f * pressure.toDouble().pow(1.25).toFloat()
        Brush.CALLIGRAPHY -> .55f + .45f * pressure
    }

    fun widths(s: StrokeSamples, width: Float, brush: Brush): FloatArray {
        val xs = s.xs; val ys = s.ys; val ps = s.ps; val n = s.n
        val w = FloatArray(n)
        for (i in 0 until n) {
            var f = factor(brush, ps[i])
            if (brush == Brush.FOUNTAIN) {
                val a = max(0, i - 1); val b = min(n - 1, i + 1)
                val dx = xs[b] - xs[a]; val dy = ys[b] - ys[a]
                val len = hypot(dx, dy)
                f *= (1.12f - .16f * len / ((b - a) * width)).coerceIn(.7f, 1.12f)
                if (len > 1e-4f) f *= NIB_THIN + NIB_SWING * abs((dx * FOUNTAIN_Y - dy * FOUNTAIN_X) / len)
            }
            if (brush == Brush.BRUSH) {
                val edge = min(i, n - 1 - i).toFloat()
                val taper = 6f
                if (edge < taper) f *= .35f + .65f * (edge / taper)
            }
            if (brush == Brush.CALLIGRAPHY) {
                val a = max(0, i - 1); val b = min(n - 1, i + 1)
                val dx = xs[b] - xs[a]; val dy = ys[b] - ys[a]
                val len = hypot(dx, dy)
                if (len > 1e-4f) f *= (.18f + 1.5f * abs((dx * NIB_Y - dy * NIB_X) / len)).coerceAtMost(1.7f)
            }
            w[i] = max(.25f, width * f)
        }
        for (i in 1 until n - 1) w[i] = (w[i - 1] + 2 * w[i] + w[i + 1]) / 4
        return w
    }
}
