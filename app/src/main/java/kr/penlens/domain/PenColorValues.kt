package kr.penlens.domain

import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

internal object PenColorValues {
    const val RECENT_LIMIT = 8
    private const val OPAQUE = -0x1000000
    private val HEX = Regex("#?([0-9A-Fa-f]{6})")

    data class Rgb(val red: Int, val green: Int, val blue: Int)
    data class Hsv(val hue: Float, val saturation: Float, val value: Float)

    fun opaque(color: Int): Int = color or OPAQUE

    fun rgb(color: Int) = Rgb((color ushr 16) and 255, (color ushr 8) and 255, color and 255)

    fun color(red: Int, green: Int, blue: Int): Int =
        OPAQUE or (red.coerceIn(0, 255) shl 16) or (green.coerceIn(0, 255) shl 8) or blue.coerceIn(0, 255)

    fun hex(color: Int): String = (color and 0xFFFFFF).toString(16).uppercase(Locale.ROOT).padStart(6, '0')

    fun parseHex(raw: String): Int? =
        HEX.matchEntire(raw.trim())?.groupValues?.get(1)?.toIntOrNull(16)?.let(::opaque)

    fun fromHsv(hsv: Hsv): Int {
        val h = hue(hsv.hue)
        val s = unit(hsv.saturation).toDouble()
        val v = unit(hsv.value).toDouble()
        val range = v * s
        val second = range * (1 - abs((h / 60.0) % 2.0 - 1.0))
        val lowest = v - range
        val sector = floor(h / 60.0).toInt()
        val parts = when (sector) {
            0 -> Triple(range, second, 0.0)
            1 -> Triple(second, range, 0.0)
            2 -> Triple(0.0, range, second)
            3 -> Triple(0.0, second, range)
            4 -> Triple(second, 0.0, range)
            else -> Triple(range, 0.0, second)
        }
        fun channel(component: Double) = ((component + lowest) * 255.0).roundToInt().coerceIn(0, 255)
        return color(channel(parts.first), channel(parts.second), channel(parts.third))
    }

    fun toHsv(color: Int, grayscaleHue: Float = 0f): Hsv {
        val (r, g, b) = rgb(color)
        val peak = maxOf(r, g, b)
        val trough = minOf(r, g, b)
        val delta = peak - trough
        val h = if (delta == 0) hue(grayscaleHue) else hue(
            60f * when (peak) {
                r -> (g - b).toFloat() / delta
                g -> (b - r).toFloat() / delta + 2f
                else -> (r - g).toFloat() / delta + 4f
            }
        )
        return Hsv(h, if (peak == 0) 0f else delta.toFloat() / peak, peak / 255f)
    }

    private fun hue(value: Float): Float =
        if (value.isFinite()) (((value % 360f) + 360f) % 360f) else 0f

    private fun unit(value: Float): Float = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f

    fun decodeRecent(value: String): List<Int> = value.lineSequence().take(32).mapNotNull(::parseHex)
        .distinct().take(RECENT_LIMIT).toList()

    fun withRecent(color: Int, existing: List<Int>): List<Int> =
        (listOf(opaque(color)) + existing.map(::opaque)).distinct().take(RECENT_LIMIT)

    fun encodeRecent(values: List<Int>): String = values.take(RECENT_LIMIT).joinToString("\n", transform = ::hex)
}
