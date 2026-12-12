package kr.penlens.sync

import kr.penlens.context.ConversationFiles
import kr.penlens.context.ConversationWire
import org.json.JSONObject

internal object DeltaChats {
    const val PATH = "attach/${ConversationWire.NAME}"
    const val CONTAINER = "file/$PATH"
    private const val PREFIX = "file/attach/penlens-chat-v1-"
    private val kinds = listOf("thread", "turn", "memo")
    data class Entity(val kind: String, val id: String, val body: JSONObject) {
        val key = key(kind, id)
        val value = canonical(body)
    }
    data class Merged(val blob: DeltaMerge.Blob?, val versions: Map<String, DeltaClock>, val discarded: Set<Entity> = emptySet())

    fun isKey(key: String) = key == CONTAINER || key.startsWith(PREFIX)
    fun isAttachment(path: String) = path.startsWith("attach/penlens-ai-file-") && ConversationFiles.owner(path.substringAfter('/')) != null
    private fun key(kind: String, id: String) = PREFIX + kind + "-" + DeltaFormat.hash(id.toByteArray())
    private fun table(kind: String) = kind + "s"

    private fun quoted(s: String) = buildString {
        append('"')
        for (c in s) when (c) {
            '"' -> append("\\\""); '\\' -> append("\\\\"); '\b' -> append("\\b"); '\u000c' -> append("\\f")
            '\n' -> append("\\n"); '\r' -> append("\\r"); '\t' -> append("\\t")
            else -> if (c < ' ') append("\\u" + c.code.toString(16).padStart(4,'0')) else append(c)
        }
        append('"')
    }
    fun canonical(row: JSONObject) = row.keys().asSequence().toList().sortedWith(DeltaFormat.utf8Order).joinToString(",", "{", "}") { field ->
        val value = when (val v = row.get(field)) {
            is String -> quoted(v)
            is Number, is Boolean -> v.toString()
            else -> DeltaFormat.bad()
        }
        quoted(field) + ":" + value
    }

    fun read(bytes: ByteArray): Map<String, Entity> {
        val json = DeltaFormat.parse(bytes, DeltaFormat.MAX_FILE)
        if (DeltaFormat.integer(json.get("version")) != 1L) DeltaFormat.bad()
        val result = mutableMapOf<String, Entity>()
        for (kind in kinds) {
            val rows = json.getJSONObject(table(kind))
            for (id in rows.keys()) {
                val entity = Entity(kind, id, rows.getJSONObject(id))
                result[entity.key] = entity
            }
        }
        return result
    }

    fun merge(images: List<DeltaMerge.Image>, groups: List<Map<String, DeltaMerge.Group>>): Merged {
        if (images.none { PATH in it.files }) return Merged(null, emptyMap())
        val versions = linkedMapOf<String, DeltaClock>()
        val entries = linkedMapOf<String, Entity>()
        val keys = groups.flatMap { it.keys }.filter(::isKey).distinct().sortedWith(DeltaFormat.utf8Order)
        for (key in keys) {
            val choices = groups.mapNotNull { it[key] }
            val frontier = choices.filter { g -> choices.none { DeltaFormat.before(g.version, it.version) } }
            val combined = DeltaFormat.join(frontier.map { it.version })
            versions[key] = combined
            if (key == CONTAINER || frontier.any { it.value == "deleted" }) continue
            val values = frontier.mapNotNull { it.source.chats[key] }.distinctBy { it.value }.sortedWith(compareBy(DeltaFormat.utf8Order) { it.value })
            if (values.isEmpty()) continue
            entries[key] = values.first()
            if (values.first().kind != "thread") for (item in values.drop(1)) {
                val id = "conflict-" + DeltaFormat.hash((item.id + "\u0000" + item.value).toByteArray())
                val copy = Entity(item.kind, id, item.body)
                if (copy.key !in keys) { entries[copy.key] = copy; versions[copy.key] = combined }
            }
        }
        val output = JSONObject().put("version",1)
        for (kind in kinds) output.put(table(kind), JSONObject())
        val threads = entries.values.filter { it.kind == "thread" }.mapTo(mutableSetOf()) { it.id }
        val kept = mutableMapOf<String, String>()
        val discarded = mutableSetOf<Entity>()
        for ((k, e) in entries) {
            if (e.kind == "turn" && e.body.getString("thread") !in threads) {
                val threadKey = key("thread", e.body.getString("thread"))
                if (e.body.has("att") && e.body.optString("status") != "pending" &&
                    groups.any { it[threadKey]?.value == "deleted" }) discarded += e
                versions[k] = DeltaFormat.join(listOf(versions.getValue(k), versions[threadKey].orEmpty()))
            } else {
                kept[k] = e.value
                output.getJSONObject(table(e.kind)).put(e.id, e.body)
            }
        }
        val prior = images.filter { PATH in it.files && it.chats.mapValues { e -> e.value.value } == kept }
            .map { it.files.getValue(PATH) }.minByOrNull { it.sha256 }
        return Merged(if (prior != null) DeltaMerge.Blob(ref=prior) else DeltaMerge.Blob(bytes=DeltaFormat.canonical(output)), versions, discarded)
    }
}
