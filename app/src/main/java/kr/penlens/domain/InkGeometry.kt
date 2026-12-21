package kr.penlens.domain

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

object InkGeometry {
    private const val MIN_RADIUS = 0.0001f
    private const val MAX_RADIUS = 0.25f
    private const val EPS = 1e-10
    private const val VECTOR_EPS_SQ = 1e-20
    private const val MAX_POLYGON_POINTS = 1_024

    fun pageRadius(radiusPixels: Float, pageWidth: Float): Float {
        if (!radiusPixels.isFinite() || !pageWidth.isFinite() || radiusPixels <= 0f || pageWidth <= 0f) return 0f
        return (radiusPixels / pageWidth).coerceIn(MIN_RADIUS, MAX_RADIUS)
    }

    fun eraseArea(
        strokes: List<Stroke>, from: Point, to: Point, radius: Float, pageAspect: Float = 1f,
        only: (Stroke) -> Boolean = { true }
    ): List<Stroke> {
        val sweep = sweep(from, to, radius, pageAspect) ?: return strokes
        if (strokes.isEmpty()) return strokes
        var erased: MutableList<Stroke>? = null
        for ((i, stroke) in strokes.withIndex()) {
            if (!only(stroke) || !sweep.mayTouch(stroke.points)) { erased?.add(stroke); continue }
            val result = clip(stroke, sweep)
            if (erased == null && (result.size != 1 || result[0] !== stroke)) {
                erased = ArrayList<Stroke>(strokes.size).apply { addAll(strokes.subList(0, i)) }
            }
            erased?.addAll(result)
        }
        return erased ?: strokes
    }

    fun strokeIntersectsSweep(
        stroke: Stroke, from: Point, to: Point, radius: Float, pageAspect: Float = 1f
    ): Boolean {
        val sweep = sweep(from, to, radius, pageAspect) ?: return false
        val points = stroke.points
        if (points.isEmpty() || points.any { !it.valid() }) return false
        var previous = sweep.point(points[0])
        if (sweep.contains(previous)) return true
        for (i in 1 until points.size) {
            val next = sweep.point(points[i])
            if (sweep.interval(previous, next) != null) return true
            previous = next
        }
        return false
    }

    fun extendLasso(path: MutableList<Point>, point: Point, width: Float, height: Float) {
        val last = path.last()
        if (last.x == point.x && last.y == point.y) return
        val previous = path.getOrNull(path.lastIndex - 1)
        if (previous != null && abs(last.x - previous.x) * width < 1f && abs(last.y - previous.y) * height < 1f) {
            path[path.lastIndex] = point
            return
        }
        if (path.size == MAX_POLYGON_POINTS) {
            var write = 1
            var i = 1
            while (i + 2 <= path.lastIndex) {
                val a = path[write - 1]; val b = path[i + 2]
                val dx = (b.x - a.x) * width; val dy = (b.y - a.y) * height
                val lengthSq = dx * dx + dy * dy
                fun errorSq(p: Point): Float {
                    val x = (p.x - a.x) * width; val y = (p.y - a.y) * height
                    val t = if (lengthSq == 0f) 0f else ((x * dx + y * dy) / lengthSq).coerceIn(0f, 1f)
                    val ex = x - t * dx; val ey = y - t * dy
                    return ex * ex + ey * ey
                }
                val first = errorSq(path[i]); val second = errorSq(path[i + 1])
                if (max(first, second) >= 1f) path[write++] = if (first >= second) path[i] else path[i + 1]
                i += 2
            }
            while (i <= path.lastIndex) path[write++] = path[i++]
            path.subList(write, path.size).clear()
        }
        path.add(point)
    }

    fun inside(polygon: List<Point>, x: Float, y: Float): Boolean {
        if (polygon.size < 3) return false
        var winding = 0
        var j = polygon.lastIndex
        for (i in polygon.indices) {
            val a = polygon[j]; val b = polygon[i]
            val side = (b.x - a.x) * (y - a.y) - (x - a.x) * (b.y - a.y)
            if (a.y <= y) { if (b.y > y && side > 0) winding++ }
            else if (b.y <= y && side < 0) winding--
            j = i
        }
        return winding != 0
    }

