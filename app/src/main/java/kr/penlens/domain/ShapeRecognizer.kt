package kr.penlens.domain

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

object ShapeRecognizer {
    enum class Kind {
        LINE, ARROW, TRIANGLE, RECTANGLE, SQUARE, RHOMBUS, PARALLELOGRAM, TRAPEZOID, QUAD,
        PENTAGON, HEXAGON, POLYGON, STAR, CIRCLE, ELLIPSE
    }
    data class Shape(val kind: Kind, val points: List<Point>)

    fun recognize(points: List<Point>, aspect: Float): Shape? {
        if (points.size < 4 || !aspect.isFinite() || aspect <= 0f) return null
        val raw = points.map { V(it.x.toDouble(), it.y.toDouble() / aspect) }
        val pressure = (points.sumOf { it.pressure.toDouble() } / points.size).toFloat()
        val length = pathLength(raw)
        if (length < .015) return null
        val diag = hypot(raw.maxOf { it.x } - raw.minOf { it.x }, raw.maxOf { it.y } - raw.minOf { it.y }).coerceAtLeast(1e-5)
        fun out(kind: Kind, outline: List<V>) =
            Shape(kind, outline.map { Point(it.x.toFloat(), (it.y * aspect).toFloat(), pressure) })

        val path = resample(raw, SAMPLES)
        (arrow(path) ?: arrow(path.reversed()))?.let { return out(Kind.ARROW, it) }
        if ((raw.last() - raw.first()).len / length > .9) return out(Kind.LINE, straight(raw.first(), raw.last()))
        val loop = closedLoop(path, diag) ?: return null
        return closed(loop, diag)?.let { (kind, outline) -> out(kind, outline) }
    }

    private fun straight(a: V, b: V): List<V> {
        val d = b - a
        val angle = snap(d.angle, PI / 2, LEVEL)
        val end = a + dir(angle) * d.len
        return dense(listOf(a, end), closed = false)
    }

    private fun arrow(path: List<V>): List<V>? {
        val n = path.size
        val turn = DoubleArray(n) { i ->
            if (i < W || i >= n - W) 0.0 else signedTurn(path[i - W], path[i], path[i + W])
        }
        var tip = (W until n - W).firstOrNull { abs(turn[it]) > rad(95.0) } ?: return null
        while (tip + 1 < n - W && abs(turn[tip + 1]) > abs(turn[tip])) tip++
        val start = path.first(); val end = path[tip]
        val shaft = end - start
        val shaftLength = shaft.len
        val shaftPath = pathLength(path.subList(0, tip + 1))
        val total = pathLength(path)
        if (shaftLength < .02 || shaftLength / shaftPath < .95 || shaftPath < .45 * total) return null
        val u = shaft.unit(); val normal = u.perp()
        var left = 0.0; var right = 0.0; var reach = 0.0
        for (p in path.subList(tip, n)) {
            val d = p - end
            if (d.dot(u) > .08 * shaftLength || d.len > .6 * shaftLength) return null
            val across = d.dot(normal)
            left = max(left, across); right = min(right, across); reach = max(reach, d.len)
        }
        if (max(left, -right) < .04 * shaftLength || min(left, -right) < .02 * shaftLength) return null
        val angle = snap(shaft.angle, PI / 2, LEVEL)
        val tipAt = start + dir(angle) * shaftLength
        val barb = reach.coerceIn(.06 * shaftLength, .4 * shaftLength)
        val one = tipAt + dir(angle + PI - HEAD) * barb
        val other = tipAt + dir(angle + PI + HEAD) * barb
        return dense(listOf(start, tipAt), false) + dense(listOf(tipAt, one, tipAt, other), false).drop(1)
    }

