package kr.penlens.sync

import kr.penlens.context.ConversationFiles
import kr.penlens.context.ConversationWire
import kr.penlens.storage.RecordingNames
import kr.penlens.storage.PdfPageSources
import org.json.JSONArray
import org.json.JSONObject

internal object DeltaMerge {
    private const val PDF_PAGES = "attach/${PdfPageSources.NAME}"
    const val ORDER = "attach/penlens-page-order-v1.json"
    const val HIDDEN = "attach/penlens-page-hidden-v1.json"
    const val NAMES = "attach/penlens-recordings-v1.json"
    const val DELETED = "attach/penlens-recording-deletions-v1.json"
    private val paper = setOf("attach/penlens-note-size-v1.txt", "attach/penlens-note-paper-v1.txt", "attach/penlens-note-color-v1.txt")
    private val pageFile = Regex("attach/penlens-page-(text|image)-v1-([0-9]+)-.*")
    data class Image(val manifest: DeltaFormat.Manifest, val read: (DeltaFormat.Ref) -> ByteArray) {
        val files = manifest.byPath
        val pdfSources by lazy { bytes(PDF_PAGES)?.let(PdfPageSources::decode).orEmpty() }
        val tutor by lazy { bytes(DeltaTutors.PATH)?.let(DeltaTutors::read).orEmpty() }
        val chats by lazy { files[DeltaChats.PATH]?.let { DeltaChats.read(read(it)) }.orEmpty() }
        fun bytes(path: String): ByteArray? = files[path]?.let { if (it.size > 16L * 1024 * 1024) DeltaFormat.bad(); read(it) }
        val meta: JSONObject by lazy {
            val o = DeltaFormat.parse(bytes("notebook.json") ?: DeltaFormat.bad(), 65536)
            val name = DeltaFormat.string(o.get("name")); val folder = DeltaFormat.string(o.get("folder"))
            if (DeltaFormat.integer(o.get("version")) != 1L || o.get("id") != manifest.id ||
                DeltaFormat.integer(o.get("pages"), 1, 5000).toInt() != manifest.slots.size ||
                o.get("kind") !in setOf("PDF", "NOTE") || (o.get("kind") == "PDF") != files.containsKey("source.pdf") ||
                name.isBlank() || name.length > 512 || folder.length > 256 || (folder.isNotEmpty() && folder.isBlank()) ||
                (name + folder).any { it.isISOControl() }) DeltaFormat.bad()
            o
        }
        val order: List<Int> by lazy {
            val p = manifest.slots.size
            bytes(ORDER)?.let { bytes ->
                val o = DeltaFormat.parse(bytes, 96L * 1024)
                if (DeltaFormat.integer(o.get("version")) != 1L) DeltaFormat.bad()
                val a = o.getJSONArray("slots"); val value = List(a.length()) { DeltaFormat.integer(a.get(it), 0, 4999).toInt() }
                if (value.sorted() != (0 until p).toList()) DeltaFormat.bad()
                value
            } ?: (0 until p).toList()
        }
        val hidden: Set<Int> by lazy {
            bytes(HIDDEN)?.let { bytes ->
                val o = DeltaFormat.parse(bytes, 96L * 1024); val a = o.getJSONArray("slots")
                List(a.length()) { DeltaFormat.integer(a.get(it), 0, (manifest.slots.size - 1).toLong()).toInt() }.toSet()
            } ?: emptySet()
        }
        val recordings: RecordingNames.Index by lazy {
            bytes(NAMES)?.let(RecordingNames::parse) ?: run {
                val audio = files.keys.filter { it.startsWith("audio/") }.sortedBy { it.substringAfter('/').substringBefore('.').toLong() }
                RecordingNames.Index(audio.size + 1, audio.mapIndexed { i, path ->
                    val name = path.substringAfter('/')
                    val legacy = files.keys.filter { it.matches(Regex("attach/[0-9]{10,19}-${Regex.escape(name.removeSuffix(".m4a"))}-전사[.]txt")) }
                        .map { RecordingNames.Link(it.substringAfter('/'), "openai", it.substringAfter('/').substringBefore('-').toLong()) }
                    RecordingNames.Row(name, i + 1, null, legacy)
                })
            }
        }
        val deleted: Set<String> by lazy {
            bytes(DELETED)?.let { bytes ->
                val o = DeltaFormat.parse(bytes, RecordingNames.MAX_BYTES.toLong())
                if (DeltaFormat.integer(o.get("version")) != 1L) DeltaFormat.bad()
                val a = o.getJSONArray("recordings"); if (a.length() > 30000) DeltaFormat.bad()
                List(a.length()) { DeltaFormat.string(a.get(it)).also { n -> if (!RecordingNames.recording(n)) DeltaFormat.bad() } }.toSet()
            } ?: emptySet()
        }
    }
    data class Group(val version: DeltaClock, val value: String, val files: Set<String>, val source: Image)
    data class Blob(val ref: DeltaFormat.Ref? = null, val bytes: ByteArray? = null)
    data class Draft(val id: String, val clock: DeltaClock, val files: Map<String, Blob>, val slots: List<DeltaFormat.Slot>,
                     val revisions: Map<String, DeltaClock>) {
        fun manifest(intern: (ByteArray) -> DeltaFormat.Ref): DeltaFormat.Manifest = DeltaFormat.Manifest(id, clock,
            files.map { (p, blob) -> DeltaFormat.FileRef(p, blob.ref ?: intern(blob.bytes!!)) }.sortedWith(compareBy(DeltaFormat.utf8Order) { it.path }), slots, revisions)
    }
    sealed interface Result {
        data class Merged(val draft: Draft) : Result
        data class Conflict(val groups: Set<String>) : Result
    }
    fun fingerprint(files: Map<String, DeltaFormat.Ref>, paths: Iterable<String>): String = paths.sortedWith(DeltaFormat.utf8Order)
        .joinToString("\n") { path -> files[path]?.let { "$path\u0000${it.sha256}\u0000${it.size}" } ?: "$path\u0000-" }
    private fun value(value: Any?) = DeltaFormat.canonical(value).toString(Charsets.UTF_8)
    fun groups(image: Image, initial: DeltaClock? = null): Map<String, Group> {
        val m = image.manifest; val used = mutableSetOf("notebook.json", ORDER, HIDDEN, NAMES, DELETED)
        val result = linkedMapOf<String, Group>()
        fun put(key: String, data: String, paths: Set<String>, version: DeltaClock? = null) {
            used += paths
            result[key] = Group(version ?: m.revisions[key] ?: initial ?: DeltaFormat.bad(), data, paths, image)
        }
        put("meta/name", value(image.meta.getString("name")), emptySet())
        put("meta/folder", value(image.meta.getString("folder")), emptySet())
        put("layout", value(JSONObject().put("kind", image.meta.get("kind")).put("pages", m.slots.size)
            .put("births", JSONArray(m.slots.map { it.birth })).put("order", JSONArray(image.order))) + fingerprint(image.files, listOf("source.pdf")),
            setOfNotNull("source.pdf".takeIf { it in image.files }))
        for (slot in m.slots) {
            val paths = image.files.keys.filterTo(linkedSetOf()) { path -> path == "ink/${slot.slot}.json" || pageFile.matchEntire(path)?.groupValues?.get(2)?.toInt() == slot.slot }
            put("slot/${slot.slot}", slot.birth + ":" + (slot.slot in image.hidden) + "\n" + fingerprint(image.files, paths), paths, slot.v)
        }
        put("paper", fingerprint(image.files, paper), paper.intersect(image.files.keys))
        val rows = image.recordings.recordings.associateBy { it.file }
        val recordings = rows.keys + image.deleted + image.files.keys.filter { it.startsWith("audio/") }.map { it.substringAfter('/') } +
            m.revisions.keys.filter { it.startsWith("recording/") }.map { it.substringAfter('/') }
        for (name in recordings) {
            val row = rows[name]
            val paths = (listOf("audio/$name") + row?.transcripts.orEmpty().map { "attach/${it.file}" }).filterTo(linkedSetOf()) { it in image.files }
            used += paths
            if (name in image.deleted || "audio/$name" !in image.files) put("recording/$name", "deleted", emptySet())
            else {
                val meta = JSONObject().put("title", row?.title ?: JSONObject.NULL).put("transcripts", JSONArray(row?.transcripts.orEmpty().sortedBy { it.file }
                    .map { JSONObject().put("file", it.file).put("engine", it.engine).put("at", it.at) }))
                put("recording/$name", value(meta) + "\n" + fingerprint(image.files, paths), paths)
            }
        }
        if (DeltaChats.PATH in image.files) {
            used += DeltaChats.PATH
            put(DeltaChats.CONTAINER, fingerprint(image.files, listOf(DeltaChats.PATH)), emptySet())
            for ((key, entity) in image.chats) {
                put(key, entity.value, emptySet(), m.revisions[key] ?: m.revisions[DeltaChats.CONTAINER] ?: initial)
            }
        }
        if (DeltaTutors.PATH in image.files) {
            used += DeltaTutors.PATH
            put(DeltaTutors.CONTAINER, fingerprint(image.files, listOf(DeltaTutors.PATH)), emptySet())
            val keep = DeltaFormat.parse(image.bytes(DeltaTutors.PATH)!!, DeltaFormat.MAX_FILE).opt("keep")
            put(DeltaTutors.KEEP, value(keep), emptySet(), m.revisions[DeltaTutors.KEEP] ?: m.revisions[DeltaTutors.CONTAINER] ?: initial)
            for ((key, entity) in image.tutor) put(key, entity.value, emptySet(), m.revisions[key] ?: m.revisions[DeltaTutors.CONTAINER] ?: initial)
        }
        for (path in image.files.keys - used) put("file/$path", fingerprint(image.files, listOf(path)), setOf(path))
        for (key in m.revisions.keys - result.keys) {
            if (DeltaTutors.isKey(key) && DeltaTutors.PATH !in image.files) continue
            if (!DeltaChats.isKey(key) || DeltaChats.PATH in image.files) put(key, "deleted", emptySet())
        }
        return result
    }
    fun version(before: Image?, current: Image, clock: DeltaClock, host: String, seq: Long): DeltaFormat.Manifest {
        val old = before?.let { groups(it) }.orEmpty(); val now = groups(current, mapOf(host to seq))
        val pdfChanged = before != null && (before.meta.get("kind") == "PDF" || current.meta.get("kind") == "PDF") && run {
            val prior = before.manifest.slots; val slots = current.manifest.slots
            val append = slots.size > prior.size &&
                prior.indices.all { prior[it].birth == slots[it].birth && before.pdfSources[it] == current.pdfSources[it] } &&
                (prior.size until slots.size).all { it in current.pdfSources }
            before.files["source.pdf"]?.sha256 != current.files["source.pdf"]?.sha256 || (slots.size != prior.size && !append)
        }
        val versions = (old.keys + now.keys).associateWith { key ->
            val prior = old[key]
            if (prior?.value == now[key]?.value && !(pdfChanged && (key == "layout" || key.startsWith("slot/"))) &&
                !(key == "layout" && before != null && before.hidden != current.hidden)) prior!!.version
            else prior?.version.orEmpty() + (host to seq)
        }
        return current.manifest.copy(clock = clock, slots = current.manifest.slots.map { it.copy(v = versions.getValue("slot/${it.slot}")) },
            revisions = versions.filterKeys { !it.startsWith("slot/") })
    }
    fun withDeletions(image: Image, deleted: Set<String>, clock: DeltaClock, intern: (ByteArray) -> DeltaFormat.Ref): DeltaFormat.Manifest {
        val union = image.deleted + deleted
        if (union.isEmpty()) return image.manifest
        val removed = image.recordings.recordings.filter { it.file in union }.flatMap { it.transcripts }.mapTo(mutableSetOf()) { "attach/${it.file}" }
        val files = image.files.filterKeys { path ->
            !(path.startsWith("audio/") && path.substringAfter('/') in union) && path !in removed &&
                Regex("attach/[0-9]{10,19}-([0-9]{10,19})-전사[.]txt").matchEntire(path)?.groupValues?.get(1)?.let { "$it.m4a" in union } != true
        }.toMutableMap()
        if (NAMES in files) files[NAMES] = intern(RecordingNames.encode(image.recordings.copy(recordings = image.recordings.recordings.filterNot { it.file in union })))
        files[DELETED] = intern(DeltaFormat.canonical(JSONObject().put("version",1).put("recordings",JSONArray(union.sorted()))))
        return image.manifest.copy(clock = DeltaFormat.join(listOf(image.manifest.clock, clock)),
            files = files.map { DeltaFormat.FileRef(it.key,it.value) }.sortedWith(compareBy(DeltaFormat.utf8Order) { it.path }),
            revisions = image.manifest.revisions + union.associate { "recording/$it" to clock })
    }
    fun merge(images: List<Image>): Result {
        require(images.isNotEmpty())
        if (images.map { it.manifest.id }.toSet().size != 1) DeltaFormat.bad()
        val all = images.map { groups(it) }
        val selected = linkedMapOf<String, Group>(); val conflicts = linkedSetOf<String>()
        for (key in all.flatMap { it.keys }.toSet().sortedWith(DeltaFormat.utf8Order)) {
            if (DeltaChats.isKey(key) || DeltaTutors.isKey(key)) continue
            val candidates = all.mapNotNull { it[key] }
            for (a in candidates) for (b in candidates) if (a.version == b.version && a.value != b.value) DeltaFormat.bad()
            val frontier = candidates.filter { a -> candidates.none { b -> DeltaFormat.before(a.version, b.version) } }
            if (frontier.map { it.value }.toSet().size > 1) conflicts += key
            else selected[key] = frontier.first().copy(version = DeltaFormat.join(frontier.map { it.version }))
        }
        if (conflicts.isNotEmpty()) return Result.Conflict(conflicts)
        val layout = selected.getValue("layout").source
        val slots = layout.manifest.slots.map { slot ->
            val group = selected.getValue("slot/${slot.slot}")
            val chosen = group.source.manifest.slots[slot.slot]
            if (slot.birth != chosen.birth) return Result.Conflict(setOf("layout", "slot/${slot.slot}"))
            chosen.copy(v = group.version)
        }
        val files = linkedMapOf<String, Blob>()
        selected.values.forEach { g -> g.files.forEach { path -> files[path] = Blob(ref = g.source.files.getValue(path)) } }
        fun aggregate(path: String, bytes: ByteArray?, same: (ByteArray) -> Boolean = { it.contentEquals(bytes) }) {
            if (bytes == null) return
            val prior = images.firstNotNullOfOrNull { image -> image.files[path]?.takeIf { same(image.bytes(path)!!) } }
            files[path] = if (prior != null) Blob(ref = prior) else Blob(bytes = bytes)
        }
        val name = selected.getValue("meta/name").source.meta.getString("name")
        val folder = selected.getValue("meta/folder").source.meta.getString("folder")
        val metadata = JSONObject().put("version", 1).put("id", layout.manifest.id).put("name", name).put("folder", folder)
            .put("kind", layout.meta.get("kind")).put("pages", slots.size)
        aggregate("notebook.json", DeltaFormat.canonical(metadata)) { DeltaFormat.canonical(DeltaFormat.parse(it, 65536)).contentEquals(DeltaFormat.canonical(metadata)) }
        if (images.any { ORDER in it.files } || layout.order != slots.indices.toList())
            aggregate(ORDER, DeltaFormat.canonical(JSONObject().put("version", 1).put("slots", JSONArray(layout.order))))
        val hidden = slots.filter { it.slot in selected.getValue("slot/${it.slot}").source.hidden }.map { it.slot }
        if (images.any { HIDDEN in it.files } || hidden.isNotEmpty())
            aggregate(HIDDEN, DeltaFormat.canonical(JSONObject().put("version", 1).put("slots", JSONArray(hidden))))
        val recordingGroups = selected.filterKeys { it.startsWith("recording/") }
        val deleted = recordingGroups.filterValues { it.value == "deleted" }.keys.map { it.substringAfter('/') }.sorted()
        val live = recordingGroups.filterValues { it.value != "deleted" }.map { (key, group) ->
            val name = key.substringAfter('/')
            group.source.recordings.recordings.firstOrNull { it.file == name } ?: DeltaFormat.bad()
        }.sortedWith(compareBy({ row -> images.flatMap { it.recordings.recordings }.filter { it.file == row.file }.minOf { it.number } }, { it.file.removeSuffix(".m4a").toLong() }))
        var next = maxOf(images.maxOf { it.recordings.next }, (images.flatMap { it.recordings.recordings }.maxOfOrNull { it.number } ?: 0) + 1)
        val used = mutableSetOf<Int>()
        val repaired = live.map { row ->
            val original = images.flatMap { it.recordings.recordings }.filter { it.file == row.file }.minOf { it.number }
            val number = if (used.add(original)) original else next++.also { if (it == Int.MAX_VALUE) DeltaFormat.bad(); used += it }
            row.copy(number = number)
        }.sortedBy { it.file.removeSuffix(".m4a").toLong() }
        if (images.any { NAMES in it.files } || repaired.isNotEmpty()) {
            val index = RecordingNames.Index(next, repaired)
            aggregate(NAMES, RecordingNames.encode(index)) { runCatching { RecordingNames.parse(it) == index }.getOrDefault(false) }
        }
        if (images.any { DELETED in it.files } || deleted.isNotEmpty())
            aggregate(DELETED, DeltaFormat.canonical(JSONObject().put("version", 1).put("recordings", JSONArray(deleted))))
        val tutor = DeltaTutors.merge(images, all)
        aggregate(DeltaTutors.PATH, tutor.bytes)
        val chat = DeltaChats.merge(images, all)
        chat.blob?.let { files[DeltaChats.PATH] = it }
        if (images.size > 1 && chat.discarded.isNotEmpty()) {
            val candidates = mutableMapOf<String, DeltaClock>()
            val shared = mutableSetOf<String>()
            branches@ for ((index, image) in images.withIndex()) for (turn in image.chats.values) {
                val raw = turn.body.opt("att") as? String ?: continue
                val rows = ConversationWire.attachments(raw)
                if (rows == null) { candidates.clear(); break@branches }
                for (i in 0 until rows.length()) {
                    val row = rows.optJSONObject(i) ?: continue
                    val name = row.opt("f") as? String ?: continue
                    val path = "attach/$name"
                    val key = "file/$path"
                    val branch = all[index]
                    if (turn in chat.discarded && ConversationFiles.owner(name, row.optString("k")) == turn.id &&
                        all.count { turn.key in it } == 1 &&
                        path in image.files && all.count { key in it } == 1 &&
                        branch[key]?.version == branch.getValue(turn.key).version) {
                        candidates[path] = chat.versions.getValue(turn.key)
                    } else shared += path
                }
            }
            for ((path, clock) in candidates) if (path !in shared) {
                files.remove(path)
                val key = "file/$path"
                selected[key] = selected.getValue(key).copy(version = clock)
            }
        }
        return Result.Merged(Draft(layout.manifest.id, DeltaFormat.join(images.map { it.manifest.clock }), files, slots,
            selected.filterKeys { !it.startsWith("slot/") }.mapValues { it.value.version } + chat.versions + tutor.versions))
    }
}
