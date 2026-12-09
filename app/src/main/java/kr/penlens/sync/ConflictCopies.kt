package kr.penlens.sync

import org.json.JSONObject

internal object ConflictCopies {
    data class Family(val origin: DeltaFormat.Manifest, val copies: List<DeltaFormat.Manifest>, val added: List<DeltaFormat.FileRef>)
    private data class Branch(val copy: DeltaFormat.Manifest, val clock: DeltaClock, val verifiedContent: Boolean)
    private val copyId = Regex("[0-9a-f]{8}-[0-9a-f]{4}-3[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
    fun candidate(id: String) = copyId.matches(id)

    private fun wireVariants(bytes: ByteArray): List<ByteArray> {
        val plain = bytes.toString(Charsets.UTF_8).replace("\\/", "/")
        return listOf(plain, plain.replace("/", "\\/")).distinct().map { it.toByteArray(Charsets.UTF_8) }
    }

    fun plan(books: Map<String, DeltaFormat.Manifest>, history: List<DeltaFormat.Row>, metadata: (String) -> JSONObject): List<Family> {
        val ids = books.keys.filter(::candidate).toSet()
        if (ids.isEmpty()) return emptyList()
        val known = history.filter { !it.deleted && it.id !in ids }.associateBy { DeltaFormat.conflictId(it.manifest!!.sha256) }
        val groups = mutableMapOf<String, MutableList<Branch>>()
        for (id in ids) {
            val copy = books.getValue(id)
            val row = known[id]
            val parents = if (row != null) listOfNotNull(books[row.id]) else books.values.filter { it.id !in ids }
            val layout = copy.revisions["layout"] ?: continue
            val historical = copy.revisions.filterKeys { !DeltaChats.isKey(it) } + ("meta/name" to layout)
            val clock = row?.clock ?: DeltaFormat.join(historical.values + copy.slots.map { it.v })
            for (parent in parents) {
                if (parent.slots.size != copy.slots.size || parent.byPath["source.pdf"]?.sha256 != copy.byPath["source.pdf"]?.sha256) continue
                val book = JSONObject(metadata(id).toString())
                val name = book.getString("name")
                if (!name.endsWith(" (클라우드 사본)")) continue
                book.put("id", parent.id).put("name", name.removeSuffix(" (클라우드 사본)"))
                val generations = copy.files.map { it.ref.generation }.toSet() + parent.byPath.getValue("notebook.json").generation
                val verified = wireVariants(DeltaFormat.canonical(book)).any { bytes ->
                    generations.any { generation ->
                        val ref = DeltaStore.reference(DeltaFormat.hash(bytes), bytes.size.toLong(), generation, false)
                        val files = copy.files.map { if (it.path == "notebook.json") it.copy(ref = ref) else it }
                        val original = copy.copy(id = parent.id, clock = clock, revisions = historical, files = files.filterNot { it.path == DeltaChats.PATH })
                        val versions = if (files.any { it.path == DeltaChats.PATH }) listOf(original, copy.copy(id = parent.id,
                            clock = DeltaFormat.join(copy.revisions.filterKeys { it != "meta/name" }.values + copy.slots.map { it.v }),
                            revisions = copy.revisions + ("meta/name" to layout), files = files)) else listOf(original)
                        versions.any { m -> (m.revisions.values + m.slots.map { it.v }).all { DeltaFormat.covers(m.clock,it) } &&
                            wireVariants(m.bytes()).any { DeltaFormat.conflictId(DeltaFormat.hash(it)) == id } }
                    }
                }
                if (row == null && !verified) continue
                groups.getOrPut(parent.id) { mutableListOf() } += Branch(copy, clock, verified)
                break
            }
        }
        return groups.mapNotNull { (origin, branches) ->
            val parent = books.getValue(origin)
            fun userFiles(m: DeltaFormat.Manifest) = m.files.filter { it.path != "notebook.json" && it.path != DeltaChats.PATH }.associate { it.path to it.ref.sha256 }
            val existing = userFiles(parent)
            if (branches.any { !it.verifiedContent && (userFiles(it.copy) != existing ||
                    metadata(it.copy.id).getString("name") != metadata(origin).getString("name") + " (클라우드 사본)") }) return@mapNotNull null
            val tips = branches.filter { a -> branches.none { b -> DeltaFormat.before(a.clock, b.clock) } }
            val ink = mutableMapOf<String, DeltaFormat.FileRef>()
            for (tip in tips) {
                val paths = userFiles(tip.copy)
                if ((existing.keys - paths.keys).any { it != "attach/penlens-recordings-v1.json" }) return@mapNotNull null
                for (file in tip.copy.files) {
                    if (file.path == "notebook.json" || file.path == DeltaChats.PATH || existing[file.path] == file.ref.sha256) continue
                    if (file.path in existing || !file.path.startsWith("ink/")) return@mapNotNull null
                    val slot = file.path.removePrefix("ink/").removeSuffix(".json").toInt()
                    val version = parent.slots[slot].v
                    if (!DeltaFormat.covers(tip.copy.clock, version) ||
                        version.any { (author, tick) -> tick > (tip.clock[author] ?: 1L) }) return@mapNotNull null
                    if (ink.put(file.path, file)?.ref?.sha256?.let { it != file.ref.sha256 } == true) return@mapNotNull null
                }
            }
            Family(parent, branches.map { it.copy }, ink.values.toList())
        }
    }
}

internal class ConflictArchive(context: android.content.Context, private val storage: kr.penlens.storage.LocalNotebooks) {
    private val copies = DeltaStore(context, storage, "conflict-recovery")
    private val chats = kr.penlens.context.ConversationStore(context)
    private val saved = copies.directory.resolve("saved")
    fun has(id: String) = saved.resolve(id).isFile
    fun keep(m: DeltaFormat.Manifest, source: DeltaStore, folder: RemoteFolder) {
        if (has(m.id)) return
        for (f in m.files) {
            val target = copies.directory.resolve("blobs/${f.ref.sha256}")
            if (!target.isFile && copies.intern(source.file(f.ref, folder), 1).sha256 != f.ref.sha256) DeltaFormat.bad()
        }
        val chat = chats.exportNoteHistory(m.id)?.let { copies.intern(it, 1) }
        val snapshot = if (chat == null || chat.sha256 == m.byPath[DeltaChats.PATH]?.sha256) m else m.copy(
            files = m.files.filterNot { it.path == DeltaChats.PATH } + DeltaFormat.FileRef(DeltaChats.PATH, chat),
            revisions = m.revisions + (DeltaChats.CONTAINER to m.clock))
        DeltaStore.atomic(saved.resolve(m.id), snapshot.bytes())
    }
    fun restore(id: String): kr.penlens.domain.Notebook {
        val m = DeltaFormat.manifest(saved.resolve(id).readBytes())
        val newID = java.util.UUID.randomUUID().toString()
        val meta = copies.image(m).meta
        meta.put("id", newID).put("name", meta.getString("name").take(490) + " (복구 전)")
        val ref = copies.intern(DeltaFormat.canonical(meta), 1)
        val restored = m.copy(id = newID, files = m.files.map { if (it.path == "notebook.json") it.copy(ref = ref) else it })
        copies.install(restored, null, null, null)
        return storage.notebooks().first { it.id == newID }
    }
}