    fun selectLasso(strokes: List<Stroke>, polygon: List<Point>, partial: Boolean = true): Set<Int> {
        val shape = polygonVertices(polygon) ?: return emptySet()
        val edges = shape.indices.map { i -> Edge(shape[i], shape[(i + 1) % shape.size]) }
        val limits = Box(shape.minOf { it.x }, shape.minOf { it.y }, shape.maxOf { it.x }, shape.maxOf { it.y })
        val selected = linkedSetOf<Int>()
        for ((i, stroke) in strokes.withIndex()) {
            val line = stroke.points
            if (line.isEmpty() || line.any { !it.valid() }) continue
            if (!partial) {
                if (line.all { inside(it.vector(), edges, limits) }) selected.add(i)
                continue
            }
            var previous = line[0].vector()
            if (inside(previous, edges, limits)) {
                selected.add(i)
                continue
            }
            for (j in 1 until line.size) {
                val next = line[j].vector()
                val box = Box.between(previous, next)
                if (inside(next, edges, limits) ||
                    (box.overlaps(limits) && edges.any { it.bounds.overlaps(box) && intersects(previous, next, it.a, it.b) })) {
                    selected.add(i)
                    break
                }
                previous = next
            }
        }
        return selected
    }

    fun rotateSelection(strokes: List<Stroke>, selected: Set<Int>, cx: Float, cy: Float, radians: Float, aspect: Float): List<Stroke> {
        if (selected.isEmpty() || !radians.isFinite() || radians == 0f || !(aspect > 0f)) return strokes
        val c = kotlin.math.cos(radians); val s = kotlin.math.sin(radians)
        return strokes.mapIndexed { i, stroke ->
            if (i !in selected) stroke else stroke.copy(points = stroke.points.map { p ->
                val x = p.x - cx; val y = (p.y - cy) / aspect
                val rx = x * c - y * s; val ry = x * s + y * c
                p.copy(x = (cx + rx).coerceIn(0f, 1f), y = (cy + ry * aspect).coerceIn(0f, 1f))
            })
        }
    }

    fun translateSelection(strokes: List<Stroke>, selected: Set<Int>, dx: Float, dy: Float): List<Stroke> {
        if (selected.isEmpty() || !dx.isFinite() || !dy.isFinite() || (dx == 0f && dy == 0f)) return strokes
        var minX = 1.0
        var minY = 1.0
        var maxX = 0.0
        var maxY = 0.0
        var any = false
        for (index in selected) {
            for (p in strokes.getOrNull(index)?.points.orEmpty()) {
                if (!p.valid() || p.x !in 0f..1f || p.y !in 0f..1f) return strokes
                minX = min(minX, p.x.toDouble())
                minY = min(minY, p.y.toDouble())
                maxX = max(maxX, p.x.toDouble())
                maxY = max(maxY, p.y.toDouble())
                any = true
            }
        }
        if (!any) return strokes
        val shiftX = dx.toDouble().coerceIn(-minX, 1.0 - maxX)
        val shiftY = dy.toDouble().coerceIn(-minY, 1.0 - maxY)
        if (shiftX == 0.0 && shiftY == 0.0) return strokes
        return strokes.mapIndexed { i, stroke ->
            if (i !in selected || stroke.points.isEmpty()) stroke
            else stroke.copy(points = stroke.points.map { p ->
                p.copy(x = (p.x.toDouble() + shiftX).toFloat(), y = (p.y.toDouble() + shiftY).toFloat())
            })
        }
    }

    private data class Vec(val x: Double, val y: Double) {
        operator fun minus(other: Vec) = Vec(x - other.x, y - other.y)
        fun dot(other: Vec) = x * other.x + y * other.y
        fun cross(other: Vec) = x * other.y - y * other.x
        fun lengthSq() = x * x + y * y
    }
    private data class Box(val left: Double, val top: Double, val right: Double, val bottom: Double) {
        fun overlaps(other: Box) = right + EPS >= other.left && left <= other.right + EPS &&
            bottom + EPS >= other.top && top <= other.bottom + EPS
        fun contains(p: Vec) = p.x >= left - EPS && p.x <= right + EPS && p.y >= top - EPS && p.y <= bottom + EPS
        companion object {
            fun between(a: Vec, b: Vec, padding: Double = 0.0) =
                Box(min(a.x,b.x) - padding, min(a.y,b.y) - padding, max(a.x,b.x) + padding, max(a.y,b.y) + padding)
        }
    }
    private data class Range(val start: Double, val end: Double)
    private data class Edge(val a: Vec, val b: Vec) {
        val bounds = Box.between(a, b)
    }

