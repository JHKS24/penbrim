package kr.penlens.sync

import org.json.JSONArray
import org.json.JSONObject

internal object DeltaTutors {
    const val PATH = "attach/penlens-tutor-v1.json"
    const val CONTAINER = "file/$PATH"
    const val PREFIX = "file/attach/penlens-tutor-v1-"
    const val KEEP = PREFIX + "keep"
    data class Entity(val kind: String, val id: String, val body: JSONObject) {
        val key = PREFIX + kind + "-" + DeltaFormat.hash(id.toByteArray(Charsets.UTF_8))
        val value = canonical(body)
    }
    data class Merged(val bytes: ByteArray?, val versions: Map<String, DeltaClock>)
    fun isKey(key: String) = key == CONTAINER || key.startsWith(PREFIX)
    private fun canonical(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> value.keys().asSequence().toList().sortedWith(DeltaFormat.utf8Order).joinToString(",", "{", "}") { canonical(it) + ":" + canonical(value.get(it)) }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
        is String -> buildString {
            append('"')
            for (c in value) when (c) {
                '"' -> append("\\\""); '\\' -> append("\\\\"); '\b' -> append("\\b"); '\u000c' -> append("\\f")
                '\n' -> append("\\n"); '\r' -> append("\\r"); '\t' -> append("\\t")
                else -> if (c < ' ') append("\\u" + c.code.toString(16).padStart(4, '0')) else append(c)
            }
            append('"')
        }
        is Number, is Boolean -> value.toString()
        else -> DeltaFormat.bad()
    }
    fun read(bytes: ByteArray): Map<String, Entity> {
        val json = DeltaFormat.parse(bytes, DeltaFormat.MAX_FILE)
        if (DeltaFormat.integer(json.get("version")) != 1L) DeltaFormat.bad()
        return buildMap {
            for ((kind, table) in listOf("session" to "sessions", "memory" to "memory")) {
                val rows = json.getJSONArray(table)
                for (i in 0 until rows.length()) {
                    val body = rows.getJSONObject(i); val e = Entity(kind, body.getString("id"), body); put(e.key, e)
                }
            }
        }
    }
    fun merge(images: List<DeltaMerge.Image>, groups: List<Map<String, DeltaMerge.Group>>): Merged {
        if (images.none { PATH in it.files }) return Merged(null, emptyMap())
        val versions = linkedMapOf<String, DeltaClock>(); val rows = linkedMapOf<String, Entity>()
        var keep = "null"
        for (key in groups.flatMap { it.keys }.filter(::isKey).distinct().sortedWith(DeltaFormat.utf8Order)) {
            val candidates = groups.mapNotNull { it[key] }
            val frontier = candidates.filter { a -> candidates.none { DeltaFormat.before(a.version, it.version) } }
            versions[key] = DeltaFormat.join(frontier.map { it.version })
            if (key == CONTAINER) continue
            if (key == KEEP) {
                keep = if (candidates.any { it.value == "false" }) "false" else frontier.map { it.value }.minWith(DeltaFormat.utf8Order)
                continue
            }
            if (frontier.any { it.value == "deleted" }) continue
            val entries = frontier.mapNotNull { it.source.tutor[key] }.sortedWith(compareBy(DeltaFormat.utf8Order) { it.value })
            var winner = entries.firstOrNull() ?: continue
            if (winner.kind == "session") {
                fun regions(e: Entity): Int = e.body.getJSONArray("steps").let { a -> (0 until a.length()).count { !a.getJSONObject(it).isNull("region") } }
                for (e in entries.drop(1)) if (regions(e) > regions(winner)) winner = e
                val body = JSONObject(winner.body.toString())
                if (entries.any { it.body.optBoolean("pinned", false) }) body.put("pinned", true)
                winner = Entity(winner.kind, winner.id, body)
            }
            rows[key] = winner
        }
        if (keep == "false") for ((key, _) in rows.filterValues { it.kind == "session" }) {
            rows.remove(key); versions[key] = DeltaFormat.join(listOf(versions[key].orEmpty(), versions[KEEP].orEmpty()))
        }
        val body = JSONObject().put("version", 1)
        if (keep != "null") body.put("keep", keep == "true")
        for ((kind, table) in listOf("session" to "sessions", "memory" to "memory")) body.put(table,
            JSONArray(rows.toSortedMap(DeltaFormat.utf8Order).values.filter { it.kind == kind }.map { it.body }))
        return Merged(canonical(body).toByteArray(Charsets.UTF_8), versions)
    }
}