    private fun closedLoop(path: List<V>, diag: Double): List<V>? {
        val n = path.size
        val reach = (n * .16).toInt()
        var best = Double.MAX_VALUE; var head = 0; var tail = n - 1
        for (h in 0 until reach) for (t in n - reach until n) {
            val d = (path[h] - path[t]).len
            if (d < best) { best = d; head = h; tail = t }
        }
        if (best > .18 * diag) return null
        val part = path.subList(head, tail + 1)
        if (pathLength(part) < .6 * pathLength(path)) return null
        return resample(part + part.first(), LOOP + 1).dropLast(1)
    }

    private fun closed(loop: List<V>, diag: Double): Pair<Kind, List<V>>? {
        val oval = fitOval(loop, diag)
        val polygon = polygon(loop, diag)
        if (polygon != null) {
            val k = polygon.vertices.size
            val turns = polygon.vertices.indices.map { turnAt(polygon.vertices, it) }
            if (k == 5 && turns.all { abs(it) > rad(110.0) && it * turns[0] > 0 } && polygon.error < .05)
                return Kind.STAR to dense(regular(polygon.vertices, 5, step = 2), true)
            if (k == 10 && turns.indices.all { turns[it] * turns[(it + 1) % 10] < 0 } && polygon.error < .05)
                return Kind.STAR to dense(outlineStar(polygon.vertices, turns), true)
            val better = oval == null || polygon.error < oval.error * (if (k <= 6) .75 else .5)
            if (k in 3..8 && polygon.error < .035 && better) {
                return when (k) {
                    3 -> Kind.TRIANGLE to dense(triangle(polygon.vertices), true)
                    4 -> quad(polygon.vertices).let { (kind, v) -> kind to dense(v, true) }
                    else -> {
                        val v = if (nearlyRegular(polygon.vertices)) regular(polygon.vertices, k) else level(polygon.vertices)
                        (if (k == 5) Kind.PENTAGON else if (k == 6) Kind.HEXAGON else Kind.POLYGON) to dense(v, true)
                    }
                }
            }
        }
        if (oval == null || oval.error > .055) return null
        return (if (oval.circle) Kind.CIRCLE else Kind.ELLIPSE) to oval.outline
    }

    private class Fit(val vertices: List<V>, val error: Double)

    private fun polygon(loop: List<V>, diag: Double): Fit? {
        var corners = corners(loop)
        if (corners.size !in 3..12) return null
        var fit = fitPolygon(loop, corners, diag) ?: return null
        while (corners.size > 3) {
            val v = fit.vertices
            val k = v.size
            val weak = v.indices.minBy { abs(turnAt(v, it)) }
            val short = v.indices.firstOrNull { (v[(it + 1) % k] - v[it]).len < .07 * diag }
            val drop = when {
                abs(turnAt(v, weak)) < rad(22.0) -> weak
                short != null -> if (abs(turnAt(v, short)) < abs(turnAt(v, (short + 1) % k))) short else (short + 1) % k
                else -> break
            }
            corners = corners.filterIndexed { i, _ -> i != drop }
            fit = fitPolygon(loop, corners, diag) ?: return null
        }
        return fit
    }

    private fun corners(loop: List<V>): List<Int> {
        val n = loop.size
        val turn = DoubleArray(n) { signedTurn(loop[(it - W + n) % n], loop[it], loop[(it + W) % n]) }
        val threshold = rad(32.0)
        val calm = (0 until n).firstOrNull { abs(turn[it]) < threshold } ?: return emptyList()
        val found = ArrayList<Int>()
        var i = 0
        while (i < n) {
            val k = (calm + i) % n
            if (abs(turn[k]) < threshold) { i++; continue }
            var sharpest = k
            var j = i
            while (j < n) {
                val kk = (calm + j) % n
                if (abs(turn[kk]) < threshold || turn[kk] * turn[k] < 0) break
                if (abs(turn[kk]) > abs(turn[sharpest])) sharpest = kk
                j++
            }
            found += sharpest
            i = j
        }
        return found.sorted()
    }

