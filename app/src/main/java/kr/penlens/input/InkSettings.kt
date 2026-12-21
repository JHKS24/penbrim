package kr.penlens.input

import android.content.Context
import android.view.MotionEvent
import kr.penlens.domain.Brush
import kr.penlens.domain.Tool
import org.json.JSONArray

internal class InkSettings(context: Context) {
    private val prefs = context.getSharedPreferences("penlens-ink-input", Context.MODE_PRIVATE)

    init { moveToPalette() }

    private fun moveToPalette() {
        if (prefs.getInt("palette-colors", 0) >= 1) return
        val edit = prefs.edit()
        for (key in listOf("last-PEN", "last-HIGHLIGHTER", "favorite-pens"))
            prefs.getString(key, null)?.let(::movedToPalette)?.let { edit.putString(key, it) }
        edit.putInt("palette-colors", 1).apply()
    }

    private fun flag(key: String, default: Boolean) = prefs.getBoolean(key, default)
    private fun set(key: String, value: Boolean) = prefs.edit().putBoolean(key, value).apply()

    var fingerDrawing: Boolean
        get() = flag("finger-drawing", false)
        set(value) = set("finger-drawing", value)
    var zoomLock: Boolean
        get() = flag("zoom-lock", false)
        set(value) = set("zoom-lock", value)
    var shapeAssist: Boolean
        get() = flag("shape-assist", true)
        set(value) = set("shape-assist", value)
    var eraseHighlighterOnly: Boolean
        get() = flag("erase-highlighter-only", false)
        set(value) = set("erase-highlighter-only", value)
    var keepRatio: Boolean
        get() = flag("keep-ratio", true)
        set(value) = set("keep-ratio", value)
    var singlePage: Boolean
        get() = flag("single-page", false)
        set(value) = set("single-page", value)
    var eraserSize: Int
        get() = prefs.getInt("eraser-size", 14).coerceIn(4, 60)
        set(value) = prefs.edit().putInt("eraser-size", value.coerceIn(4, 60)).apply()
    var straightHighlighter: Boolean
        get() = flag("straight-highlighter", true)
        set(value) = set("straight-highlighter", value)
    var newNoteTemplate: String
        get() = prefs.getString("new-note-template", "PLAIN") ?: "PLAIN"
        set(value) = prefs.edit().putString("new-note-template", value).apply()
    var newNoteSize: String
        get() = prefs.getString("new-note-size", "PORTRAIT") ?: "PORTRAIT"
        set(value) = prefs.edit().putString("new-note-size", value).apply()
    var newNoteLayout: String?
        get() = prefs.getString("new-note-layout", null)
        set(value) = prefs.edit().putString("new-note-layout", value).apply()
    var hoverButtonEnabled: Boolean
        get() = flag("hover-button-enabled", false)
        set(value) = set("hover-button-enabled", value)
    var buttonSwitchesEraser: Boolean
        get() = flag("button-switches-eraser", false)
        set(value) = set("button-switches-eraser", value)
    var lassoRect: Boolean
        get() = flag("lasso-rect", false)
        set(value) = set("lasso-rect", value)
    var lassoPartial: Boolean
        get() = flag("lasso-partial", true)
        set(value) = set("lasso-partial", value)
    var areaEraser: Boolean
        get() = flag("area-eraser", false)
        set(value) = set("area-eraser", value)

    data class Preset(val tool: Tool, val color: Int, val thickness: Float, val brush: Brush = Brush.BALLPOINT,
                      val opacity: Float = if (tool == Tool.HIGHLIGHTER) .4f else 1f, val gradient: Int = 0)

    var pressureCurve: Float
        get() = prefs.getFloat("pressure-curve", 1f).coerceIn(.4f, 2.5f)
        set(value) = prefs.edit().putFloat("pressure-curve", value.coerceIn(.4f, 2.5f)).apply()
    var stabilization: Int
        get() = prefs.getInt("stabilization", 1).coerceIn(0, 4)
        set(value) = prefs.edit().putInt("stabilization", value.coerceIn(0, 4)).apply()

    fun last(tool: Tool): Preset {
        val t = if (tool == Tool.HIGHLIGHTER) Tool.HIGHLIGHTER else Tool.PEN
        val raw = prefs.getString("last-${t.name}", null)
        return raw?.let { runCatching { decode(JSONArray(it)) }.getOrNull() }?.copy(tool = t)
            ?: if (t == Tool.HIGHLIGHTER) Preset(Tool.HIGHLIGHTER, YELLOW, .6f) else Preset(Tool.PEN, DEFAULT_PEN_COLOR, .6f)
    }

    fun remember(preset: Preset) {
        if (preset.tool != Tool.PEN && preset.tool != Tool.HIGHLIGHTER) return
        prefs.edit().putString("last-${preset.tool.name}", encode(preset).toString()).apply()
    }

    fun recentColors(): List<Int> = runCatching {
        val a = JSONArray(prefs.getString("recent-colors", "[]"))
        List(a.length().coerceAtMost(8)) { a.getInt(it) }
    }.getOrDefault(emptyList())

    fun useColor(color: Int) {
        val next = (listOf(color) + recentColors().filter { it != color }).take(8)
        prefs.edit().putString("recent-colors", JSONArray(next).toString()).apply()
    }

