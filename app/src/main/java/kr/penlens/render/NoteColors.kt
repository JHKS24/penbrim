package kr.penlens.render

internal object NoteColors {
    @Volatile var screen = false

    fun dark(color: Int): Int {
        val a = color ushr 24
        val r = (color shr 16 and 0xFF) / 255f
        val g = (color shr 8 and 0xFF) / 255f
        val b = (color and 0xFF) / 255f
        val max = maxOf(r, g, b); val min = minOf(r, g, b)
        val l = (max + min) / 2f
        val turned = 1f - l
        if (max - min < 1e-6f) {
            val v = channel(turned)
            return (a shl 24) or (v shl 16) or (v shl 8) or v
        }
        val d = max - min
        val s = if (l > .5f) d / (2f - max - min) else d / (max + min)
        val h = when (max) {
            r -> ((g - b) / d + (if (g < b) 6f else 0f)) / 6f
            g -> ((b - r) / d + 2f) / 6f
            else -> ((r - g) / d + 4f) / 6f
        }
        val q = if (turned < .5f) turned * (1f + s) else turned + s - turned * s
        val p = 2f * turned - q
        return (a shl 24) or (channel(hue(p, q, h + 1f / 3f)) shl 16) or (channel(hue(p, q, h)) shl 8) or channel(hue(p, q, h - 1f / 3f))
    }

    fun shown(color: Int, dark: Boolean = screen): Int = if (dark) dark(color) else color

    private fun hue(p: Float, q: Float, at: Float): Float {
        val t = when { at < 0f -> at + 1f; at > 1f -> at - 1f; else -> at }
        return when {
            t < 1f / 6f -> p + (q - p) * 6f * t
            t < .5f -> q
            t < 2f / 3f -> p + (q - p) * (2f / 3f - t) * 6f
            else -> p
        }
    }

    private fun channel(v: Float) = (v.coerceIn(0f, 1f) * 255f + .5f).toInt()
}