    private fun fitPolygon(loop: List<V>, corners: List<Int>, diag: Double): Fit? {
        val n = loop.size; val k = corners.size
        val lines = ArrayList<Pair<V, V>>(k)
        for (s in 0 until k) {
            val a = corners[s]; val span = (corners[(s + 1) % k] - a + n) % n
            if (span < 3) return null
            val trim = (span * .2).toInt().coerceAtLeast(1)
            lines += fitLine((trim..span - trim).map { loop[(a + it) % n] })
        }
        val vertices = (0 until k).map { s ->
            val sample = loop[corners[s]]
            val (p1, d1) = lines[(s - 1 + k) % k]; val (p2, d2) = lines[s]
            meet(p1, d1, p2, d2)?.takeIf { (it - sample).len < .2 * diag } ?: sample
        }
        val error = loop.sumOf { distance(it, vertices, closed = true) } / n / diag
        return Fit(vertices, error)
    }

    private fun triangle(v: List<V>): List<V> {
        val angles = v.indices.map { interior(v, it) }
        if (angles.all { abs(it - 60) < 9 }) return regular(v, 3)
        val r = angles.indices.minBy { abs(angles[it] - 90) }
        if (abs(angles[r] - 90) < 9) {
            val p = v[r]; val a = v[(r + 1) % 3] - p; val b = v[(r + 2) % 3] - p
            var la = a.len; var lb = b.len
            if (abs(la - lb) / max(la, lb) < .1) { la = (la + lb) / 2; lb = la }
            val spread = wrap(b.angle - a.angle)
            val sign = if (spread >= 0) 1.0 else -1.0
            val first = snap(a.angle + spread / 2 - sign * PI / 4, PI / 2, rad(10.0))
            val out = MutableList(3) { p }
            out[(r + 1) % 3] = p + dir(first) * la
            out[(r + 2) % 3] = p + dir(first + sign * PI / 2) * lb
            return out
        }
        for (i in 0..2) {
            val one = (v[(i + 1) % 3] - v[i]).len; val two = (v[(i + 2) % 3] - v[i]).len
            if (abs(one - two) / max(one, two) < .09) {
                val b1 = v[(i + 1) % 3]; val b2 = v[(i + 2) % 3]
                val middle = (b1 + b2) * .5
                val base = (b2 - b1).unit()
                val height = (v[i] - middle).dot(base.perp())
                val half = (b2 - b1).len / 2
                val u = dir(snap(base.angle, PI / 2, rad(10.0)))
                val out = MutableList(3) { middle }
                out[i] = middle + u.perp() * height
                out[(i + 1) % 3] = middle - u * half
                out[(i + 2) % 3] = middle + u * half
                return out
            }
        }
        return level(v)
    }

