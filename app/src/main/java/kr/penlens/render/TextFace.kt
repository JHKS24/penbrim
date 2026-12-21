package kr.penlens.render

import android.content.Context
import android.graphics.Typeface
import kr.penlens.R
import kr.penlens.domain.TextStyle

internal object TextFace {
    enum class Family(val key: String, val label: Int, val base: Typeface) {
        SANS("sans", R.string.set2_font_sans, Typeface.SANS_SERIF),
        SERIF("serif", R.string.set2_font_serif, Typeface.SERIF),
        MONO("mono", R.string.set2_font_mono, Typeface.MONOSPACE),
    }

    @Volatile private var app: Context? = null

    @Volatile var family = Family.SANS
        private set
    @Volatile var generation = 0
        private set
    @Volatile var newSize = TextStyle.DEFAULT_SIZE
        private set
    @Volatile private var faces = faces(Family.SANS)
    private var loaded = false

    private fun faces(f: Family) = Array(4) { Typeface.create(f.base, it) }

    fun face(flags: Int): Typeface = faces[flags and 3]

    val base: Typeface get() = family.base

    val koreanSerif: Boolean by lazy {
        runCatching {
            android.graphics.fonts.SystemFonts.getAvailableFonts().any { font ->
                val name = font.file?.name.orEmpty().lowercase()
                ("serif" in name && ("cjk" in name || "kr" in name)) || "myeongjo" in name || "batang" in name
            }
        }.getOrDefault(false)
    }

    fun label(context: Context, f: Family): String =
        context.getString(if (f == Family.SERIF && !koreanSerif) R.string.set2_font_serif_latin else f.label)

    fun label(f: Family): String = app?.let { label(it, f) } ?: f.key

    val newStyle: TextStyle get() = TextStyle.PLAIN.copy(size = newSize)

    fun load(context: Context) = synchronized(this) {
        app = context.applicationContext
        if (loaded) return@synchronized
        loaded = true
        val prefs = prefs(context)
        family = Family.entries.firstOrNull { it.key == prefs.getString("family", null) } ?: Family.SANS
        faces = faces(family)
        newSize = prefs.getFloat("size", TextStyle.DEFAULT_SIZE).coerceIn(TextStyle.MIN_SIZE, TextStyle.MAX_SIZE)
    }

    fun setFamily(context: Context, next: Family) = synchronized(this) {
        if (next == family) return@synchronized
        family = next; faces = faces(next); generation++
        prefs(context).edit().putString("family", next.key).apply()
    }

    fun setNewSize(context: Context, size: Float) = synchronized(this) {
        newSize = size.coerceIn(TextStyle.MIN_SIZE, TextStyle.MAX_SIZE)
        prefs(context).edit().putFloat("size", newSize).apply()
    }

    private fun prefs(context: Context) = context.getSharedPreferences("penlens_text_face", Context.MODE_PRIVATE)
}
