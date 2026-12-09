package kr.penlens.render

import kr.penlens.domain.Point
import kr.penlens.domain.Stroke
import kotlin.math.hypot

internal data class InkReplay(val start: Long, val end: Long, val now: Long) {
    fun during(at: Long): Boolean = at in start..end

    fun ahead(at: Long): Boolean = at > now && during(at)

    fun at(position: Long): InkReplay = copy(now = start + position.coerceIn(0L, end - start))

    fun positionFor(at: Long): Long = (at - start - LEAD_MS).coerceIn(0L, end - start)

    companion object {
        const val FAINT = .2f
        const val LEAD_MS = 2_000L

        fun of(recordingName: String, durationMillis: Long): InkReplay? {
            val start = recordingName.substringBefore('.').toLongOrNull()?.takeIf { it > 0L } ?: return null
            if (durationMillis <= 0L) return null
            return InkReplay(start, start + durationMillis, start)
        }

        fun ahead(replay: InkReplay?, at: Long): Boolean = replay != null && replay.ahead(at)

        fun hit(strokes: List<Stroke>, replay: InkReplay, p: Point, aspect: Float, reach: Float): Stroke? {
            val unit = StrokeRenderer.UNIT
            val px = p.x * unit; val py = p.y * unit / aspect
            var best: Stroke? = null
            var bestGap = Float.MAX_VALUE
            for (stroke in strokes) {
                if (!replay.during(stroke.at) || stroke.points.isEmpty()) continue
                val gap = distance(stroke, px, py, aspect) - stroke.width * unit / 2f
                if (gap <= reach && gap <= bestGap) { best = stroke; bestGap = gap }
            }
            return best
        }

        private fun distance(stroke: Stroke, px: Float, py: Float, aspect: Float): Float {
            val unit = StrokeRenderer.UNIT
            val pts = stroke.points
            var ax = pts[0].x * unit; var ay = pts[0].y * unit / aspect
            var best = hypot(px - ax, py - ay)
            for (i in 1 until pts.size) {
                val bx = pts[i].x * unit; val by = pts[i].y * unit / aspect
                val dx = bx - ax; val dy = by - ay
                val len = dx * dx + dy * dy
                val t = if (len < 1e-6f) 0f else (((px - ax) * dx + (py - ay) * dy) / len).coerceIn(0f, 1f)
                best = minOf(best, hypot(px - (ax + t * dx), py - (ay + t * dy)))
                ax = bx; ay = by
            }
            return best
        }
    }
}