    private fun quad(v: List<V>): Pair<Kind, List<V>> {
        val angles = v.indices.map { interior(v, it) }
        val sides = (0..3).map { v[(it + 1) % 4] - v[it] }
        val center = centroid(v)
        val sign = if (area(v) >= 0) 1.0 else -1.0
        fun parallel(a: V, b: V) = abs(a.unit().cross(b.unit())) < sin(rad(13.0))
        if (angles.all { abs(it - 90) < 13 }) {
            val along = snap(circularMean(sides.indices.map { sides[it].angle - sign * it * PI / 2 }), PI / 2, rad(10.0))
            var width = (sides[0].len + sides[2].len) / 2
            var height = (sides[1].len + sides[3].len) / 2
            val square = abs(width - height) / max(width, height) < .1
            if (square) { width = (width + height) / 2; height = width }
            val u = dir(along); val w = dir(along + sign * PI / 2)
            val first = center - u * (width / 2) - w * (height / 2)
            return (if (square) Kind.SQUARE else Kind.RECTANGLE) to
                listOf(first, first + u * width, first + u * width + w * height, first + w * height)
        }
        val d1 = v[2] - v[0]; val d2 = v[3] - v[1]
        val halved = ((v[0] + v[2]) * .5 - (v[1] + v[3]) * .5).len < .12 * (d1.len + d2.len) / 2
        if (halved) {
            val spread = wrap(d2.angle - d1.angle)
            val turn = if (spread >= 0) 1.0 else -1.0
            val mean = sides.sumOf { it.len } / 4
            if (abs(abs(spread) - PI / 2) < rad(15.0) && sides.all { abs(it.len - mean) / mean < .2 }) {
                val a = snap(d1.angle + (spread - turn * PI / 2) / 2, PI / 2, rad(10.0))
                val mid = ((v[0] + v[2]) * .5 + (v[1] + v[3]) * .5) * .5
                val h1 = d1.len / 2; val h2 = d2.len / 2
                return Kind.RHOMBUS to listOf(mid - dir(a) * h1, mid - dir(a + turn * PI / 2) * h2,
                    mid + dir(a) * h1, mid + dir(a + turn * PI / 2) * h2)
            }
            var a = (sides[0] - sides[2]) * .5; var b = (sides[1] - sides[3]) * .5
            val tilt = snap(a.angle, PI / 2, rad(8.0)) - a.angle
            a = a.rotate(tilt); b = b.rotate(tilt)
            val first = center - a * .5 - b * .5
            return Kind.PARALLELOGRAM to listOf(first, first + a, first + a + b, first + b)
        }
        val pair = when {
            parallel(sides[0], sides[2]) -> 0
            parallel(sides[1], sides[3]) -> 1
            else -> return Kind.QUAD to level(v)
        }
        val p = (0..3).map { v[(it + pair) % 4] }
        val s0 = p[1] - p[0]; val s2 = p[3] - p[2]
        val direction = snap(circularMean(listOf(s0.angle, s2.angle + PI)), PI / 2, rad(10.0))
        val u = dir(direction)
        val m0 = (p[0] + p[1]) * .5
        var m2 = (p[2] + p[3]) * .5
        val legs = (p[2] - p[1]).len to (p[0] - p[3]).len
        if (abs(legs.first - legs.second) / max(legs.first, legs.second) < .12) m2 += u * (m0 - m2).dot(u)
        val out = listOf(m0 - u * (s0.len / 2), m0 + u * (s0.len / 2), m2 + u * (s2.len / 2), m2 - u * (s2.len / 2))
        return Kind.TRAPEZOID to (0..3).map { out[(it - pair + 4) % 4] }
    }

    private fun nearlyRegular(v: List<V>): Boolean {
        val k = v.size
        val sides = v.indices.map { (v[(it + 1) % k] - v[it]).len }
        val mean = sides.average()
        val spread = sqrt(sides.sumOf { (it - mean) * (it - mean) } / k) / mean
        val inner = 180.0 * (k - 2) / k
        return spread < .2 && v.indices.all { abs(interior(v, it) - inner) < 20 }
    }

    private fun regular(v: List<V>, k: Int, step: Int = 1): List<V> {
        val center = centroid(v)
        val radius = v.sumOf { (it - center).len } / v.size
        val way = if (v.indices.sumOf { wrap((v[(it + 1) % v.size] - center).angle - (v[it] - center).angle) } >= 0) 1.0 else -1.0
        val stepAngle = way * 2 * PI * step / k
        var phase = circularMean(v.indices.map { (v[it] - center).angle - it * stepAngle })
        phase = upright(phase, k)
        return v.indices.map { center + dir(phase + it * stepAngle) * radius }
    }

