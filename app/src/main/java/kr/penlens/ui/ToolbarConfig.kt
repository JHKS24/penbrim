package kr.penlens.ui

import android.content.Context
import android.content.res.Configuration
import kr.penlens.R
import org.json.JSONArray

internal enum class ToolItem(val id: String, val labelRes: Int, val icon: Int) {
    AI("ai", R.string.tool_ai, R.drawable.ic_sparkles),
    FULLSCREEN("fullscreen", R.string.tool_fullscreen, R.drawable.ic_maximize),
    UNDO("undo", R.string.ui_undo, R.drawable.ic_undo_2),
    REDO("redo", R.string.ui_redo, R.drawable.ic_redo_2),
    FAVORITES("favorites", R.string.tool_favorites, R.drawable.ic_pen_star),
    QUICK_COLOR("color", R.string.tool_color, R.drawable.ic_palette),
    QUICK_SIZE("size", R.string.tool_pen_size, R.drawable.ic_line_weight),
    SHAPE("shape", R.string.tool_shape, R.drawable.ic_shapes),
    CANVAS_LOCK("lock", R.string.tool_lock, R.drawable.ic_lock),
    FINGER("finger", R.string.tool_finger, R.drawable.ic_hand);

    companion object {
        fun of(id: String) = entries.firstOrNull { it.id == id }
        val DEFAULT = listOf(AI, FULLSCREEN, UNDO, REDO, FAVORITES, QUICK_COLOR, QUICK_SIZE, SHAPE, CANVAS_LOCK)
    }
}

internal enum class Dock { TOP, BOTTOM, LEFT, RIGHT, FLOAT;
    val upright get() = this == LEFT || this == RIGHT
}

internal class ToolbarPrefs(private val context: Context) {
    private val prefs = context.getSharedPreferences("penlens-ink-input", Context.MODE_PRIVATE)

    private fun ids(key: String): List<String>? = prefs.getString(key, null)?.let { raw ->
        runCatching { JSONArray(raw).let { a -> List(a.length()) { a.getString(it) } } }.getOrNull()
    }

    val items: List<ToolItem>
        get() {
            val saved = ids("toolbar-items") ?: return ToolItem.DEFAULT
            val known = ids("toolbar-known").orEmpty().toSet()
            val list = saved.mapNotNull { ToolItem.of(it) }.distinct().toMutableList()
            ToolItem.DEFAULT.filter { it.id !in known && it !in list }.forEach { list += it }
            return list
        }

    val removed: List<ToolItem>
        get() {
            val on = items
            val saved = ids("toolbar-removed").orEmpty().mapNotNull { ToolItem.of(it) }.filter { it !in on }
            return saved + ToolItem.entries.filter { it !in on && it !in saved }
        }

    fun save(items: List<ToolItem>, removed: List<ToolItem>) {
        prefs.edit()
            .putString("toolbar-items", JSONArray(items.map { it.id }).toString())
            .putString("toolbar-removed", JSONArray(removed.map { it.id }).toString())
            .putString("toolbar-known", JSONArray(ToolItem.entries.map { it.id }).toString())
            .apply()
    }

    fun isDefault(items: List<ToolItem>) = items == ToolItem.DEFAULT

    private val orientation get() =
        if (context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) "land" else "port"

    val sideRoom get() = context.resources.configuration.screenWidthDp >= 600

    var dock: Dock
        get() {
            val saved = prefs.getString("toolbar-dock-$orientation", null)?.let { s -> Dock.entries.firstOrNull { it.name == s } }
                ?: if (prefs.getBoolean("toolbar-bottom", false)) Dock.BOTTOM else Dock.TOP
            return if (saved.upright && !sideRoom) Dock.TOP else saved
        }
        set(value) = prefs.edit().putString("toolbar-dock-$orientation", value.name).apply()

    var floatAt: Pair<Float, Float>
        get() = prefs.getFloat("toolbar-float-x-$orientation", .5f) to prefs.getFloat("toolbar-float-y-$orientation", .08f)
        set(value) = prefs.edit().putFloat("toolbar-float-x-$orientation", value.first.coerceIn(0f, 1f))
            .putFloat("toolbar-float-y-$orientation", value.second.coerceIn(0f, 1f)).apply()

    var collapsed: Boolean
        get() = prefs.getBoolean("toolbar-collapsed", false)
        set(value) = prefs.edit().putBoolean("toolbar-collapsed", value).apply()

    var quickColorCount: Int
        get() = prefs.getInt("quick-color-count", 5).coerceIn(3, 5)
        set(value) = prefs.edit().putInt("quick-color-count", value.coerceIn(3, 5)).apply()

    var quickColors: List<Int>
        get() = runCatching { JSONArray(prefs.getString("quick-colors", null)).let { a -> List(a.length()) { a.getInt(it) } } }
            .getOrNull()?.takeIf { it.size >= 5 } ?: DEFAULT_COLORS
        set(value) = prefs.edit().putString("quick-colors", JSONArray(value.take(5)).toString()).apply()

    var quickSizeCount: Int
        get() = prefs.getInt("quick-size-count", 3).coerceIn(1, 3)
        set(value) = prefs.edit().putInt("quick-size-count", value.coerceIn(1, 3)).apply()

    var quickSizes: List<Float>
        get() = runCatching { JSONArray(prefs.getString("quick-sizes", null)).let { a -> List(a.length()) { a.getDouble(it).toFloat() } } }
            .getOrNull()?.takeIf { it.size >= 3 }?.map { it.coerceIn(.1f, 5f) } ?: DEFAULT_SIZES
        set(value) = prefs.edit().putString("quick-sizes", JSONArray(value.take(3).map { it.toDouble() }).toString()).apply()

    var moveTipShown: Boolean
        get() = prefs.getBoolean("toolbar-move-tip", false)
        set(value) = prefs.edit().putBoolean("toolbar-move-tip", value).apply()

    companion object {
        val DEFAULT_COLORS = listOf(0xFF252525.toInt(), 0xFFFF3636.toInt(), 0xFF1447FF.toInt(), 0xFF37D366.toInt(), 0xFFFFC000.toInt())
        val DEFAULT_SIZES = listOf(.3f, .6f, 1.2f)
    }
}
