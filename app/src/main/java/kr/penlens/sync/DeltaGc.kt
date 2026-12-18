package kr.penlens.sync

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal class DeltaGc(private val folder: RemoteFolder, private val store: DeltaStore, private val format: DeltaFormat.Format,
                       private val now: () -> Long = System::currentTimeMillis) {
    data class Mark(val name: String, val hash: String, val size: Long, val notBefore: Long)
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
    fun collect(rows: List<DeltaFormat.Row>, legacy: List<DeltaFormat.Manifest>, inventory: List<RemoteFolder.ObjectInfo>) {
        val idle = store.directory.resolve("gc-not-collector")
        if (idle.isFile && now() - (idle.readText().toLongOrNull() ?: 0) in 0 until 86400000) return
        val last = store.directory.resolve("gc-last")
        if (last.isFile && now() - (last.readText().toLongOrNull() ?: 0) < 86400000 && marks.none { it.notBefore <= now() }) return
        if (!SyncCapabilities.collects(folder.capabilityFolder(), store, format.owner, now())) {
            DeltaStore.atomic(idle, now().toString().toByteArray()); return
        }
        idle.delete()
        val sealedMode = folder.remoteName(DeltaFormat.FORMAT).startsWith("penlens-e1-")
        val fresh = (folder.objects(true) ?: return).filter { it.name.startsWith("penlens-e1-") == sealedMode }
        val oldRows = inventory.filter { it.properties["plType"] == "row-v2" || DeltaFormat.rowPattern.matches(it.name) }.associate { it.id to it.tag }
        if (fresh.any { (it.properties["plType"] == "row-v2" || DeltaFormat.rowPattern.matches(it.name)) && oldRows[it.id] != it.tag && rows.none { row -> folder.remoteName(row.name) == it.name } }) return
        refresh()
        val named = marks.mapTo(HashSet()) { folder.remoteName(it.name) }
        val weekAgo = now() - MARK_KEEP_MS
        for (item in fresh) {
            val mark = item.properties["plType"] == "gc-mark-v2" || DeltaFormat.markPattern.matches(item.name)
            val made = runCatching { java.time.Instant.parse(item.created).toEpochMilli() }.getOrNull() ?: continue
            if (mark && item.name !in named && made < weekAgo) SyncGate.attempt { folder.deleteObject(item) }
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
        for (mark in marks.filter { it.notBefore <= now() }) {
            val all = marked.getValue(mark.name).filter { it.name !in roots }
            var complete = true
            for (item in all.filter { it.properties["plType"] != "chunk-v2" })
                if (!SyncGate.attempt { folder.deleteObject(item) }.getOrDefault(false)) complete = false
            if (complete) for (item in all.filter { it.properties["plType"] == "chunk-v2" })
                if (!SyncGate.attempt { folder.deleteObject(item) }.getOrDefault(false)) complete = false
            if (complete) finished += mark.name
        }
        if (finished.isNotEmpty()) {
            if (folder.putIndex(DeltaFormat.GC, state(generation, marks.filter { it.name !in finished }), tag) == 412) throw CloudNotebooks.Contention()
            refresh()
        }
        if (last.isFile && now() - (last.readText().toLongOrNull() ?: 0) < 86400000) return
        val candidates = fresh.filter { item -> item.name !in roots && marked.values.none { set -> set.any { it.id == item.id && it.tag == item.tag } } &&
            (DeltaFormat.chunkPattern.matches(item.name) || DeltaFormat.manifestPattern.matches(item.name) || DeltaFormat.rowPattern.matches(item.name) ||
                item.properties["plType"] in setOf("chunk-v2", "manifest-v2", "row-v2")) }
        val verified = candidates.map { item ->
            val type: String
            if (DeltaFormat.rowPattern.matches(item.name) || item.properties["plType"] == "row-v2") {
                val row = DeltaFormat.row(folder.getObject(item, DeltaFormat.MAX_ROW).data)
                if (folder.remoteName(row.name) != item.name) DeltaFormat.bad(); type = "row-v2"
            } else {
                val plain = store.directory.resolve("gc-verify.part")
                folder.downloadObject(item, plain, DeltaFormat.MAX_FILE)
                val manifest = DeltaFormat.manifestPattern.matches(item.name) || item.properties["plType"] == "manifest-v2"
                if (manifest) { if (plain.length() > DeltaFormat.MAX_MANIFEST) DeltaFormat.bad(); DeltaFormat.manifest(plain.readBytes()) }
                val gen = item.properties["plGen"]?.toIntOrNull() ?: (DeltaFormat.chunkPattern.matchEntire(item.name) ?: DeltaFormat.manifestPattern.matchEntire(item.name))?.groupValues?.get(1)?.toIntOrNull() ?: DeltaFormat.bad()
                val ref = DeltaStore.reference(DeltaFormat.hash(plain), plain.length(), gen, manifest)
                if (folder.remoteName(ref.name) != item.name) DeltaFormat.bad()
                plain.delete()
                type = if (manifest) "manifest-v2" else "chunk-v2"
            }
            item.copy(properties = mapOf("plType" to type))
        }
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
    }

    private companion object {
        const val MARK_KEEP_MS = 7L * 86_400_000L
    }
}
