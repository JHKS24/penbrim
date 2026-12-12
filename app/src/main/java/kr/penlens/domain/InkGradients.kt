package kr.penlens.domain

import kotlin.math.floor
import kotlin.math.sqrt

object InkGradients {
    const val PERIOD = 0.5f
    val ids: List<Int> = (1..8).toList()
    private val palettes = arrayOf(
        intArrayOf(0xFFFF3B30.toInt(), 0xFFFF9500.toInt(), 0xFFFFCC00.toInt(), 0xFF34C759.toInt(), 0xFF0A84FF.toInt(), 0xFF5856D6.toInt(), 0xFFAF52DE.toInt()),
        intArrayOf(0xFFFFB3BA.toInt(), 0xFFFFDFBA.toInt(), 0xFFFFF5BA.toInt(), 0xFFBAFFC9.toInt(), 0xFFBAE1FF.toInt(), 0xFFD7BAFF.toInt()),
        intArrayOf(0xFF4A90E2.toInt(), 0xFFF06292.toInt(), 0xFFFFD54F.toInt()),
        intArrayOf(0xFFF48FB1.toInt(), 0xFFFFAB91.toInt()),
        intArrayOf(0xFF7E57C2.toInt(), 0xFF81D4FA.toInt()),
        intArrayOf(0xFF8E24AA.toInt(), 0xFFE53935.toInt(), 0xFFFB8C00.toInt()),
        intArrayOf(0xFFFDD835.toInt(), 0xFFC0CA33.toInt()),
        intArrayOf(0xFFA5D6A7.toInt(), 0xFF90CAF9.toInt(), 0xFFCE93D8.toInt())
    )

    fun stops(id: Int): IntArray = palettes.getOrNull(id - 1)?.copyOf() ?: intArrayOf()
    fun first(id: Int): Int = palettes.getOrNull(id - 1)?.first() ?: 0

    fun colorAt(id: Int, distance: Float): Int {
        val stops = palettes.getOrNull(id - 1) ?: return 0
        if (!distance.isFinite()) return stops[0]
        var t = (distance / PERIOD) % 2f
        if (t < 0f) t += 2f
        if (t > 1f) t = 2f - t
        val position = t * (stops.size - 1)
        val i = position.toInt().coerceAtMost(stops.size - 2)
        val f = position - i
        var color = 0
        for (shift in intArrayOf(24, 16, 8, 0)) {
            val a = (stops[i] ushr shift) and 255
            val b = (stops[i + 1] ushr shift) and 255
            color = color or (floor(a + (b - a) * f + 0.5f).toInt() shl shift)
        }
        return color
    }

    fun distances(stroke: Stroke, aspect: Float): FloatArray {
        val a = aspect.takeIf { it.isFinite() && it > 0f } ?: 1f
        val result = FloatArray(stroke.points.size)
        for (i in 1 until result.size) {
            val dx = stroke.points[i].x - stroke.points[i - 1].x
            val dy = (stroke.points[i].y - stroke.points[i - 1].y) / a
            result[i] = result[i - 1] + sqrt(dx * dx + dy * dy)
        }
        return result
    }
}