    private class Sweep(val from: Vec, val to: Vec, val radius: Double, val aspect: Double) {
        private val radiusSq = radius * radius
        private val axis = to - from
        private val lengthSq = axis.lengthSq()
        private val length = sqrt(lengthSq)
        private val unit = if (lengthSq > VECTOR_EPS_SQ) Vec(axis.x / length, axis.y / length) else null
        private val bounds = Box.between(from, to, radius)

        fun point(p: Point) = Vec(p.x.toDouble(), p.y.toDouble() * aspect)

        fun mayTouch(points: List<Point>): Boolean {
            var minX = Double.POSITIVE_INFINITY; var minY = Double.POSITIVE_INFINITY
            var maxX = Double.NEGATIVE_INFINITY; var maxY = Double.NEGATIVE_INFINITY
            for (p in points) {
                if (!p.x.isFinite() || !p.y.isFinite()) return true
                val x = p.x.toDouble(); val y = p.y.toDouble() * aspect
                if (x < minX) minX = x; if (x > maxX) maxX = x
                if (y < minY) minY = y; if (y > maxY) maxY = y
            }
            return minX <= maxX && bounds.right + EPS >= minX && bounds.left <= maxX + EPS &&
                bounds.bottom + EPS >= minY && bounds.top <= maxY + EPS
        }

        fun contains(p: Vec): Boolean {
            if (!bounds.contains(p)) return false
            val rel = p - from
            val t = if (unit == null) 0.0 else (rel.dot(axis) / lengthSq).coerceIn(0.0, 1.0)
            val dx = rel.x - t * axis.x
            val dy = rel.y - t * axis.y
            return dx * dx + dy * dy <= radiusSq
        }

        fun interval(a: Vec, b: Vec): Range? {
            if (!bounds.overlaps(Box.between(a, b))) return null
            val d = b - a
            val dSq = d.lengthSq()
            if (dSq <= VECTOR_EPS_SQ) return if (contains(a)) Range(0.0, 1.0) else null
            var first = Double.POSITIVE_INFINITY
            var last = Double.NEGATIVE_INFINITY
            fun record(span: Range?) {
                if (span == null) return
                first = min(first, span.start)
                last = max(last, span.end)
            }
            fun disk(center: Vec): Range? {
                val offset = a - center
                val cross = offset.cross(d)
                val excess = radiusSq - cross * cross / dSq
                if (excess < 0.0) return null
                val midpoint = -offset.dot(d) / dSq
                val half = sqrt(excess / dSq)
                return intersect(Range(0.0, 1.0), Range(midpoint - half, midpoint + half))
            }
            record(disk(from))
            val u = unit
            if (u != null) {
                record(disk(to))
                val rel = a - from
                val longitudinal = slab(rel.dot(u), d.dot(u), 0.0, length)
                val perpendicular = slab(u.cross(rel), u.cross(d), -radius, radius)
                if (longitudinal != null && perpendicular != null) record(intersect(longitudinal, perpendicular))
            }
            return if (first <= last) Range(first, last) else null
        }
    }

    private fun intersect(a: Range, b: Range): Range? {
        val start = max(a.start, b.start)
        val end = min(a.end, b.end)
        return if (start <= end) Range(start, end) else null
    }

    private fun slab(value: Double, delta: Double, minValue: Double, maxValue: Double): Range? {
        if (abs(delta) <= EPS) return if (value in minValue..maxValue) Range(0.0, 1.0) else null
        val a = (minValue - value) / delta
        val b = (maxValue - value) / delta
        return intersect(Range(0.0, 1.0), Range(min(a,b), max(a,b)))
    }