    private fun outlineStar(v: List<V>, turns: List<Double>): List<V> {
        val center = centroid(v)
        val tipSign = if (turns.sum() >= 0) 1.0 else -1.0
        val tips = v.indices.filter { turns[it] * tipSign > 0 }
        val inner = v.indices.filter { turns[it] * tipSign < 0 }
        if (tips.size != 5 || inner.size != 5) return v
        val outer = tips.sumOf { (v[it] - center).len } / 5
        var depth = inner.sumOf { (v[it] - center).len } / 5 / outer
        if (depth in .28..0.5) depth = .381966
        val way = if (area(v) >= 0) 1.0 else -1.0
        val stepAngle = way * PI / 5
        var phase = circularMean(tips.map { (v[it] - center).angle - it * stepAngle })
        phase = upright(phase + tips[0] * stepAngle, 5) - tips[0] * stepAngle
        return v.indices.map { i -> center + dir(phase + i * stepAngle) * (if (i in tips) outer else outer * depth) }
    }

    private fun upright(phase: Double, k: Int): Double {
        val period = 2 * PI / k
        val candidates = listOf(-PI / 2, PI / 2 + PI / k)
        var best = phase; var gap = rad(10.0)
        for (c in candidates) {
            val d = wrapTo(phase - c, period)
            if (abs(d) < gap) { gap = abs(d); best = phase - d }
        }
        return best
    }

    private fun level(v: List<V>): List<V> {
        var best: Double? = null
        for (i in v.indices) {
            val a = (v[(i + 1) % v.size] - v[i]).angle
            val d = snap(a, PI / 2, rad(7.0)) - a
            if (d != 0.0 && (best == null || abs(d) < abs(best))) best = d
        }
        val turn = best ?: return v
        val center = centroid(v)
        return v.map { center + (it - center).rotate(turn) }
    }

    private class Oval(val outline: List<V>, val circle: Boolean, val error: Double)

    private fun fitOval(loop: List<V>, diag: Double): Oval? {
        val mean = centroid(loop)
        val (_, axis) = fitLine(loop)
        val angle = snap(axis.angle, PI / 2, rad(12.0))
        val u = dir(angle); val w = u.perp()
        val along = loop.map { (it - mean).dot(u) }; val across = loop.map { (it - mean).dot(w) }
        val x0 = along.minOf { it }; val x1 = along.maxOf { it }; val y0 = across.minOf { it }; val y1 = across.maxOf { it }
        var rx = (x1 - x0) / 2; var ry = (y1 - y0) / 2
        if (rx < 1e-4 || ry < 1e-4) return null
        val center = mean + u * ((x1 + x0) / 2) + w * ((y1 + y0) / 2)
        val circle = abs(rx - ry) / max(rx, ry) < .14
        if (circle) { rx = (rx + ry) / 2; ry = rx }
        val ring = (0..OVAL_STEPS).map { i ->
            val t = 2 * PI * i / OVAL_STEPS - PI / 2
            center + u * (rx * cos(t)) + w * (ry * sin(t))
        }
        val error = loop.sumOf { distance(it, ring, closed = false) } / loop.size / diag
        return Oval(ring, circle, error)
    }

    private class V(val x: Double, val y: Double) {
        operator fun plus(o: V) = V(x + o.x, y + o.y)
        operator fun minus(o: V) = V(x - o.x, y - o.y)
        operator fun times(k: Double) = V(x * k, y * k)
        fun dot(o: V) = x * o.x + y * o.y
        fun cross(o: V) = x * o.y - y * o.x
        val len get() = hypot(x, y)
        val angle get() = atan2(y, x)
        fun unit() = len.let { if (it < 1e-12) V(1.0, 0.0) else V(x / it, y / it) }
        fun perp() = V(-y, x)
        fun rotate(a: Double) = V(x * cos(a) - y * sin(a), x * sin(a) + y * cos(a))
    }

    private const val SAMPLES = 128
    private const val LOOP = 128
    private const val W = 4
    private const val OVAL_STEPS = 96
    private val LEVEL = rad(4.0)
    private val HEAD = rad(28.0)