    private fun encode(p: Preset) = JSONArray().put(p.tool.name).put(p.color).put(p.thickness.toDouble()).put(p.brush.name)
        .put(p.opacity.toDouble()).apply { if (p.gradient != 0) put(p.gradient) }

    private fun decode(item: JSONArray): Preset {
        val tool = Tool.valueOf(item.getString(0)).takeIf { it == Tool.PEN || it == Tool.HIGHLIGHTER } ?: Tool.PEN
        val thickness = item.getDouble(2).toFloat().takeIf { it.isFinite() }?.coerceIn(.1f, 5f) ?: .6f
        val opacity = item.optDouble(4, if (tool == Tool.HIGHLIGHTER) .4 else 1.0).toFloat().takeIf { it.isFinite() }?.coerceIn(.08f, 1f)
            ?: if (tool == Tool.HIGHLIGHTER) .4f else 1f
        val gradient = item.optInt(5, 0).takeIf { tool == Tool.PEN && it in kr.penlens.domain.InkGradients.ids } ?: 0
        return Preset(tool, item.getInt(1), thickness, Brush.parse(item.optString(3, Brush.BALLPOINT.name)), opacity, gradient)
    }

    fun pens(): List<Preset> = runCatching {
        val data = JSONArray(prefs.getString("favorite-pens", "[]"))
        List(data.length().coerceAtMost(MAX_FAVORITES)) { i -> decode(data.getJSONArray(i)) }
    }.getOrDefault(emptyList()).ifEmpty {
        listOf(Preset(Tool.PEN, DEFAULT_PEN_COLOR, .6f), Preset(Tool.PEN, ROYAL_BLUE, .6f, Brush.FOUNTAIN),
            Preset(Tool.PEN, RED, .6f), Preset(Tool.HIGHLIGHTER, YELLOW, .6f))
    }

    private fun write(list: List<Preset>) {
        val all = JSONArray()
        list.forEach { all.put(encode(it)) }
        prefs.edit().putString("favorite-pens", all.toString()).apply()
    }

    enum class Pin { ADDED, ALREADY, FULL }

    fun pin(preset: Preset): Pin {
        val list = pens()
        if (preset in list) return Pin.ALREADY
        if (list.size >= MAX_FAVORITES) return Pin.FULL
        write(list + preset)
        return Pin.ADDED
    }

    fun reorder(list: List<Preset>) { if (list.isNotEmpty()) write(list.take(MAX_FAVORITES)) }

    fun forgetAll(gone: Collection<Preset>) {
        val left = pens().filter { it !in gone }
        if (left.isNotEmpty()) write(left)
    }

    var colorSets: List<Int>
        get() = runCatching { JSONArray(prefs.getString("color-sets", null)).let { a -> List(a.length()) { a.getInt(it) } } }
            .getOrNull()?.filter { it > 0 }?.takeIf { it.isNotEmpty() } ?: kr.penlens.ui.ColorSets.DEFAULT
        set(value) { if (value.isNotEmpty()) prefs.edit().putString("color-sets", JSONArray(value).toString()).apply() }

    var myColor: Int
        get() = prefs.getInt("my-color", 0xFFFFFFFF.toInt())
        set(value) = prefs.edit().putInt("my-color", value).apply()

    fun forget(preset: Preset) {
        val list = pens()
        if (list.size > 1) write(list - preset)
    }

    fun next(current: Preset): Preset {
        val list = pens()
        return list[(list.indexOf(current) + 1) % list.size]
    }

    companion object {
        const val MAX_FAVORITES = 45
        val DEFAULT_PEN_COLOR = 0xFF252525.toInt()
        private val ROYAL_BLUE = 0xFF1447FF.toInt()
        private val RED = 0xFFFF3636.toInt()
        private val YELLOW = 0xFFF7EB00.toInt()

        private val OLD_DEFAULTS = mapOf(
            0xFF202431.toInt() to DEFAULT_PEN_COLOR, 0xFF2F5FB3.toInt() to ROYAL_BLUE,
            0xFFD33F3F.toInt() to RED, 0xFFEDD44E.toInt() to YELLOW,
        )

        fun paletteColor(color: Int) = OLD_DEFAULTS[color] ?: color

        fun movedToPalette(raw: String): String? = runCatching {
            val all = JSONArray(raw)
            var changed = false
            fun move(pen: JSONArray) {
                val color = pen.getInt(1)
                val next = paletteColor(color)
                if (next != color) { pen.put(1, next); changed = true }
            }
            if (all.opt(0) is JSONArray) for (i in 0 until all.length()) move(all.getJSONArray(i))
            else if (all.length() > 1) move(all)
            if (changed) all.toString() else null
        }.getOrNull()
    }
}

internal fun MotionEvent.penAt(i: Int) =
    getToolType(i) == MotionEvent.TOOL_TYPE_STYLUS || getToolType(i) == MotionEvent.TOOL_TYPE_ERASER

internal fun MotionEvent.barrelPressed(): Boolean = when {
    actionMasked == MotionEvent.ACTION_BUTTON_PRESS && actionButton == MotionEvent.BUTTON_STYLUS_PRIMARY -> true
    actionMasked == MotionEvent.ACTION_BUTTON_RELEASE && actionButton == MotionEvent.BUTTON_STYLUS_PRIMARY -> false
    else -> buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY != 0
}
