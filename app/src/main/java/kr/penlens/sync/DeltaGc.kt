package kr.penlens.sync

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONException
import java.io.File
import java.nio.charset.CharacterCodingException
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode
import kr.penlens.error.ErrorLog
import kr.penlens.error.ErrorText

internal class DeltaGc(private val folder: RemoteFolder, private val store: DeltaStore, private val format: DeltaFormat.Format,
                       private val now: () -> Long = System::currentTimeMillis) {
    data class Mark(val name: String, val hash: String, val size: Long, val notBefore: Long)
    private data class Seen(val tag: String, val name: String, val size: Long, val type: String)
    var generation = 1
        private set
    private var tag: String? = null
    private var checked = 0L
    private var marks = emptyList<Mark>()
    private val marked = linkedMapOf<String, List<RemoteFolder.ObjectInfo>>()
    fun refreshIfOld() { if (now() - checked >= 60_000) refresh() }
    fun refresh() {
        val reply = folder.get(DeltaFormat.GC, DeltaFormat.MAX_CONTROL)
        tag = reply.tag
        if (reply.code == 404) { generation = 1; marks = emptyList(); marked.clear(); checked = now(); return }
        val o = DeltaFormat.parse(reply.data, DeltaFormat.MAX_CONTROL)
        if (o.getInt("version") != 2) DeltaFormat.bad()
        generation = DeltaFormat.integer(o.get("generation"), 1, Int.MAX_VALUE.toLong()).toInt()
        val a = o.getJSONArray("marks")
        marks = List(a.length()) { i -> val m = a.getJSONObject(i)
            val name = m.getString("name"); val hash = m.getString("sha256")
            if (DeltaFormat.markPattern.matchEntire(name)?.groupValues?.get(1) != hash) DeltaFormat.bad()
            Mark(name, hash, DeltaFormat.integer(m.get("size"), 0, 4L shl 20), DeltaFormat.integer(m.get("notBefore")))
        }
        marked.clear()
        for (mark in marks) {
            val replyMark = folder.get(mark.name, mark.size)
            if (replyMark.code != 200 || replyMark.data.size.toLong() != mark.size || DeltaFormat.hash(replyMark.data) != mark.hash) DeltaFormat.bad()
            val oMark = DeltaFormat.parse(replyMark.data, 4L shl 20)
            if (oMark.getInt("version") != 2 || oMark.getInt("generation") >= generation) DeltaFormat.bad()
            val candidates = oMark.getJSONArray("objects"); if (candidates.length() > 10000) DeltaFormat.bad()
            marked[mark.name] = List(candidates.length()) { i -> val f = candidates.getJSONObject(i)
                RemoteFolder.ObjectInfo(f.getString("name"), f.getString("id"), f.optString("tag").takeIf { it.isNotEmpty() },
                    DeltaFormat.integer(f.get("size"), 0, SyncCrypto.sealedSize(DeltaFormat.MAX_FILE)), properties = mapOf("plType" to f.getString("type")))
            }
        }
        checked = now()
    }
    fun marked(logical: String): Boolean = marked.values.any { list -> list.any { it.name == folder.remoteName(logical) } }
    private fun state(next: Int, list: List<Mark>): ByteArray = DeltaFormat.canonical(JSONObject().put("version", 2).put("generation", next)
        .put("marks", JSONArray(list.map { m -> JSONObject().put("name", m.name).put("sha256", m.hash).put("size", m.size).put("notBefore", m.notBefore) })))
    fun collect(rows: List<DeltaFormat.Row>, legacy: List<DeltaFormat.Manifest>, inventory: List<RemoteFolder.ObjectInfo>, busy: () -> Unit = {}): Boolean {
        val idle = store.directory.resolve("gc-not-collector")
        if (idle.isFile && now() - (idle.readText().toLongOrNull() ?: 0) in 0 until 86400000) return false
        val last = store.directory.resolve("gc-last")
        if (last.isFile && now() - (last.readText().toLongOrNull() ?: 0) < 86400000 && marks.none { it.notBefore <= now() }) return false
        if (!SyncCapabilities.collects(folder.capabilityFolder(), store, format.owner, now())) {
            DeltaStore.atomic(idle, now().toString().toByteArray()); return false
        }
        idle.delete()
        var announced = false
        fun working() { if (!announced) { announced = true; busy() } }
        val sealedMode = folder.remoteName(DeltaFormat.FORMAT).startsWith("penlens-e1-")
        val listed = folder.objects(true) ?: return false
        val present = listed.mapTo(HashSet()) { it.id }
        val fresh = listed.filter { it.name.startsWith("penlens-e1-") == sealedMode }
        val oldRows = inventory.filter { it.properties["plType"] == "row-v2" || DeltaFormat.rowPattern.matches(it.name) }.associate { it.id to it.tag }
        if (fresh.any { (it.properties["plType"] == "row-v2" || DeltaFormat.rowPattern.matches(it.name)) && oldRows[it.id] != it.tag && rows.none { row -> folder.remoteName(row.name) == it.name } }) return false
        refresh()
        val named = marks.mapTo(HashSet()) { folder.remoteName(it.name) }
        val weekAgo = now() - MARK_KEEP_MS
        for (item in fresh) {
            val mark = item.properties["plType"] == "gc-mark-v2" || DeltaFormat.markPattern.matches(item.name)
            val made = runCatching { java.time.Instant.parse(item.created).toEpochMilli() }.getOrNull() ?: continue
            if (mark && item.name !in named && made < weekAgo) { working(); SyncGate.attempt { folder.deleteObject(item) } }
        }
        store.outbox.listFiles().orEmpty().filter { DeltaFormat.markPattern.matches(it.name) && it.lastModified() < weekAgo }.forEach { it.delete() }
        val roots = linkedSetOf<String>()
        AIShareFormat.names.forEach { roots += folder.remoteName(it) }
        fun live(m: DeltaFormat.Manifest) { m.files.forEach { roots += folder.remoteName(it.ref.name) } }
        rows.forEach { row ->
            roots += folder.remoteName(row.name)
            if (!row.deleted && rows.none { it.id == row.id && it.deleted && DeltaFormat.covers(it.clock, row.clock) }) {
                roots += folder.remoteName(row.manifest!!.name)
                val m = store.manifest(row.manifest, folder)
                if (m.clock != row.clock || m.id != row.id) DeltaFormat.bad()
                live(m)
            }
        }
        legacy.forEach(::live)
        format.legacy?.let { roots += folder.remoteName(it.catalog.name); it.deletions?.let { r -> roots += folder.remoteName(r.name) } }
        val finished = mutableSetOf<String>()
        val deleteStart = now()
        var stopped = false
        val gone = HashSet<String>()
        fun remove(items: List<RemoteFolder.ObjectInfo>): Boolean {
            var complete = true
            for (item in items) {
                if (item.id !in present) { gone += item.id; continue }
                if (now() - deleteStart >= DELETE_BUDGET_MS) { stopped = true; return false }
                working()
                if (SyncGate.attempt { folder.deleteObject(item) }.getOrDefault(false)) gone += item.id else complete = false
            }
            return complete
        }
        for (mark in marks.filter { it.notBefore <= now() }) {
            if (stopped) break
            val all = marked.getValue(mark.name).filter { it.name !in roots }
            if (remove(all.filter { it.properties["plType"] != "chunk-v2" }) && remove(all.filter { it.properties["plType"] == "chunk-v2" }))
                finished += mark.name
        }
        if (finished.isNotEmpty()) {
            if (folder.putIndex(DeltaFormat.GC, state(generation, marks.filter { it.name !in finished }), tag) == 412) throw CloudNotebooks.Contention()
            refresh()
        }
        if (stopped) return true
        if (last.isFile && now() - (last.readText().toLongOrNull() ?: 0) < 86400000) return false
        val candidates = fresh.filter { item -> item.id !in gone && item.name !in roots && marked.values.none { set -> set.any { it.id == item.id && it.tag == item.tag } } &&
            (DeltaFormat.chunkPattern.matches(item.name) || DeltaFormat.manifestPattern.matches(item.name) || DeltaFormat.rowPattern.matches(item.name) ||
                item.properties["plType"] in setOf("chunk-v2", "manifest-v2", "row-v2")) }
            .sortedWith(compareBy({ TYPES.indexOf(kind(it)) }, { it.size }, { it.id }))
        val record = store.directory.resolve("gc-verified")
        val known = readVerified(record).toMutableMap()
        val current = candidates.associateBy { it.id }
        fun matches(item: RemoteFolder.ObjectInfo?, seen: Seen) = item != null && item.tag == seen.tag && item.name == seen.name && item.size == seen.size
        fun save() = DeltaStore.atomic(record, DeltaFormat.canonical(JSONObject().put("version", VERIFIED_VERSION).put("objects", JSONArray(
            known.filter { (id, seen) -> matches(current[id], seen) }.map { (id, seen) ->
                JSONObject().put("id", id).put("tag", seen.tag).put("name", seen.name).put("size", seen.size).put("type", seen.type) }))))
        val verified = mutableListOf<RemoteFolder.ObjectInfo>()
        var added = 0
        var left = false
        val verifyStart = now()
        try {
            for (item in candidates) {
                val type = kind(item)
                val tag = item.tag?.takeIf { it.isNotEmpty() }
                val seen = known[item.id]?.takeIf { tag != null && matches(item, it) }
                if (seen?.type == BAD) continue
                if (seen?.type == type) { verified += item.copy(properties = mapOf("plType" to type)); continue }
                if (added > 0 && now() - verifyStart >= VERIFY_BUDGET_MS) { left = true; continue }
                working()
                val sound = verify(item, type)
                if (tag != null) known[item.id] = Seen(tag, item.name, item.size, if (sound) type else BAD) else known.remove(item.id)
                if (sound) verified += item.copy(properties = mapOf("plType" to type))
                if (++added % 100 == 0) save()
            }
        } finally {
            if (added > 0 || record.isFile) ErrorLog.attempt("DeltaGc.verified") { save() }
        }
        if (left) return true
        if (verified.isNotEmpty()) {
            if (generation == Int.MAX_VALUE) DeltaFormat.bad()
            val pending = mutableListOf<Mark>()
            for (batch in verified.chunked(5000)) {
                val bytes = DeltaFormat.canonical(JSONObject().put("version", 2).put("generation", generation).put("createdAt", now())
                    .put("objects", JSONArray(batch.map { f -> JSONObject().put("name", f.name).put("id", f.id).put("tag", f.tag ?: "")
                        .put("size", f.size).put("type", f.properties.getValue("plType")) })))
                if (bytes.size > (4 shl 20)) DeltaFormat.bad()
                val hash = DeltaFormat.hash(bytes); val name = "penlens-gc-mark-v2-$hash.json"
                val file = store.outbox.resolve(name); DeltaStore.atomic(file, bytes)
                val code = folder.putObject(name, file, mapOf("plType" to "gc-mark-v2"), store.outbox.resolve("$name.upload"))
                if (code !in listOf(200, 201, 204, 412)) throw CodedIOException(ErrorCode.BAK_545)
                file.delete()
                pending += Mark(name, hash, bytes.size.toLong(), now() + 48L * 3600000)
            }
            if (folder.putIndex(DeltaFormat.GC, state(generation + 1, marks + pending), tag) == 412) throw CloudNotebooks.Contention()
            refresh()
        }
        DeltaStore.atomic(last, now().toString().toByteArray())
        known.values.removeAll { it.type != BAD }
        if (known.any { (id, seen) -> matches(current[id], seen) }) ErrorLog.attempt("DeltaGc.verified") { save() } else record.delete()
        return false
    }
    private fun kind(item: RemoteFolder.ObjectInfo): String = when {
        DeltaFormat.rowPattern.matches(item.name) || item.properties["plType"] == "row-v2" -> "row-v2"
        DeltaFormat.manifestPattern.matches(item.name) || item.properties["plType"] == "manifest-v2" -> "manifest-v2"
        else -> "chunk-v2"
    }
    private fun verify(item: RemoteFolder.ObjectInfo, type: String): Boolean {
        if (type == "row-v2") {
            val data = skip(::capped) { folder.getObject(item, DeltaFormat.MAX_ROW).data } ?: return false
            return skip(::malformed) { if (folder.remoteName(DeltaFormat.row(data).name) != item.name) DeltaFormat.bad(); true } == true
        }
        val plain = store.directory.resolve("gc-verify.part")
        try {
            skip(::capped) { folder.downloadObject(item, plain, DeltaFormat.MAX_FILE) } ?: return false
            val manifest = type == "manifest-v2"
            return skip(::malformed) {
                if (manifest) { if (plain.length() > DeltaFormat.MAX_MANIFEST) DeltaFormat.bad(); DeltaFormat.manifest(plain.readBytes()) }
                val gen = item.properties["plGen"]?.toIntOrNull() ?: (DeltaFormat.chunkPattern.matchEntire(item.name) ?: DeltaFormat.manifestPattern.matchEntire(item.name))?.groupValues?.get(1)?.toIntOrNull() ?: DeltaFormat.bad()
                val ref = DeltaStore.reference(DeltaFormat.hash(plain), plain.length(), gen, manifest)
                if (folder.remoteName(ref.name) != item.name) DeltaFormat.bad()
                true
            } == true
        } finally { plain.delete() }
    }
    private fun capped(error: Exception) = ErrorText.code(error) == ErrorCode.DRV_545
    private fun malformed(error: Exception) = ErrorText.code(error) == ErrorCode.BAK_544 || error is JSONException || error is CharacterCodingException
    private inline fun <T> skip(accept: (Exception) -> Boolean, block: () -> T): T? = try { block() } catch (error: Exception) {
        if (!accept(error)) throw error
        ErrorLog.swallowed(error, "DeltaGc.verify")
        null
    }
    private fun readVerified(file: File): Map<String, Seen> {
        if (!file.isFile) return emptyMap()
        return try {
            val o = DeltaFormat.parse(file.readBytes(), VERIFIED_MAX)
            if (o.getInt("version") != VERIFIED_VERSION) { file.delete(); return emptyMap() }
            val a = o.getJSONArray("objects")
            (0 until a.length()).associate { i ->
                val e = a.getJSONObject(i)
                val type = e.getString("type")
                val tag = e.getString("tag")
                if (type !in TYPES && type != BAD || tag.isEmpty()) DeltaFormat.bad()
                e.getString("id") to Seen(tag, e.getString("name"), DeltaFormat.integer(e.get("size"), 0, Long.MAX_VALUE), type)
            }
        } catch (error: Exception) {
            ErrorLog.swallowed(error, "DeltaGc.readVerified")
            file.delete()
            emptyMap()
        }
    }

    private companion object {
        const val MARK_KEEP_MS = 7L * 86_400_000L
        const val VERIFY_BUDGET_MS = 20_000L
        const val DELETE_BUDGET_MS = 20_000L
        const val VERIFIED_MAX = 64L shl 20
        const val VERIFIED_VERSION = 2
        const val BAD = "bad"
        val TYPES = listOf("row-v2", "manifest-v2", "chunk-v2")
    }
}
