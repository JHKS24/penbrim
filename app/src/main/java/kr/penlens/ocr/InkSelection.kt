package kr.penlens.ocr

import kr.penlens.domain.Point
import kr.penlens.domain.Region
import kr.penlens.domain.Stroke
import kr.penlens.domain.Tool

internal data class InkSelection(val width: Float, val height: Float, val strokes: List<List<Point>>) {
    companion object {
        fun from(strokes: List<Stroke>, area: Region, aspect: Float): InkSelection {
            require(aspect.isFinite() && aspect in .01f..100f &&
                listOf(area.left, area.top, area.right, area.bottom).all { it in 0f..1f } &&
                area.left < area.right && area.top < area.bottom) { "필기 범위를 다시 선택해 주세요." }
            val pageW = 1000f
            val pageH = pageW / aspect
            val result = ArrayList<List<Point>>()
            var count = 0
            for (stroke in strokes) {
                if (stroke.tool != Tool.PEN || stroke.points.isEmpty()) continue
                if (!stroke.points.all { it.x in area.left..area.right && it.y in area.top..area.bottom }) continue
                check(result.size < 1024 && stroke.points.size <= 32000 - count) {
                    "한 번에 한 줄씩 더 좁게 선택해 주세요."
                }
                count += stroke.points.size
                result.add(stroke.points.map { Point((it.x-area.left)*pageW, (it.y-area.top)*pageH) })
            }
            return InkSelection((area.right-area.left)*pageW, (area.bottom-area.top)*pageH, result)
        }
    }
}
