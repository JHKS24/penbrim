package kr.penlens.provider

import kr.penlens.domain.PageImage
import kr.penlens.domain.Stroke
import kr.penlens.domain.TypedBlock
import org.json.JSONArray
import org.json.JSONObject

internal data class NotePdfParts(val pages: List<Page>) {
    data class Page(val slot: Int, val source: Int?, val strokes: List<Long>, val pictures: List<String>, val texts: Map<String, String>) {
        fun remainsIn(now: Page): Boolean {
            if (now.slot != slot || now.source != source || !now.pictures.containsAll(pictures)) return false
            if (!texts.all { (id, text) -> text.isBlank() || now.texts[id]?.contains(text) == true }) return false
            val left = now.strokes.groupingBy { it }.eachCount().toMutableMap()
            return strokes.all { mark ->
                val count = left[mark] ?: 0
                if (count > 0) left[mark] = count - 1
                count > 0
            }
        }
    }

    val slots: List<Int> get() = pages.map { it.slot }

    fun remainIn(now: NotePdfParts): Boolean {
        val current = now.pages.associateBy { it.slot }
        return pages.all { kept -> current[kept.slot]?.let(kept::remainsIn) == true }
    }

    fun json(): JSONObject = JSONObject().put("pages", JSONArray().apply {
        for (page in pages) put(JSONObject().put("slot", page.slot).put("source", page.source ?: JSONObject.NULL)
            .put("strokes", JSONArray().apply { page.strokes.forEach { put(it) } })
            .put("pictures", JSONArray().apply { page.pictures.forEach { put(it) } })
            .put("texts", JSONObject().apply { page.texts.forEach { (id, text) -> put(id, text) } }))
    })

    companion object {
        fun page(slot: Int, source: Int?, strokes: List<Stroke>, pictures: List<PageImage>, texts: List<TypedBlock>) =
            Page(slot, source, strokes.map(::mark), pictures.map { it.id }, texts.associate { it.id to it.text })

        fun decode(json: JSONObject): NotePdfParts {
            val rows = json.getJSONArray("pages")
            return NotePdfParts((0 until rows.length()).map { index ->
                val row = rows.getJSONObject(index)
                val strokes = row.getJSONArray("strokes")
                val pictures = row.getJSONArray("pictures")
                val texts = row.getJSONObject("texts")
                Page(row.getInt("slot"), if (row.get("source") == JSONObject.NULL) null else row.getInt("source"),
                    (0 until strokes.length()).map(strokes::getLong), (0 until pictures.length()).map(pictures::getString),
                    texts.keys().asSequence().associateWith(texts::getString))
            })
        }

        fun mark(stroke: Stroke): Long {
            var hash = 0xcbf29ce484222325uL.toLong()
            fun add(value: Int) {
                hash = hash xor (value.toLong() and 0xffffffffL)
                hash *= 0x100000001b3L
                hash = hash xor (hash ushr 29)
            }
            stroke.tool.name.forEach { add(it.code) }
            stroke.brush.name.forEach { add(it.code) }
            add(stroke.color); add(stroke.width.toRawBits()); add(stroke.gradient)
            for (point in stroke.points) { add(point.x.toRawBits()); add(point.y.toRawBits()); add(point.pressure.toRawBits()) }
            return hash
        }
    }
}
