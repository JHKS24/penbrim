package kr.penlens.context

import kr.penlens.sync.DeltaChats
import kr.penlens.sync.DeltaFormat
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import kr.penlens.error.ErrorCode
import kr.penlens.error.requireCoded

internal object ConversationWire {
    const val NAME = "penlens-conversations-v1.json"

    fun stable(space: ConversationSpace): ConversationSpace {
        val ids = HashSet<String>()
        val conversations = space.conversations.mapIndexed { index, chat ->
            val repeats = HashMap<String, Int>()
            val turns = chat.turns.mapIndexed { position, turn ->
                val id = if (turn.id.isNotEmpty() && ids.add(turn.id)) turn.id else {
                    val seed = listOf(chat.id, turn.question, turn.answer, turn.context, turn.chain).joinToString("\u0000")
                    val occurrence = repeats.getOrDefault(seed, 0)
                    repeats[seed] = occurrence + 1
                    val digest = MessageDigest.getInstance("SHA-256").digest("$seed\u0000$occurrence".toByteArray())
                    ("legacy-" + digest.joinToString("") { "%02x".format(it) }).also(ids::add)
                }
                turn.copy(id = id, order = turn.order ?: position.toLong())
            }
            chat.copy(turns = turns, order = chat.order ?: if (chat.id == "first") 0 else (space.conversations.size - index).toLong())
        }
        return space.copy(conversations = conversations, memories = space.memories.mapIndexed { i, m -> m.copy(order = m.order ?: i.toLong()) })
    }

    fun encode(stable: ConversationSpace): ByteArray {
        val threads = JSONObject()
        val turns = JSONObject()
        for (chat in stable.conversations) {
            threads.put(chat.id, JSONObject().put("name", chat.name).put("history", chat.includePriorTurns).put("order", chat.order).put("openaiConversation", chat.openaiConversation).put("openaiMaterial", chat.openaiMaterial))
            for (turn in chat.turns) {
                turns.put(turn.id, metadata(JSONObject().put("thread", chat.id).put("order", turn.order)
                    .put("q", turn.question).put("a", turn.answer).put("c", turn.context).put("r", turn.chain)
                    .put("p", turn.pdf).put("m", turn.by), turn))
            }
        }
        val memos = JSONObject()
        for (m in stable.memories) memos.put(m.id, JSONObject().put("text", m.text).put("on", m.included).put("order", m.order))
        return DeltaFormat.canonical(JSONObject().put("version", 1).put("threads", threads).put("turns", turns).put("memos", memos))
    }

    fun metadata(row: JSONObject, turn: Turn, displayLimit: Int = 120): JSONObject = row.put("pageSlot", turn.pageSlot)
        .put("tutorKind", turn.tutorKind).put("tutorSessionId", turn.tutorSessionId)
        .put("createdAt", turn.createdAt).put("status", turn.status).put("error", turn.error)
        .put("replyTo", turn.replyTo).put("revisionOf", turn.revisionOf).put("sourceNoteId", turn.sourceNoteId).also { r ->
            val saved = turn.preservedAtt
            val files = turn.files.filter { ConversationFiles.valid(it) && saved?.names?.contains(it.file) != true }
            if (files.isNotEmpty()) {
                val start = saved?.raw?.substringBeforeLast(']')?.plus(",") ?: "["
                r.put("att", files.joinToString(",", start, "]") {
                    DeltaChats.canonical(JSONObject().put("f", it.file).put("k", it.kind).put("n", ConversationFiles.display(it.name, displayLimit)))
                })
            } else if (saved != null) r.put("att", saved.raw)
            turn.usage?.let { u ->
                r.put("uModel", u.model).put("uIn", u.input).put("uCached", u.cached).put("uOut", u.output)
                if (u.plan) r.put("uPlan", true)
            }
        }

    fun attachments(raw: String): JSONArray? = try { JSONArray(raw) } catch (_: org.json.JSONException) { null }

    fun turn(row: JSONObject, id: String, order: Long?): Turn {
        val raw = row.opt("att") as? String
        val entries = raw?.let(::attachments)
        val files = entries?.let { array ->
            (0 until array.length()).mapNotNull { i ->
                val value = array.optJSONObject(i) ?: return@mapNotNull null
                val file = value.opt("f") as? String ?: return@mapNotNull null
                val name = ConversationFiles.display(value.opt("n") as? String ?: file, 1000)
                TurnFile(value.optString("k"), name, file).takeIf(ConversationFiles::valid)
            }.distinctBy { it.file }
        }.orEmpty()
        val saved = if (raw == null || entries?.length() == files.size) null else PreservedAtt(raw,
            entries?.let { array -> (0 until array.length()).mapNotNullTo(mutableSetOf()) { array.optJSONObject(it)?.opt("f") as? String } }.orEmpty())
        return Turn(row.getString("q"), row.getString("a"),
            row.optString("c"), row.optString("r"), row.optString("p"), row.optString("m"), id, order,
            row.optInt("pageSlot").takeIf { row.has("pageSlot") }, row.optLong("createdAt").takeIf { row.has("createdAt") },
            row.opt("status") as? String, row.opt("error") as? String, row.opt("replyTo") as? String, row.opt("revisionOf") as? String, row.opt("sourceNoteId") as? String,
            usage(row), row.opt("tutorKind") as? String, row.opt("tutorSessionId") as? String, files, saved)
    }

    private fun usage(row: JSONObject): kr.penlens.provider.TurnUsage? {
        if (!row.has("uIn") && !row.has("uOut")) return null
        val input = row.optLong("uIn").coerceAtLeast(0); val output = row.optLong("uOut").coerceAtLeast(0)
        return kr.penlens.provider.TurnUsage(row.optString("uModel").take(200), input,
            row.optLong("uCached").coerceIn(0, input), output, row.optBoolean("uPlan"))
    }

    fun decode(bytes: ByteArray, active: String?): ConversationSpace {
        val value = JSONObject(bytes.toString(Charsets.UTF_8))
        requireCoded(value.getInt("version") == 1, ErrorCode.CHT_089)
        val turns = mutableMapOf<String, MutableList<Turn>>()
        val rows = value.getJSONObject("turns")
        for (id in rows.keys()) {
            val row = rows.getJSONObject(id)
            turns.getOrPut(row.getString("thread")) { mutableListOf() }.add(turn(row, id, row.getLong("order")))
        }
        val threads = value.getJSONObject("threads")
        val chats = (threads.keys().asSequence().toSet() + turns.keys).map { id ->
            val row = threads.optJSONObject(id)
            Conversation(id, row?.getString("name") ?: "복구된 대화", row?.getBoolean("history") ?: false,
                turns[id].orEmpty().sortedWith(compareBy<Turn> { it.order }.thenBy { it.id }), row?.getLong("order") ?: 0L, row?.opt("openaiConversation") as? String, row?.opt("openaiMaterial") as? String)
        }.sortedWith(compareByDescending<Conversation> { it.order }.thenBy { it.id })
            .ifEmpty { listOf(Conversation("first", "기본 대화", true, emptyList(), 0)) }
        val notes = value.getJSONObject("memos")
        val memos = notes.keys().asSequence().map { id ->
            val row = notes.getJSONObject(id)
            Memory(id, row.getString("text"), row.getBoolean("on"), row.getLong("order"))
        }.sortedWith(compareBy<Memory> { it.order }.thenBy { it.id }).toList()
        return ConversationSpace(active?.takeIf { wanted -> chats.any { it.id == wanted } } ?: chats.firstOrNull { it.turns.isNotEmpty() }?.id ?: chats.first().id, chats, memos)
    }
}
