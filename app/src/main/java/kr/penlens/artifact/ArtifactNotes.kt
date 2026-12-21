package kr.penlens.artifact

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import kotlin.math.roundToLong
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal data class ArtifactPoint(val x: Float, val y: Float)
internal data class ArtifactInkStyle(val color: Int, val width: Float) {
    fun valid() = color ushr 24 == 255 && width.isFinite() && width in 0.8f..28f
    companion object {
        val PEN = ArtifactInkStyle(0xFF355890.toInt(), 2.4f)
        val HIGHLIGHT = ArtifactInkStyle(0xFFEBA900.toInt(), 12f)
    }
}
internal data class ArtifactStroke(
    val points: List<ArtifactPoint>, val highlighter: Boolean = false, val style: ArtifactInkStyle? = null
) {
    fun resolvedStyle() = style ?: if (highlighter) ArtifactInkStyle.HIGHLIGHT else ArtifactInkStyle.PEN
}
internal data class ArtifactNotes(
    val scrollX: Float = 0f,
    val scrollY: Float = 0f,
    val strokes: List<ArtifactStroke> = emptyList()
)

internal object ArtifactNoteCodec {
    const val MAX_BYTES = 5L * 1024 * 1024
    const val MAX_STROKES = 2_000
    const val MAX_POINTS = 80_000
    const val MAX_COORD = 10_000_000f

    fun valid(value: Float) = value.isFinite() && value in 0f..MAX_COORD

    fun encode(notes: ArtifactNotes): String {
        if (!valid(notes.scrollX) || !valid(notes.scrollY) || notes.strokes.size > MAX_STROKES)
            throw CodedIOException(ErrorCode.CHT_518)
        var count = 0
        val strokes = JSONArray()
        val highlights = JSONArray()
        val styles = JSONArray()
        for ((index, stroke) in notes.strokes.withIndex()) {
            val points = JSONArray()
            if (stroke.points.isEmpty()) throw CodedIOException(ErrorCode.CHT_519)
            for (p in stroke.points) {
                if (++count > MAX_POINTS || !valid(p.x) || !valid(p.y))
                    throw CodedIOException(ErrorCode.CHT_520)
                points.put((p.x * 1_000.0).roundToLong()).put((p.y * 1_000.0).roundToLong())
            }
            strokes.put(points)
            if (stroke.highlighter) highlights.put(index)
            stroke.style?.let {
                if (!it.valid()) throw CodedIOException(ErrorCode.CHT_521)
                styles.put(JSONArray().put(index).put(it.color).put(it.width.toDouble()))
            }
        }
        return JSONObject().put("version", 1).put("x", notes.scrollX.toDouble())
            .put("y", notes.scrollY.toDouble()).put("strokes", strokes).apply {
                if (highlights.length() > 0) put("highlights", highlights)
                if (styles.length() > 0) put("styles", styles)
            }.toString()
    }

    fun decode(raw: String): ArtifactNotes {
        try {
            val data = JSONObject(raw)
            if (data.getInt("version") != 1) throw CodedIOException(ErrorCode.CHT_522)
            val x = data.getDouble("x").toFloat()
            val y = data.getDouble("y").toFloat()
            val lines = data.getJSONArray("strokes")
            if (!valid(x) || !valid(y) || lines.length() > MAX_STROKES)
                throw CodedIOException(ErrorCode.CHT_523)
            val highlights = mutableSetOf<Int>()
            if (data.has("highlights")) {
                val entries = data.getJSONArray("highlights")
                if (entries.length() > lines.length()) throw CodedIOException(ErrorCode.CHT_524)
                for (i in 0 until entries.length()) {
                    val index = entries.getInt(i)
                    if (index !in 0 until lines.length() || !highlights.add(index))
                        throw CodedIOException(ErrorCode.CHT_524)
                }
            }
            val styles = mutableMapOf<Int, ArtifactInkStyle>()
            if (data.has("styles")) {
                val entries = data.getJSONArray("styles")
                if (entries.length() > lines.length()) throw CodedIOException(ErrorCode.CHT_521)
                for (i in 0 until entries.length()) {
                    val row = entries.getJSONArray(i)
                    val index = row.opt(0) as? Int ?: throw CodedIOException(ErrorCode.CHT_521)
                    val color = row.opt(1) as? Int ?: throw CodedIOException(ErrorCode.CHT_525)
                    val width = (row.opt(2) as? Number)?.toFloat() ?: throw CodedIOException(ErrorCode.CHT_526)
                    val style = ArtifactInkStyle(color, width)
                    if (row.length() != 3 || index !in 0 until lines.length() || !style.valid() || styles.put(index, style) != null)
                        throw CodedIOException(ErrorCode.CHT_521)
                }
            }
            var count = 0
            return ArtifactNotes(x, y, List(lines.length()) { i ->
                val line = lines.getJSONArray(i)
                if (line.length() < 2 || line.length() % 2 != 0) throw CodedIOException(ErrorCode.CHT_527)
                ArtifactStroke(List(line.length() / 2) { j ->
                    val px = (line.getLong(2 * j) / 1000.0).toFloat()
                    val py = (line.getLong(2 * j + 1) / 1000.0).toFloat()
                    if (++count > MAX_POINTS || !valid(px) || !valid(py)) throw CodedIOException(ErrorCode.CHT_528)
                    ArtifactPoint(px, py)
                }, i in highlights, styles[i])
            })
        } catch (_: org.json.JSONException) {
            throw CodedIOException(ErrorCode.CHT_529)
        }
    }
}
