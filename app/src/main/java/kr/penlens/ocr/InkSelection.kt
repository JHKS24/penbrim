package kr.penlens.ocr

import kr.penlens.domain.Point
import kr.penlens.domain.Region
import kr.penlens.domain.Stroke
import kr.penlens.domain.Tool
import kr.penlens.error.ErrorCode
import kr.penlens.error.checkCoded
import kr.penlens.error.requireCoded

internal data class InkSelection(val width: Float, val height: Float, val strokes: List<List<Point>>) {
    companion object {
        fun from(strokes: List<Stroke>, area: Region, aspect: Float): InkSelection {
            requireCoded(aspect.isFinite() && aspect in .01f..100f &&
                listOf(area.left, area.top, area.right, area.bottom).all { it in 0f..1f } &&
                area.left < area.right && area.top < area.bottom, ErrorCode.EDT_506)
            val pageW = 1000f
            val pageH = pageW / aspect
            val result = ArrayList<List<Point>>()
            var count = 0
            for (stroke in strokes) {
                if (stroke.tool != Tool.PEN || stroke.points.isEmpty()) continue
                if (!stroke.points.all { it.x in area.left..area.right && it.y in area.top..area.bottom }) continue
                checkCoded(result.size < 1024 && stroke.points.size <= 32000 - count, ErrorCode.EDT_507)
                count += stroke.points.size
                result.add(stroke.points.map { Point((it.x-area.left)*pageW, (it.y-area.top)*pageH) })
            }
            return InkSelection((area.right-area.left)*pageW, (area.bottom-area.top)*pageH, result)
        }
    }
}