    private fun clip(stroke: Stroke, sweep: Sweep): List<Stroke> {
        val points = stroke.points
        if (points.isEmpty() || !points[0].valid()) return listOf(stroke)
        if (points.size == 1) return if (sweep.contains(sweep.point(points[0]))) emptyList() else listOf(stroke)
        val result = mutableListOf<Stroke>()
        var segment: MutableList<Point>? = null
        var erased = false
        fun finish() {
            segment?.takeIf { it.isNotEmpty() }?.let { result.add(stroke.copy(points = it.toList())) }
            segment = null
        }
        fun add(p: Point) {
            val active = segment ?: mutableListOf<Point>().also { segment = it }
            if (active.lastOrNull() != p) active.add(p)
        }
        var a = points[0]
        var ax = sweep.point(a)
        for (i in 1 until points.size) {
            val b = points[i]
            if (!b.valid()) return listOf(stroke)
            val bx = sweep.point(b)
            val cut = sweep.interval(ax, bx)
            if (cut == null || cut.end - cut.start <= EPS) {
                if (erased) {
                    add(a)
                    add(b)
                }
            } else {
                if (!erased && i > 1) segment = points.subList(0, i).toMutableList()
                erased = true
                if (cut.start > EPS) {
                    add(a)
                    add(lerp(a, b, cut.start))
                }
                finish()
                if (cut.end < 1.0 - EPS) {
                    add(lerp(a, b, cut.end))
                    add(b)
                }
            }
            a = b
            ax = bx
        }
        if (!erased) return listOf(stroke)
        finish()
        return if (result.singleOrNull() == stroke) listOf(stroke) else result
    }

    private fun lerp(a: Point, b: Point, t: Double): Point {
        if (t <= EPS) return a
        if (t >= 1.0 - EPS) return b
        fun blend(a: Float, b: Float) = (a.toDouble() + (b.toDouble() - a) * t).toFloat()
        return Point(blend(a.x,b.x), blend(a.y,b.y), blend(a.pressure,b.pressure))
    }

    private fun sweep(from: Point, to: Point, radius: Float, aspect: Float): Sweep? {
        if (!from.valid() || !to.valid() || !radius.isFinite() || radius <= 0f || aspect !in 0.001f..1_000f) return null
        return Sweep(Vec(from.x.toDouble(), from.y.toDouble() * aspect),
            Vec(to.x.toDouble(), to.y.toDouble() * aspect), radius.coerceIn(MIN_RADIUS, MAX_RADIUS).toDouble(), aspect.toDouble())
    }

    private fun Point.valid() = x.isFinite() && y.isFinite() && pressure.isFinite()
    private fun Point.vector() = Vec(x.toDouble(), y.toDouble())

    private fun polygonVertices(raw: List<Point>): List<Vec>? {
        if (raw.size < 3) return null
        val unique = ArrayList<Vec>(min(raw.size, MAX_POLYGON_POINTS))
        val sampleCount = min(raw.size, MAX_POLYGON_POINTS)
        for (i in 0 until sampleCount) {
            val index = (i.toLong() * (raw.size - 1) / (sampleCount - 1)).toInt()
            val p = raw[index]
            if (!p.valid()) return null
            val v = p.vector()
            if (unique.lastOrNull() != v) unique.add(v)
        }
        if (unique.size > 1 && unique.first() == unique.last()) unique.removeAt(unique.lastIndex)
        if (unique.size < 3) return null
        val a = unique[0]
        val axis = unique[1] - a
        return unique.takeIf { vs -> vs.drop(2).any { abs(axis.cross(it - a)) > EPS } }
    }

    private fun inside(p: Vec, edges: List<Edge>, limits: Box): Boolean {
        if (!limits.contains(p)) return false
        var winding = 0
        for ((a, b) in edges) {
            if (onSegment(p, a, b)) return true
            val side = (b - a).cross(p - a)
            if (a.y <= p.y) { if (b.y > p.y && side > 0) winding++ }
            else if (b.y <= p.y && side < 0) winding--
        }
        return winding != 0
    }

    private fun onSegment(p: Vec, a: Vec, b: Vec): Boolean =
        Box.between(a,b).contains(p) && abs((b - a).cross(p - a)) <= EPS

    private fun intersects(a: Vec, b: Vec, c: Vec, d: Vec): Boolean {
        val u = b - a
        val v = d - c
        val abC = u.cross(c - a)
        val abD = u.cross(d - a)
        val cdA = v.cross(a - c)
        val cdB = v.cross(b - c)
        fun opposite(x: Double, y: Double) = (x > EPS && y < -EPS) || (x < -EPS && y > EPS)
        return (opposite(abC, abD) && opposite(cdA, cdB)) ||
            (abs(abC) <= EPS && onSegment(c,a,b)) || (abs(abD) <= EPS && onSegment(d,a,b)) ||
            (abs(cdA) <= EPS && onSegment(a,c,d)) || (abs(cdB) <= EPS && onSegment(b,c,d))
    }
}