    private fun rad(degrees: Double) = degrees * PI / 180
    private fun dir(a: Double) = V(cos(a), sin(a))
    private fun wrap(a: Double) = wrapTo(a, 2 * PI)
    private fun wrapTo(a: Double, period: Double): Double {
        var r = a % period
        if (r > period / 2) r -= period
        if (r <= -period / 2) r += period
        return r
    }
    private fun snap(a: Double, step: Double, tolerance: Double): Double {
        val nearest = (a / step).roundToInt() * step
        return if (abs(a - nearest) < tolerance) nearest else a
    }
    private fun circularMean(angles: List<Double>): Double = atan2(angles.sumOf { sin(it) }, angles.sumOf { cos(it) })
    private fun signedTurn(a: V, b: V, c: V): Double { val p = b - a; val q = c - b; return atan2(p.cross(q), p.dot(q)) }
    private fun turnAt(v: List<V>, i: Int) = signedTurn(v[(i - 1 + v.size) % v.size], v[i], v[(i + 1) % v.size])
    private fun interior(v: List<V>, i: Int) = 180 - Math.toDegrees(abs(turnAt(v, i)))
    private fun centroid(v: List<V>) = V(v.sumOf { it.x } / v.size, v.sumOf { it.y } / v.size)
    private fun area(v: List<V>) = v.indices.sumOf { v[it].cross(v[(it + 1) % v.size]) } / 2

    private fun pathLength(v: List<V>): Double { var s = 0.0; for (i in 1 until v.size) s += (v[i] - v[i - 1]).len; return s }

    private fun resample(points: List<V>, count: Int): List<V> {
        val total = pathLength(points)
        if (total < 1e-12) return List(count) { points.first() }
        val step = total / (count - 1)
        val out = ArrayList<V>(count).apply { add(points.first()) }
        var walked = 0.0
        var previous = points.first()
        var i = 1
        while (i < points.size && out.size < count) {
            val next = points[i]
            val d = (next - previous).len
            if (d > 0 && walked + d >= step) {
                val at = previous + (next - previous) * ((step - walked) / d)
                out += at; previous = at; walked = 0.0
            } else { walked += d; previous = next; i++ }
        }
        while (out.size < count) out += points.last()
        return out
    }

    private fun fitLine(points: List<V>): Pair<V, V> {
        val c = centroid(points)
        var xx = 0.0; var xy = 0.0; var yy = 0.0
        for (p in points) { val dx = p.x - c.x; val dy = p.y - c.y; xx += dx * dx; xy += dx * dy; yy += dy * dy }
        return c to dir(.5 * atan2(2 * xy, xx - yy))
    }

    private fun meet(p1: V, d1: V, p2: V, d2: V): V? {
        val denominator = d1.cross(d2)
        if (abs(denominator) < sin(rad(8.0))) return null
        return p1 + d1 * ((p2 - p1).cross(d2) / denominator)
    }

    private fun distance(p: V, outline: List<V>, closed: Boolean): Double {
        var best = Double.MAX_VALUE
        val edges = if (closed) outline.size else outline.size - 1
        for (i in 0 until edges) {
            val a = outline[i]; val b = outline[(i + 1) % outline.size]
            val ab = b - a; val l2 = ab.dot(ab)
            val t = if (l2 < 1e-18) 0.0 else ((p - a).dot(ab) / l2).coerceIn(0.0, 1.0)
            best = min(best, (p - (a + ab * t)).len)
        }
        return best
    }

    private fun dense(corners: List<V>, closed: Boolean): List<V> {
        val out = ArrayList<V>()
        val edges = if (closed) corners.size else corners.size - 1
        for (i in 0 until edges) {
            val a = corners[i]; val b = corners[(i + 1) % corners.size]
            val count = 2 + ((b - a).len / .004).toInt().coerceAtMost(200)
            for (j in 0 until count - 1) out += a + (b - a) * (j.toDouble() / (count - 1))
        }
        out += if (closed) corners.first() else corners.last()
        return out
    }
}
