package kr.penlens.sync

import android.content.Context
import kr.penlens.domain.Notebook
import kr.penlens.storage.LocalNotebooks
import kr.penlens.storage.NotebookChanges
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode
import kr.penlens.error.line

internal class DeltaSync(private val context: Context, private val storage: LocalNotebooks,
                         val folder: RemoteFolder, val scope: String) {
    val store = DeltaStore(context, storage, scope, folder is EncryptedFolder)
    private val prefs = context.getSharedPreferences("cloud-notebooks-v1", Context.MODE_PRIVATE)
    private val away = DriveOnlyNotes(context)
    private val cache = store.directory.resolve("rows").apply { mkdirs() }
    private var objects = emptyList<RemoteFolder.ObjectInfo>()
    private lateinit var format: DeltaFormat.Format
    private lateinit var gc: DeltaGc
    private val rows = mutableListOf<DeltaFormat.Row>()
    private val refs = mutableMapOf<String, DeltaFormat.Ref>()
    private var refreshedAt = 0L
    private val failures = linkedMapOf<String, String>()
    private fun failed(id: String, error: Exception) {
        if (refreshedAt == 0L) throw error
        SyncRetry.record(failures, id, error)
    }
    private val archive by lazy { ConflictArchive(context, storage) }
    private val recoveryHistory by lazy {
        cache.listFiles().orEmpty().mapNotNull { file ->
            runCatching { DeltaFormat.row(file.readBytes()) }.getOrNull()
        }
    }
    var heartbeat = 0L
    private val chats by lazy { kr.penlens.context.ConversationStore(context) }
    fun active(refresh: Boolean = true): Boolean {
        objects = folder.objects(refresh) ?: run {
            if (folder.get(DeltaFormat.FORMAT, DeltaFormat.MAX_CONTROL).code == 200)
                throw CodedIOException(ErrorCode.BAK_548)
            return false
        }
        refreshedAt = System.currentTimeMillis()
        resumeSwitch()
        val reply = folder.get(DeltaFormat.FORMAT, DeltaFormat.MAX_CONTROL)
        if (reply.code == 404) return false
        format = DeltaFormat.format(reply.data)
        prefs.edit().putBoolean("delta/$scope", true).commit()
        gc = DeltaGc(folder, store, format)
        gc.refresh()
        readRows()
        store.detectClone(rows)
        return true
    }
    private fun readRows() {
        val sealedMode = folder.remoteName(DeltaFormat.FORMAT).startsWith("penlens-e1-")
        val candidates = objects.filter { it.name.startsWith("penlens-e1-") == sealedMode }.filter { item ->
            DeltaFormat.rowPattern.matches(item.name) || item.properties["plType"] == "row-v2" ||
                (item.name.startsWith("penlens-e1-") && item.properties.isEmpty() && item.size <= SyncCrypto.sealedSize(DeltaFormat.MAX_ROW))
        }
        val selected = candidates.groupBy { item -> item.properties["plGroup"] ?: item.name }
            .values.flatMap { group ->
                val max = group.mapNotNull { it.properties["plSeq"]?.toLongOrNull() }.maxOrNull()
                if (max == null) group else group.filter { it.properties["plSeq"]?.toLongOrNull() == max || it.properties["plSeq"] == null }
            }
        val found = mutableMapOf<String, Pair<DeltaFormat.Row, ByteArray>>()
        for (item in selected.sortedWith(compareBy({ it.created }, { it.id }))) {
            val key = DeltaFormat.hash((item.id + "\n" + item.tag + "\n" + item.size).toByteArray(Charsets.UTF_8))
            val cached = cache.resolve(key)
            val bytes = if (cached.isFile) cached.readBytes() else {
                val reply = folder.getObject(item, DeltaFormat.MAX_ROW)
                if (reply.code != 200) throw CodedIOException(ErrorCode.BAK_549)
                reply.data
            }
            val candidate = runCatching { DeltaFormat.parse(bytes, DeltaFormat.MAX_ROW) }.getOrNull()
            if (candidate == null || !candidate.has("host") || !candidate.has("seq") || !candidate.has("clock")) {
                if (item.properties["plType"] == "row-v2" || DeltaFormat.rowPattern.matches(item.name)) DeltaFormat.bad()
                continue
            }
            val row = DeltaFormat.row(candidate)
            if (folder.remoteName(row.name) != item.name) DeltaFormat.bad()
            if (item.properties["plGroup"]?.let { it != folder.rowGroup(DeltaFormat.group(row.id, row.host)) } == true) DeltaFormat.bad()
            if (item.properties["plSeq"]?.let { it != row.seq.toString() } == true) DeltaFormat.bad()
            val previous = found[row.name]
            if (previous != null && !previous.second.contentEquals(bytes)) DeltaFormat.bad()
            found[row.name] = row to bytes
            if (!cached.isFile) DeltaStore.atomic(cached, bytes)
        }
        val listed = candidates.mapTo(HashSet()) { DeltaFormat.hash((it.id + "\n" + it.tag + "\n" + it.size).toByteArray(Charsets.UTF_8)) }
        val stale = System.currentTimeMillis() - ROW_HISTORY_MS
        cache.listFiles().orEmpty().filter { it.isFile && it.name !in listed && it.lastModified() < stale }.forEach { it.delete() }
        rows.clear()
        rows += found.values.map { it.first }.groupBy { it.id to it.host }.values.map { it.maxBy { r -> r.seq } }
        for ((_, same) in rows.groupBy { it.id }) for (a in same) for (b in same)
            if (a.clock == b.clock && (a.deleted != b.deleted || a.manifest?.sha256 != b.manifest?.sha256)) DeltaFormat.bad()
    }
    private fun heads(id: String): List<DeltaFormat.Row> = rows.filter { it.id == id }.let { all ->
        all.filter { a -> all.none { b -> DeltaFormat.before(a.clock, b.clock) } }.distinctBy { it.clock }
    }
    private fun remote(row: DeltaFormat.Row): DeltaFormat.Manifest {
        val m = store.manifest(row.manifest ?: DeltaFormat.bad(), folder)
        if (m.id != row.id || m.clock != row.clock) DeltaFormat.bad()
        refs[m.bytes().let(DeltaFormat::hash)] = row.manifest
        return m
    }
    private fun refreshForCommit() {
        if (System.currentTimeMillis() - refreshedAt < 60_000) return
        refreshedAt = 0L
        objects = folder.objects(true) ?: DeltaFormat.bad()
        folder.ensureMode()
        val updated = DeltaFormat.format(folder.get(DeltaFormat.FORMAT, DeltaFormat.MAX_CONTROL).data)
        if (updated != format) throw CloudNotebooks.Contention()
        gc.refresh(); refreshedAt = System.currentTimeMillis()
    }
    private fun put(ref: DeltaFormat.Ref, type: String) {
        val remoteName = folder.remoteName(ref.name)
        val known = folder.objects()?.filter { it.name == remoteName }?.minWithOrNull(compareBy({ it.created }, { it.id }))
        val size = if (folder is EncryptedFolder) SyncCrypto.sealedSize(ref.size) else ref.size
        if (known != null) { if (known.size != size) DeltaFormat.bad(); return }
        val journal = store.outbox.resolve("upload-${ref.sha256}-${ref.generation}-${mode()}.json")
        val code = folder.putObject(ref.name, store.file(ref, folder), mapOf("plType" to type, "plGen" to ref.generation.toString()), journal)
        if (code !in listOf(200, 201, 204, 412)) throw CodedIOException(ErrorCode.BAK_550)
        val confirmed = folder.objects()?.firstOrNull { it.name == remoteName } ?: folder.refreshObject(ref.name) ?: DeltaFormat.bad()
        if (confirmed.size != size) DeltaFormat.bad()
    }
    private fun mode() = if (folder is EncryptedFolder) folder.remoteName(DeltaFormat.FORMAT).takeLast(16) else "plain"
    private fun safeReferences(input: DeltaFormat.Manifest): DeltaFormat.Manifest {
        gc.refreshIfOld()
        return input.copy(files = input.files.map { f ->
            if (gc.marked(f.ref.name)) f.copy(ref = DeltaStore.reference(f.ref.sha256, f.ref.size, gc.generation, false)) else f
        })
    }
    private fun publish(input: DeltaFormat.Manifest?, id: String, clock: DeltaClock, seq: Long,
                        paths: Map<String, String> = emptyMap(), generation: String? = null, recoveredInto: String? = null): DeltaFormat.Row {
        refreshForCommit()
        val manifest = input?.let(::safeReferences)
        val reference = manifest?.let { store.intern(it.bytes(), gc.generation, true) }
        val row = DeltaFormat.Row(id, store.host, seq, clock, manifest == null, reference, recoveredInto)
        val item = store.outbox.resolve("row-${row.host}-$seq.json")
        val envelope = JSONObject().put("row", JSONObject(row.bytes().toString(Charsets.UTF_8)))
            .put("manifest", manifest?.let { JSONObject(it.bytes().toString(Charsets.UTF_8)) } ?: JSONObject.NULL)
            .put("paths", JSONObject(paths)).put("generation", generation ?: "").put("createdAt", System.currentTimeMillis())
        DeltaStore.atomic(item, DeltaFormat.canonical(envelope))
        NotebookChanges.wakeSync(context.filesDir)
        return send(item)
    }
    private fun send(item: File): DeltaFormat.Row {
        val env = DeltaFormat.parse(item.readBytes(), 16L shl 20)
        val row = DeltaFormat.row(env.getJSONObject("row"))
        val manifest = if (row.deleted) null else DeltaFormat.manifest(env.getJSONObject("manifest"))
        refreshForCommit()
        if (manifest != null) {
            if (manifest.files.any { gc.marked(it.ref.name) } || gc.marked(row.manifest!!.name)) {
                val seq = store.allocate()
                val clock = manifest.clock + (store.host to seq)
                val revised = manifest.copy(clock = clock)
                val paths = env.getJSONObject("paths")
                val replacement = publish(revised, row.id, clock, seq,
                    paths.keys().asSequence().associateWith { paths.getString(it) }, env.optString("generation"))
                item.delete(); return replacement
            }
            manifest.files.distinctBy { it.ref.name }.forEach { SyncGate.checkpoint(); put(it.ref, "chunk-v2") }
            put(row.manifest!!, "manifest-v2")
        }
        SyncGate.checkpoint()
        refreshForCommit()
        if (manifest != null && (manifest.files.any { gc.marked(it.ref.name) } || gc.marked(row.manifest!!.name)))
            return send(item)
        val plain = store.outbox.resolve("${row.name}.body")
        if (!plain.isFile) DeltaStore.atomic(plain, row.bytes())
        val code = folder.putObject(row.name, plain, mapOf("plType" to "row-v2", "plGroup" to DeltaFormat.group(row.id, row.host), "plSeq" to row.seq.toString()),
            store.outbox.resolve("${row.name}.${mode()}.upload"))
        if (code == 412) {
            val current = folder.get(row.name, DeltaFormat.MAX_ROW)
            if (current.code != 200 || !current.data.contentEquals(row.bytes())) DeltaFormat.bad()
        } else if (code !in listOf(200, 201, 204)) throw CodedIOException(ErrorCode.BAK_551)
        folder.objects()?.firstOrNull { it.name == folder.remoteName(row.name) }?.let { item ->
            val key = DeltaFormat.hash((item.id + "\n" + item.tag + "\n" + item.size).toByteArray(Charsets.UTF_8))
            DeltaStore.atomic(cache.resolve(key), row.bytes())
        }
        rows.removeAll { it.id == row.id && it.host == row.host && it.seq <= row.seq }; rows += row
        if (manifest != null && env.optString("generation").isNotEmpty()) {
            val p = env.getJSONObject("paths"); val paths = p.keys().asSequence().associateWith { p.getString(it) }
            store.remember(manifest, paths, env.optString("generation").takeIf { it.isNotEmpty() }, row.manifest)
        }
        item.delete(); plain.delete()
        return row
    }
    private fun resumeOutbox(excluded: Set<String>, focus: Set<String>?, stage: (SyncStage) -> Unit): Int {
        var count = 0
        var announced = false
        store.outbox.listFiles().orEmpty().filter { it.name.matches(Regex("row-[a-f0-9-]{36}-[0-9]+[.]json")) }
            .sortedBy { it.nameWithoutExtension.substringAfterLast('-').toLong() }
            .forEach { file ->
                val id = DeltaFormat.parse(file.readBytes(), 16L shl 20).getJSONObject("row").getString("id")
                if (id in excluded || id in failures || (focus != null && id !in focus)) return@forEach
                if (!announced) { announced = true; stage(SyncStage.RESUME) }
                try { send(file); count++ } catch (error: Exception) { failed(id, error) }
            }
        if (announced) stage(SyncStage.CHECK)
        return count
    }
    private fun legacyRows(): Map<String, String> {
        val old = format.legacy ?: return emptyMap()
        val catalog = DeltaFormat.parse(store.bytes(old.catalog, folder), 8L shl 20)
        if (catalog.getInt("version") != 1) DeltaFormat.bad()
        val entries = catalog.getJSONArray("entries")
        val latest = (0 until entries.length()).map { entries.getJSONObject(it) }.associateBy { it.getString("id") }
        val deleted = old.deletions?.let { DeltaFormat.parse(store.bytes(it, folder), 8L shl 20) }
        val tombs = deleted?.optJSONArray("deleted")
        val erased = (0 until (tombs?.length() ?: 0)).map { tombs!!.getJSONObject(it) }.associate { it.getString("id") to it.optString("sha256") }
        return latest.filter { (id, row) -> rows.none { it.id == id } && erased[id].let { gone -> gone == null || (gone.isNotEmpty() && gone != row.getString("sha256")) } }
            .mapValues { (_, row) -> row.getString("sha256") }
    }
    fun run(pull: Boolean, excluded: Set<String>, focus: Set<String>? = null, stage: (SyncStage) -> Unit = {},
            checked: (Int, Int) -> Unit = { _, _ -> }, onOpenUpdate: (String) -> Unit = {},
            progress: (Int, Int, Boolean) -> Unit): SyncResult {
        failures.clear()
        var uploaded = resumeOutbox(excluded, focus, stage); var added = 0; var updated = 0; var removed = 0; var conflicts = 0
        val deferred = linkedSetOf<String>()
        val heldUploads = mutableSetOf<String>()
        val legacy = legacyRows()
        val books = storage.notebooks().associateBy { it.id }
        val archived = storage.recoveryCopies()
        val locals = mutableMapOf<String, DeltaStore.Local>()
        for (id in books.keys) {
            if (id in excluded || id in failures || (focus != null && id !in focus)) continue
            try { locals[id] = store.local(id) } catch (error: Exception) { failed(id, error) }
        }
        val tombs = prefs.all.keys.filter { it.startsWith("tomb/") }.map { it.removePrefix("tomb/") }.toSet()
        val ids = (books.keys + rows.map { it.id } + legacy.keys + tombs).filter {
            it !in excluded && it !in failures && (focus == null || it in focus)
        }
            .sortedWith(compareBy<String> {
                when {
                    books[it] != null && locals.getValue(it).generation != NotebookChanges.revision(context.filesDir, it) -> 0
                    NotebookChanges.isOpen(context.filesDir, it) -> 1
                    else -> 2
                }
            }.thenBy { it })
        for ((index, id) in ids.withIndex()) try {
            SyncGate.checkpoint()
            var current = heads(id)
            val book = books[id]
            val awayRecord = away.record(id)
            val stored = locals[id]
            val delayed = stored?.reference != null && current.isNotEmpty() && stored.manifest?.clock?.let { clock ->
                current.all { DeltaFormat.before(it.clock, clock) }
            } == true
            if (delayed && (awayRecord != null || stored?.generation == NotebookChanges.revision(context.filesDir, id))) continue
            val recoveryTarget = if (!delayed && ConflictCopies.candidate(id) && current.isNotEmpty() && current.all { it.deleted }) {
                current.firstNotNullOfOrNull { it.recoveredInto } ?: recoveryHistory.firstOrNull { it.id == id && it.recoveredInto != null }?.recoveredInto
            } else null
            if (pull && recoveryTarget != null) {
                val prior = stored ?: store.local(id)
                val onlyChat = book == null || awayRecord != null || prior.manifest?.let {
                    prior.generation == NotebookChanges.revision(context.filesDir,id) || sameDocument(it,store.capture(id,gc.generation).raw)
                } == true
                if (onlyChat) {
                    if (NotebookChanges.isOpen(context.filesDir,id) || storage.notebooks().none { it.id == recoveryTarget } ||
                        (locals[recoveryTarget] ?: store.local(recoveryTarget)).reference == null || away.has(recoveryTarget)) { deferred += id; continue }
                    prior.manifest?.let { archive.keep(it,store,folder) }
                    if (!chats.mergeNoteCopies(recoveryTarget,listOf(id))) { deferred += id; continue }
                    if (book != null && id !in archived && archive.has(id)) {
                        if (id !in storage.trashed()) removed++
                        storage.archiveCopy(id)
                    }
                    continue
                }
            }
            if (awayRecord != null) {
                if (awayRecord.scope != scope || NotebookChanges.isOpen(context.filesDir, id)) continue
                if (pull && awayRecord.snapshot == 1 && legacy[id] == awayRecord.hash && current.isEmpty()) {
                    val initial = store.legacy(id, awayRecord.hash, format.owner, folder, gc.generation)
                    val seq = store.allocate(); val clock = initial.clock + (store.host to seq)
                    val converted = initial.copy(clock = clock)
                    val row = publish(converted, id, clock, seq); uploaded++
                    store.remember(converted, emptyMap(), null, row.manifest)
                    synchronized(NotebookChanges.lock) {
                        if (!NotebookChanges.isOpen(context.filesDir, id) && away.record(id) == awayRecord) {
                            away.write(awayRecord.copy(hash = row.manifest!!.sha256, snapshot = 2, manifestName = row.manifest.name,
                                manifestSize = row.manifest.size, clock = clock), away.cover(id)?.readBytes())
                        }
                    }
                    continue
                }
                if (pull && current.isNotEmpty() && current.all { it.deleted }) {
                    if (dropAway(awayRecord)) removed++ else deferred += id
                } else if (pull && current.any { !it.deleted } &&
                    (awayRecord.snapshot == 1 || current.size != 1 || current.single().manifest?.sha256 != awayRecord.hash)) {
                    progress(index, ids.size, false)
                    bringBack(id) { _, _ -> }; updated++
                }
                continue
            }
            val importedLegacy = legacy[id]?.let { store.legacy(id, it, format.owner, folder, gc.generation) }
            var local = stored ?: store.local(id)
            if (id in tombs && book == null) {
                if (current.none { it.host == store.host && it.deleted }) {
                    progress(index, ids.size, true)
                    val seq = store.allocate(); val clock = local.manifest?.clock.orEmpty() + (store.host to seq)
                    publish(null, id, clock, seq); uploaded++
                }
                if (heads(id).none { !it.deleted }) continue
            }
            val expected = NotebookChanges.revision(context.filesDir, id)
            if (book != null && local.generation == expected && local.reference != null &&
                current.singleOrNull()?.manifest == local.reference && importedLegacy == null && !store.needsTutor(id, local)) continue
            if (book != null) {
                var newerV1: DeltaFormat.Manifest? = null
                if (local.manifest == null && importedLegacy != null) {
                    val hash = prefs.getString("base/$scope/$id", null) ?: prefs.getString("imported/$scope/$id", null)
                    val baseline = hash?.takeIf { DeltaFormat.hashPattern.matches(it) }?.let {
                        try { store.legacy(id, it, format.owner, folder, gc.generation) } catch (_: java.io.FileNotFoundException) { null }
                    }
                    if (baseline != null) { store.remember(baseline, emptyMap(), null, null); local = store.local(id)
                        if (hash != legacy[id]) newerV1 = importedLegacy }
                    else if (store.host == format.owner) store.separateUnbasedBranch()
                }
                val capture = store.capture(id, gc.generation)
                if (!store.same(local.manifest, capture.raw)) {
                    val seq = store.sequence() + 1
                    val previous = local.manifest
                    val seen = previous?.clock.orEmpty()
                    val remoteHeads = if (NotebookChanges.isOpen(context.filesDir, id)) {
                        current.filter { !it.deleted && !DeltaFormat.covers(seen, it.clock) }.map(::remote) +
                            listOfNotNull(importedLegacy?.takeUnless { DeltaFormat.covers(seen, it.clock) })
                    } else emptyList()
                    val base = remoteHeads.singleOrNull()?.takeIf { head ->
                        previous != null && DeltaFormat.covers(head.clock, seen) && store.same(previous, head, folder)
                    } ?: previous
                    val clock = base?.clock.orEmpty() + (store.host to seq)
                    val manifest = DeltaMerge.version(base?.let { store.image(it, folder) }, store.image(capture.raw), clock, store.host, seq)
                    val concurrent = remoteHeads.filterNot { DeltaFormat.covers(clock, it.clock) }
                    if (concurrent.isNotEmpty() && DeltaMerge.merge((concurrent + manifest).map { store.image(it, folder) }) is DeltaMerge.Result.Conflict) {
                        heldUploads += id
                        deferred += id
                        continue
                    }
                    progress(index, ids.size, true)
                    publish(manifest, id, clock, store.allocate(), capture.paths, capture.generation); uploaded++
                    local = store.local(id)
                    newerV1?.let { old ->
                        val copyId = DeltaFormat.conflictId(DeltaFormat.hash(old.bytes()))
                        if (rows.none { it.id == copyId }) {
                            val image = store.image(old, folder)
                            val meta = JSONObject(image.meta.toString()).put("id", copyId).put("name", image.meta.getString("name").take(488) + " (클라우드 사본)")
                            val copySeq = store.allocate(); val copyClock = old.clock + (store.host to copySeq)
                            val pruned = DeltaMerge.withDeletions(image, emptySet(), copyClock) { store.intern(it, gc.generation) }
                            val copy = pruned.copy(id = copyId, clock = copyClock, files = pruned.files.map { if (it.path == "notebook.json") it.copy(ref = store.intern(DeltaFormat.canonical(meta), gc.generation)) else it },
                                revisions = pruned.revisions + ("meta/name" to copyClock))
                            val row = publish(copy, copyId, copyClock, copySeq); uploaded++; conflicts++
                            store.install(copy, row.manifest, folder, NotebookChanges.revision(context.filesDir, copyId))
                        }
                    }
                } else if (local.manifest != null) {
                    store.remember(local.manifest, capture.paths, capture.generation, local.reference)
                }
            }
            if (!pull || delayed) continue
            current = heads(id)
            var live = current.filter { !it.deleted }.map(::remote)
            if (importedLegacy != null && current.none { DeltaFormat.covers(it.clock, importedLegacy.clock) }) live = live + importedLegacy
            val editorOpen = NotebookChanges.isOpen(context.filesDir, id)
            if (editorOpen) {
                val prior = local.manifest
                val safeWhileOpen = prior != null && current.none { it.deleted } && live.any { it.clock != prior.clock } &&
                    live.all { sameDocument(prior, it, allowSidecars = true) }
                if (!safeWhileOpen) {
                    if (live.any { it.clock != prior?.clock } || current.any { it.deleted }) deferred += id
                    continue
                }
            }
            if (live.isEmpty()) {
                if (current.any { it.deleted }) {
                    if (book != null && id !in storage.trashed()) synchronized(NotebookChanges.lock) {
                        if (!NotebookChanges.isOpen(context.filesDir, id) && NotebookChanges.revision(context.filesDir, id) == expected) {
                            storage.moveToTrash(id); NotebookChanges.changed(context.filesDir, id); removed++
                        } else deferred += id
                    }
                }
                continue
            }
            if (live.size == 1 && current.size <= 1 && live.single().clock == local.manifest?.clock && book != null) {
                if (current.isEmpty()) { val seq = store.allocate(); val m = live.single().copy(clock = live.single().clock + (store.host to seq))
                    progress(index, ids.size, true)
                    publish(m, id, m.clock, seq, local.revisions, local.generation); uploaded++ }
                continue
            }
            progress(index, ids.size, false)
            var merged: DeltaFormat.Manifest
            when (val result = DeltaMerge.merge(live.map { store.image(it, folder) })) {
                is DeltaMerge.Result.Merged -> merged = result.draft.manifest { store.intern(it, gc.generation) }
                is DeltaMerge.Result.Conflict -> {
                    val branches = live.sortedWith(compareBy({ m -> current.firstOrNull { it.clock == m.clock }?.host ?: format.owner }, { m -> DeltaFormat.hash(m.bytes()) }))
                    val union = live.flatMap { store.image(it, folder).deleted }.toSet()
                    val observed = DeltaFormat.join(live.map { it.clock })
                    merged = DeltaMerge.withDeletions(store.image(branches.first(), folder), union, observed) { store.intern(it, gc.generation) }
                    for (branch in branches.drop(1)) {
                        val branchHash = current.firstOrNull { it.clock == branch.clock }?.manifest?.sha256 ?: DeltaFormat.hash(branch.bytes())
                        val copyId = DeltaFormat.conflictId(branchHash)
                        if (rows.none { it.id == copyId }) {
                            val meta = JSONObject(store.image(branch, folder).meta.toString()).put("id", copyId)
                                .put("name", store.image(branch, folder).meta.getString("name").take(488) + " (클라우드 사본)")
                            val seq = store.allocate(); val clock = observed + (store.host to seq)
                            val pruned = DeltaMerge.withDeletions(store.image(branch, folder), union, clock) { store.intern(it, gc.generation) }
                            val copy = pruned.copy(id = copyId, clock = clock, files = pruned.files.map { if (it.path == "notebook.json") it.copy(ref = store.intern(DeltaFormat.canonical(meta), gc.generation)) else it },
                                revisions = pruned.revisions + ("meta/name" to clock))
                            val row = publish(copy, copyId, clock, seq); uploaded++; conflicts++
                            store.install(copy, row.manifest, folder, NotebookChanges.revision(context.filesDir, copyId))
                        }
                    }
                    merged = merged.copy(clock = DeltaFormat.join(live.map { it.clock }),
                        slots = merged.slots.map { slot -> slot.copy(v = DeltaFormat.join(live.mapNotNull { it.slots.getOrNull(slot.slot)?.v })) },
                        revisions = live.flatMap { it.revisions.keys }.toSet().associateWith { key -> DeltaFormat.join(live.mapNotNull { it.revisions[key] }) })
                }
            }
            val needsPublish = live.size > 1 || current.size > 1 || current.isEmpty()
            if (needsPublish) merged = merged.copy(clock = DeltaFormat.join(listOf(merged.clock) + current.map { it.clock }))
            var reference = current.singleOrNull()?.manifest
            if (needsPublish) { val seq = store.allocate(); merged = merged.copy(clock = merged.clock + (store.host to seq))
                reference = publish(merged, id, merged.clock, seq).manifest; uploaded++ }
            val installed = if (editorOpen) store.installSidecars(local.manifest!!, merged, reference, folder, expected)
                else store.install(merged, reference, folder, expected)
            if (installed) {
                if (editorOpen) onOpenUpdate(id)
                val previous = local.manifest
                if (previous != null && ConflictCopies.candidate(id) && id in storage.trashed() &&
                    recoveryHistory.any { it.id == id && it.recoveredInto != null && !DeltaFormat.covers(previous.clock, it.clock) } &&
                    !sameDocument(previous, merged)) storage.restoreFromTrash(id)
                if (book == null) added++ else updated++
            } else deferred += id
        } catch (error: Exception) { failed(id, error) }
        finally { checked(index + 1, ids.size) }
        if (pull && focus == null && failures.isEmpty()) removed += recoverCopies(excluded, stage)
        try { if (focus == null && failures.isEmpty() && gc.collect(rows, emptyList(), objects) { stage(SyncStage.CLEANUP) }) heartbeat = 0L }
        catch (error: Exception) {
            if (SyncRetry.stopsPass(error)) throw error
            heartbeat = 0L
            DeltaStore.atomic(store.directory.resolve("gc-deferred"), (error.message ?: "incomplete roots").toByteArray())
        }
        if (focus == null && failures.isEmpty() && excluded.isEmpty() && uploaded + added + updated + removed > 0)
            store.trim(listOfNotNull(format.legacy?.catalog, format.legacy?.deletions))
        val trashChanged = focus == null && TrashSync.exchange(folder, storage, pull) { id ->
            id in legacy || heads(id).any { !it.deleted }
        }
        if (failures.isEmpty() && focus == null) folder.settled()
        return SyncResult(uploaded, added, 0, conflicts, updated, removed, deferred, incremental = true,
            heldUploads = heldUploads, failed = failures.toMap(), trashChanged = trashChanged)
    }
    private fun sameDocument(a: DeltaFormat.Manifest, b: DeltaFormat.Manifest, allowSidecars: Boolean = false): Boolean {
        fun content(m: DeltaFormat.Manifest) = m.files.filterNot { it.path == DeltaChats.PATH || allowSidecars && (DeltaChats.isAttachment(it.path) || ReviewFiles.isPath(it.path)) }
            .associate { it.path to it.ref.sha256 }
        return a.slots.map { it.birth } == b.slots.map { it.birth } && content(a) == content(b)
    }

    private fun recoverCopies(excluded: Set<String>, stage: (SyncStage) -> Unit): Int {
        val trash = storage.trashed()
        val books = storage.notebooks().filter { it.id !in trash || !ConflictCopies.candidate(it.id) }.associateBy { it.id }
        val pages = books.values.filter { ConflictCopies.candidate(it.id) && it.name.endsWith(" (클라우드 사본)") && !away.has(it.id) }
            .mapTo(mutableSetOf()) { it.pages }
        if (pages.isEmpty()) return 0
        stage(SyncStage.RECOVERY)
        val local = books.filterValues { it.pages in pages }.keys.associateWith(store::local)
        val manifests = local.mapNotNull { (id, data) ->
            val ref = data.reference ?: return@mapNotNull null
            val manifest = if (away.has(id)) data.manifest ?: return@mapNotNull null else store.manifest(ref, folder)
            id to manifest
        }.toMap()
        val metadata = mutableMapOf<String, JSONObject>()
        val families = ConflictCopies.plan(manifests, recoveryHistory + rows) { id ->
            metadata.getOrPut(id) { store.image(manifests.getValue(id), folder).meta }
        }
        var removed = 0
        for (family in families) try {
            val parent = family.origin
            val members = family.copies + parent
            if (members.any { it.id in excluded }) continue
            fun unchanged(m: DeltaFormat.Manifest): Boolean {
                val state = local.getValue(m.id)
                return !NotebookChanges.isOpen(context.filesDir, m.id) && !away.has(m.id) && state.generation != null &&
                    state.generation == NotebookChanges.revision(context.filesDir, m.id) && state.reference != null &&
                    heads(m.id).singleOrNull()?.manifest?.sha256 == state.reference.sha256
            }
            if (!members.all(::unchanged)) continue
            for (m in members) archive.keep(m, store, folder)
            if (!members.all(::unchanged)) continue
            if (family.added.isNotEmpty()) {
                val seq = store.allocate()
                val clock = DeltaFormat.join(members.map { it.clock }) + (store.host to seq)
                val restoredSlots = family.added.map { it.path.substringAfter('/').substringBefore('.').toInt() }.toSet()
                val merged = parent.copy(clock = clock, files = parent.files + family.added,
                    slots = parent.slots.map { if (it.slot in restoredSlots) it.copy(v = clock) else it })
                val row = publish(merged, parent.id, clock, seq)
                if (!store.install(merged, row.manifest, folder, local.getValue(parent.id).generation, modified = books.getValue(parent.id).modified)) continue
            }
            if (!chats.mergeNoteCopies(parent.id, family.copies.map { it.id })) continue
            val mergedState = store.local(parent.id)
            if (mergedState.generation != NotebookChanges.revision(context.filesDir, parent.id)) {
                if (NotebookChanges.isOpen(context.filesDir, parent.id)) continue
                val captured = store.capture(parent.id, gc.generation)
                val baseline = mergedState.manifest ?: continue
                if (!store.same(baseline, captured.raw, folder)) {
                    val seq = store.allocate(); val clock = baseline.clock + (store.host to seq)
                    val withChats = DeltaMerge.version(store.image(baseline,folder),store.image(captured.raw,folder),clock,store.host,seq)
                    publish(withChats,parent.id,clock,seq,captured.paths,captured.generation)
                }
            }
            for (copy in family.copies) {
                if (!unchanged(copy)) continue
                val seq = store.allocate()
                publish(null, copy.id, copy.clock + (store.host to seq), seq, recoveredInto = parent.id)
                synchronized(NotebookChanges.lock) {
                    if (!NotebookChanges.isOpen(context.filesDir, copy.id) && local.getValue(copy.id).generation == NotebookChanges.revision(context.filesDir, copy.id)) {
                        storage.archiveCopy(copy.id); removed++
                    }
                }
            }
        } catch (error: Exception) {
            if (!SyncGate.isBackground()) throw error
            failed(family.origin.id, error)
        }
        return removed
    }

    fun leave(books: List<Notebook>, cover: (Notebook) -> ByteArray?, shown: (Notebook) -> Int, evict: (Notebook) -> Unit): List<String> {
        val left = mutableListOf<String>()
        for (book in books) {
            if (away.has(book.id) || book.id in storage.trashed()) continue
            val local = store.local(book.id); val head = heads(book.id).singleOrNull()?.takeIf { !it.deleted } ?: continue
            val ref = head.manifest!!
            if (local.manifest?.clock != head.clock || local.reference?.sha256 != ref.sha256) continue
            val capture = store.capture(book.id, gc.generation)
            if (!store.same(local.manifest, capture.raw)) continue
            if ((local.manifest.files.map { it.ref } + ref).any { r -> folder.size(r.name) != (if (folder is EncryptedFolder) SyncCrypto.sealedSize(r.size) else r.size) }) continue
            val image = cover(book); val pages = shown(book).coerceIn(1, 5000)
            synchronized(NotebookChanges.lock) {
                if (NotebookChanges.isOpen(context.filesDir, book.id) || kr.penlens.context.ConversationStore.inFlight(context.filesDir, book.id) ||
                    NotebookChanges.revision(context.filesDir, book.id) != capture.generation) return@synchronized
                away.write(DriveOnlyNotes.Record(book.id, ref.sha256, scope, pages, System.currentTimeMillis(), 2, ref.name, ref.size, head.clock), image)
                evict(book); left += book.id
            }
        }
        store.trim(listOfNotNull(format.legacy?.catalog, format.legacy?.deletions))
        return left
    }
    private fun dropAway(record: DriveOnlyNotes.Record): Boolean {
        storage.inkStore.settle(record.id)
        return synchronized(NotebookChanges.lock) {
            val current = heads(record.id)
            if (NotebookChanges.isOpen(context.filesDir, record.id) || away.record(record.id) != record ||
                current.isEmpty() || current.any { !it.deleted }) return@synchronized false
            storage.purgeSettled(record.id)
            away.clear(record.id)
            true
        }
    }

    fun bringBack(id: String, progress: (Long, Long) -> Unit): Notebook {
        val record = away.record(id) ?: return storage.notebooks().first { it.id == id }
        if (record.scope != scope) throw CloudNotebooks.DriveOnlyElsewhere()
        val current = heads(id)
        if (current.isNotEmpty() && current.all { it.deleted }) {
            if (!dropAway(record)) throw CloudNotebooks.Contention()
            throw CloudNotebooks.DriveOnlyErased()
        }
        val head = current.firstOrNull { !it.deleted && it.manifest?.sha256 == record.hash } ?: current.firstOrNull { !it.deleted }
        val reference = head?.manifest ?: record.manifestName?.let { DeltaFormat.Ref(it, record.hash, record.manifestSize) }
        val manifest = if (reference != null) store.manifest(reference, folder) else
            store.legacy(id, legacyRows()[id] ?: record.hash, format.owner, folder, gc.generation)
        val total = manifest.files.sumOf { it.ref.size }; var done = 0L
        manifest.files.forEach { store.file(it.ref, folder); done += it.ref.size; progress(done, total) }
        if (!store.install(manifest, reference, folder, NotebookChanges.revision(context.filesDir, id), true)) throw CloudNotebooks.Contention()
        run(true, emptySet(), setOf(id)) { _, _, _ -> }
        return storage.notebooks().first { it.id == id }
    }
    fun enable() {
        objects = folder.objects(true) ?: throw CodedIOException(ErrorCode.BAK_552)
        if (folder.get(DeltaFormat.FORMAT, DeltaFormat.MAX_CONTROL).code == 200) return
        val journal = store.directory.resolve("switch.json")
        if (!journal.isFile) {
            val catalog = folder.get(DeltaFormat.CATALOG, 8L shl 20)
            if (catalog.code == 200 && DeltaFormat.parse(catalog.data, 8L shl 20).getInt("version") != 1) throw CloudNotebooks.Contention(ErrorCode.BAK_558.line())
            val deletions = folder.get(DeltaFormat.DELETIONS, 8L shl 20)
            val legacy = if (catalog.code == 200) DeltaFormat.Legacy(store.intern(catalog.data, 1),
                deletions.takeIf { it.code == 200 }?.let { store.intern(it.data, 1) }, System.currentTimeMillis() + 30L * 86400000) else null
            val f = DeltaFormat.Format(store.host, legacy)
            DeltaStore.atomic(journal, DeltaFormat.canonical(JSONObject().put("format", JSONObject(f.bytes().toString(Charsets.UTF_8)))
                .put("catalogTag", catalog.tag ?: JSONObject.NULL)))
        }
        resumeSwitch()
    }
    private fun resumeSwitch() {
        val journal = store.directory.resolve("switch.json"); if (!journal.isFile) return
        val o = DeltaFormat.parse(journal.readBytes(), DeltaFormat.MAX_CONTROL)
        val f = DeltaFormat.format(DeltaFormat.canonical(o.getJSONObject("format")))
        f.legacy?.let { old -> listOfNotNull(old.catalog, old.deletions).forEach { ref ->
            val code = folder.putObject(ref.name, store.file(ref), mapOf("plType" to "chunk-v2", "plGen" to "1"), store.outbox.resolve("switch-${ref.sha256}.upload"))
            if (code !in listOf(200, 201, 204, 412)) throw CodedIOException(ErrorCode.BAK_553)
            val received = folder.get(ref.name, ref.size)
            if (received.code != 200 || received.data.size.toLong() != ref.size || DeltaFormat.hash(received.data) != ref.sha256) DeltaFormat.bad()
        } }
        val sentinel = DeltaFormat.canonical(JSONObject().put("version", 2).put("minReader", 2).put("format", DeltaFormat.FORMAT).put("entries", JSONArray()))
        val catalog = folder.get(DeltaFormat.CATALOG, 8L shl 20)
        if (!catalog.data.contentEquals(sentinel)) {
            if (catalog.tag != o.optString("catalogTag").takeIf { it.isNotEmpty() && it != "null" }) throw CloudNotebooks.Contention()
            if (folder.putIndex(DeltaFormat.CATALOG, sentinel, catalog.tag) == 412) throw CloudNotebooks.Contention()
        }
        val existing = folder.get(DeltaFormat.FORMAT, DeltaFormat.MAX_CONTROL)
        if (existing.code == 404) {
            if (folder.putIndex(DeltaFormat.FORMAT, f.bytes(), null) == 412) throw CloudNotebooks.Contention()
        } else if (!existing.data.contentEquals(f.bytes())) throw CloudNotebooks.Contention()
        journal.delete()
    }

    private companion object {
        const val ROW_HISTORY_MS = 30L * 86_400_000L
    }
}
