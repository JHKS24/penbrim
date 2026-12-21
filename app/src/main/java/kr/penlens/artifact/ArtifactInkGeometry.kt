package kr.penlens.artifact

import kr.penlens.domain.InkGeometry
import kr.penlens.domain.Point
import kr.penlens.domain.Stroke
import kr.penlens.domain.Tool

internal object ArtifactInkGeometry {
    fun erase(stroke: ArtifactStroke, from: ArtifactPoint, to: ArtifactPoint, radius: Float): List<ArtifactStroke> {
        if (!radius.isFinite() || radius <= 0f) return listOf(stroke)
        val normalization = radius.toDouble() * 8.0
        fun point(p: ArtifactPoint) = Point(
            ((p.x.toDouble() - from.x) / normalization).toFloat(),
            ((p.y.toDouble() - from.y) / normalization).toFloat()
        )
        val line = stroke.asNote(::point)
        val cut = InkGeometry.eraseArea(listOf(line), point(from), point(to), .125f)
        if (cut.singleOrNull() === line) return listOf(stroke)
        return cut.mapNotNull { piece ->
            val points = piece.points.map { p ->
                ArtifactPoint((p.x * normalization + from.x).toFloat().coerceIn(0f, ArtifactNoteCodec.MAX_COORD),
                    (p.y * normalization + from.y).toFloat().coerceIn(0f, ArtifactNoteCodec.MAX_COORD))
            }.fold(mutableListOf<ArtifactPoint>()) { list, point ->
                if (list.lastOrNull() != point) list.add(point)
                list
            }
            points.takeIf { it.isNotEmpty() }?.let { stroke.copy(points = it) }
        }
    }

    fun select(strokes: List<ArtifactStroke>, polygon: List<ArtifactPoint>): Set<Int> {
        val origin = polygon.firstOrNull() ?: return emptySet()
        fun point(p: ArtifactPoint) = Point(p.x - origin.x, p.y - origin.y)
        return InkGeometry.selectLasso(strokes.map { it.asNote(::point) }, polygon.map(::point))
    }

    private fun ArtifactStroke.asNote(convert: (ArtifactPoint) -> Point): Stroke =
        Stroke(if (highlighter) Tool.HIGHLIGHTER else Tool.PEN, resolvedStyle().color,
            resolvedStyle().width, points.map(convert))
}
