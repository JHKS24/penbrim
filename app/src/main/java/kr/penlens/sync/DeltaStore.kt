package kr.penlens.sync

import android.content.Context
import kr.penlens.domain.Kind
import kr.penlens.domain.Notebook
import kr.penlens.storage.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import java.util.zip.ZipInputStream
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal class DeltaStore(val context: Context, val storage: LocalNotebooks, val scope: String, private val sealed: Boolean = true) {
    val directory = context.filesDir.resolve("sync-v2/$scope").apply { mkdirs() }
    private val blobs = directory.resolve("blobs").apply { mkdirs() }
    private val states = directory.resolve("notes").apply { mkdirs() }
    val outbox = directory.resolve("outbox").apply { mkdirs() }
    private val stateFile = directory.resolve("installation.json")
    private var installation = if (stateFile.isFile) DeltaFormat.parse(stateFile.readBytes(), 65536) else
        JSONObject().put("host", SyncInstallation.host(context)).put("seq", 1)
    var host: String
        get() = installation.getString("host")
        private set(value) { installation.put("host", value); installation.put("seq", 1); atomic(stateFile, DeltaFormat.canonical(installation)) }
    fun sequence(): Long = DeltaFormat.integer(installation.get("seq"))
    fun allocate(): Long = (sequence() + 1).also {
        SyncGate.invalidatePass()
        if (it > DeltaFormat.MAX_COUNTER) DeltaFormat.bad()
        installation.put("seq", it); atomic(stateFile, DeltaFormat.canonical(installation))
    }
    fun detectClone(remote: List<DeltaFormat.Row>) {
        if (remote.any { it.host == host && it.seq > sequence() }) { installation.remove("gcOwner"); host = UUID.randomUUID().toString() }
    }
    fun separateUnbasedBranch() {
        installation.put("gcOwner", installation.optString("gcOwner").takeIf { it.isNotEmpty() } ?: host)
        host = UUID.randomUUID().toString()
    }
    fun owns(owner: String) = host == owner || installation.optString("gcOwner") == owner
    data class Local(val manifest: DeltaFormat.Manifest?, val revisions: Map<String, String>, val generation: String?, val reference: DeltaFormat.Ref?)
    fun local(id: String): Local {
        val f = states.resolve("$id.json")
        if (!f.isFile) return Local(null, emptyMap(), null, null)
        val o = DeltaFormat.parse(f.readBytes(), 16L shl 20)
        val r = o.getJSONObject("paths")
        return Local(DeltaFormat.manifest(o.getJSONObject("manifest")),
            r.keys().asSequence().associateWith { r.getString(it) }, o.optString("generation").takeIf { it.isNotEmpty() },
            if (o.isNull("reference")) null else DeltaFormat.ref(o.getJSONObject("reference"), true))
    }
    fun remember(manifest: DeltaFormat.Manifest, revisions: Map<String, String>, generation: String?, reference: DeltaFormat.Ref?) {
        atomic(states.resolve("${manifest.id}.json"), DeltaFormat.canonical(JSONObject()
            .put("manifest", JSONObject(manifest.bytes().toString(Charsets.UTF_8))).put("paths", JSONObject(revisions))
            .put("generation", generation ?: "").put("reference", reference?.json() ?: JSONObject.NULL)))
    }
    fun file(ref: DeltaFormat.Ref, folder: RemoteFolder? = null): File {
        val path = blobs.resolve(ref.sha256)
        if (path.isFile && path.length() == ref.size) return path
        val remote = folder ?: throw CodedIOException(ErrorCode.BAK_547)
        val temp = blobs.resolve(".${ref.sha256}.${UUID.randomUUID()}.part")
        try {
            remote.download(ref.name, temp, ref.size)
            if (temp.length() != ref.size || DeltaFormat.hash(temp) != ref.sha256) DeltaFormat.bad()
            Files.move(temp.toPath(), path.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { temp.delete() }
        return path
    }
    fun bytes(ref: DeltaFormat.Ref, folder: RemoteFolder? = null): ByteArray {
        if (ref.size > DeltaFormat.MAX_MANIFEST) DeltaFormat.bad()
        return file(ref, folder).readBytes()
    }
    fun intern(bytes: ByteArray, generation: Int, manifest: Boolean = false): DeltaFormat.Ref {
        val hash = DeltaFormat.hash(bytes); val f = blobs.resolve(hash)
        if (!f.isFile) atomic(f, bytes)
        return reference(hash, bytes.size.toLong(), generation, manifest)
    }
    fun intern(source: File, generation: Int): DeltaFormat.Ref {
        if (source.length() > DeltaFormat.MAX_FILE) DeltaFormat.bad()
        val hash = DeltaFormat.hash(source); val target = blobs.resolve(hash)
        if (!target.isFile) {
            try { Files.createLink(target.toPath(), source.toPath()) }
            catch (_: Exception) { val t = blobs.resolve(".$hash.part"); source.copyTo(t, overwrite = true); Files.move(t.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING) }
        }
        return reference(hash, source.length(), generation, false)
    }
    fun image(manifest: DeltaFormat.Manifest, folder: RemoteFolder? = null): DeltaMerge.Image {
        val chat = manifest.files.firstOrNull { it.path == DeltaChats.PATH }?.ref
        return DeltaMerge.Image(manifest) { ref -> if (chat == ref) file(ref, folder).readBytes() else bytes(ref, folder) }
    }
    fun manifest(ref: DeltaFormat.Ref, folder: RemoteFolder): DeltaFormat.Manifest = DeltaFormat.manifest(bytes(ref, folder))
    data class Capture(val raw: DeltaFormat.Manifest, val paths: Map<String, String>, val generation: String)
    fun needsTutor(id: String, prior: Local): Boolean = storage.attachments(id).resolve("penlens-tutor-v1.json").isFile &&
        prior.manifest?.byPath?.containsKey(DeltaTutors.PATH) != true
    fun capture(id: String, generation: Int): Capture {
        if (DriveOnlyNotes(context).has(id)) throw CodedIOException(ErrorCode.CHT_540)
        synchronized(NotebookChanges.lock) { NoteRecordings(context).recover(id) }
        val previous = local(id)
        val currentGeneration = NotebookChanges.revision(context.filesDir, id)
        if (previous.manifest != null && previous.generation == currentGeneration && !needsTutor(id, previous))
            return Capture(previous.manifest, previous.revisions, currentGeneration)
        var revision = ""
        return storage.stage(id, directory, captured = { revision = NotebookChanges.revision(context.filesDir, id) },
            select = { path, rev -> previous.revisions[path] != rev || previous.manifest?.byPath?.containsKey(path) != true }).use { source ->
            val book = source.book
            val files = previous.manifest?.byPath.orEmpty().filterKeys { it in source.revisions }.toMutableMap()
            for (path in source.capturedPaths) {
                if (!DeltaFormat.safePath(path)) DeltaFormat.bad()
                val ref = when {
                    path == "notebook.json" -> intern(metadata(book), generation)
                    path.startsWith("ink/") -> {
                        val ink = source.ink(path.substringAfter('/').substringBefore('.').toInt())
                        if (ink.isEmpty()) null else intern(storage.encodeInk(ink).toByteArray(Charsets.UTF_8), generation)
                    }
                    else -> intern(source.directory.resolve(path), generation)
                }
                if (ref == null) files.remove(path) else files[path] = previous.manifest?.byPath?.get(path)?.takeIf { it.sha256 == ref.sha256 && it.size == ref.size } ?: ref
            }
            val initial = previous.manifest?.clock ?: mapOf(host to 1L)
            val births = states.resolve("$id.births.json")
            val saved = if (births.isFile) JSONArray(births.readText()) else JSONArray()
            while (saved.length() < book.pages) saved.put(UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", ""))
            atomic(births, saved.toString().toByteArray(Charsets.UTF_8))
            val slots = List(book.pages) { n -> previous.manifest?.slots?.getOrNull(n) ?: DeltaFormat.Slot(n, saved.getString(n), initial) }
            val raw = DeltaFormat.Manifest(id, initial, files.map { DeltaFormat.FileRef(it.key, it.value) }.sortedWith(compareBy(DeltaFormat.utf8Order) { it.path }),
                slots, previous.manifest?.revisions ?: mapOf("meta/name" to initial, "meta/folder" to initial, "layout" to initial, "paper" to initial))
            image(raw).let { it.meta; DeltaMerge.groups(it, initial) }
            Capture(raw, source.revisions, revision)
        }
    }
    fun same(a: DeltaFormat.Manifest?, b: DeltaFormat.Manifest, folder: RemoteFolder? = null): Boolean = a != null &&
        DeltaMerge.groups(image(a, folder)).mapValues { it.value.value } == DeltaMerge.groups(image(b, folder), b.clock).mapValues { it.value.value }

    fun trim(extra: List<DeltaFormat.Ref> = emptyList()) {
        val keep = extra.mapTo(mutableSetOf()) { it.sha256 }
        fun retain(m: DeltaFormat.Manifest) { m.files.forEach { keep += it.ref.sha256 } }
        val away = DriveOnlyNotes(context)
        storage.notebooks().filterNot { away.has(it.id) }.forEach { book ->
            val local = local(book.id); local.manifest?.let(::retain); local.reference?.let { keep += it.sha256 }
        }
        outbox.listFiles().orEmpty().filter { it.name.matches(Regex("row-[a-f0-9-]{36}-[0-9]+[.]json")) }.forEach { file ->
            val env = DeltaFormat.parse(file.readBytes(), 16L shl 20)
            val row = DeltaFormat.row(env.getJSONObject("row"))
            row.manifest?.let { keep += it.sha256; retain(DeltaFormat.manifest(env.getJSONObject("manifest"))) }
        }
        blobs.listFiles().orEmpty().filter { DeltaFormat.hashPattern.matches(it.name) && it.name !in keep }.forEach { it.delete() }
        directory.listFiles().orEmpty().filter { it.name.startsWith("legacy-") && it.extension == "zip" }.forEach { it.delete() }
        outbox.listFiles().orEmpty().filter { it.name.endsWith(".sealed") && !File(it.path.removeSuffix(".sealed")).exists() }.forEach { it.delete() }
    }

    fun legacy(id: String, hash: String, owner: String, folder: RemoteFolder, generation: Int): DeltaFormat.Manifest {
        val key = directory.resolve("legacy-$hash.json")
        if (key.isFile) {
            val cached = DeltaFormat.manifest(key.readBytes())
            if (cached.files.all { blobs.resolve(it.ref.sha256).length() == it.ref.size && blobs.resolve(it.ref.sha256).isFile }) return cached
        }
        val zip = directory.resolve("legacy-$hash.zip")
        if (!zip.isFile) folder.download("penlens-v1-$hash.zip", zip, 192L shl 20)
        if (DeltaFormat.hash(zip) != hash) DeltaFormat.bad()
        val files = linkedMapOf<String, DeltaFormat.Ref>(); var total = 0L
        val temp = directory.resolve("legacy-part")
        ZipInputStream(zip.inputStream().buffered()).use { input -> while (true) {
            val entry = input.nextEntry ?: break
            if (entry.isDirectory || !DeltaFormat.safePath(entry.name) || files.containsKey(entry.name) || files.size >= 8000) DeltaFormat.bad()
            temp.outputStream().use { output ->
                val b = ByteArray(65536); var nfile = 0L
                while (true) { val n = input.read(b); if (n < 0) break; total += n; nfile += n
                    if (total > (192L shl 20) || nfile > DeltaFormat.MAX_FILE) DeltaFormat.bad(); output.write(b, 0, n) }
            }
            files[entry.name] = intern(temp, generation); temp.delete(); input.closeEntry()
        } }
        val meta = DeltaFormat.parse(bytes(files["notebook.json"] ?: DeltaFormat.bad()), 65536)
        val clock = mapOf(owner to 1L); val pages = DeltaFormat.integer(meta.get("pages"), 1, 5000).toInt()
        val raw = DeltaFormat.Manifest(id, clock, files.map { DeltaFormat.FileRef(it.key, it.value) }.sortedWith(compareBy(DeltaFormat.utf8Order) { it.path }),
            List(pages) { DeltaFormat.Slot(it, DeltaFormat.birth(id, it), clock) }, emptyMap())
        val result = raw.copy(revisions = DeltaMerge.groups(image(raw), clock).filterKeys { !it.startsWith("slot/") }.mapValues { clock })
        result.bytes(); atomic(key, result.bytes()); return result
    }

    fun installSidecars(prior: DeltaFormat.Manifest, m: DeltaFormat.Manifest, reference: DeltaFormat.Ref?, folder: RemoteFolder, expected: String): Boolean {
        val before = prior.byPath
        val after = m.byPath
        if (DeltaChats.PATH in before && DeltaChats.PATH !in after) return false
        fun sidecar(path: String) = DeltaChats.isAttachment(path) || ReviewFiles.isPath(path)
        val changed = after.filter { (path, ref) ->
            (path == DeltaChats.PATH || sidecar(path)) && before[path]?.sha256 != ref.sha256
        }
        val removed = before.keys.filter { sidecar(it) && it !in after }
        if (removed.any { "file/$it" !in m.revisions }) return false
        val stage = directory.resolve("sidecars-${UUID.randomUUID()}")
        try {
            for ((path, ref) in changed) NotebookStage.link(file(ref, folder), stage.resolve(path))
            synchronized(NotebookChanges.lock) {
                if (NotebookChanges.revision(context.filesDir, m.id) != expected) return false
                val dir = storage.attachments(m.id)
                val touched = (changed.keys + removed).toTypedArray()
                if (touched.isNotEmpty()) {
                    dir.mkdirs()
                    NotebookChanges.willChange(context.filesDir, m.id, *touched)
                    for (path in changed.keys) Files.move(stage.resolve(path).toPath(),
                        dir.resolve(path.substringAfter('/')).toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                    for (path in removed) Files.deleteIfExists(dir.resolve(path.substringAfter('/')).toPath())
                    NotebookChanges.changed(context.filesDir, m.id, *touched)
                }
                val paths = m.files.associate { it.path to NotebookChanges.pathRevision(context.filesDir, m.id, it.path) }
                remember(m, paths, NotebookChanges.revision(context.filesDir,m.id), reference)
                if (DeltaChats.PATH in changed) importHistory(context, storage, m.id)
                return true
            }
        } finally { stage.deleteRecursively() }
    }

    fun install(manifest: DeltaFormat.Manifest, reference: DeltaFormat.Ref?, folder: RemoteFolder?,
                expected: String?, allowAway: Boolean = false, modified: Long? = null): Boolean {
        val id = manifest.id
        val image = image(manifest, folder); val meta = image.meta
        val directory = context.filesDir.resolve("sync-v2-install/$id").apply { mkdirs() }
        val ready = directory.resolve("ready").apply { mkdirs() }
        try {
            for ((path, ref) in manifest.byPath) {
                SyncGate.checkpoint()
                val source = file(ref, folder); val target = ready.resolve(path)
                if (!target.isFile) { target.parentFile!!.mkdirs(); try { Files.createLink(target.toPath(), source.toPath()) } catch (_: Exception) { source.copyTo(target) } }
            }
            image.order; image.hidden; image.recordings; image.deleted
            ready.resolve("ink").listFiles().orEmpty().forEach { InkCodec.decodeJson(it.readText()) }
            if (meta.getString("kind") == "PDF") {
                val prefix = ByteArray(1024); val n = ready.resolve("source.pdf").inputStream().use { it.read(prefix) }
                if (n < 5 || !String(prefix, 0, n, Charsets.ISO_8859_1).contains("%PDF-")) DeltaFormat.bad()
            }
            val prepared = storage.inkStore.prepare(ready.resolve("ink"), directory.resolve("binary"))
            storage.inkStore.flush(id = id)
            synchronized(NotebookChanges.lock) {
                if (NotebookChanges.isOpen(context.filesDir, id) || (!allowAway && DriveOnlyNotes(context).has(id)) ||
                    (expected != null && NotebookChanges.revision(context.filesDir, id) != expected)) return false
                val old = storage.notebooks().firstOrNull { it.id == id }
                val book = Notebook(id, meta.getString("name"), Kind.valueOf(meta.getString("kind")), meta.getString("folder"),
                    manifest.slots.size, (old?.page ?: 0).coerceIn(0, manifest.slots.lastIndex), modified ?: System.currentTimeMillis())
                val journal = JSONObject().put("scope", scope).put("manifest", JSONObject(manifest.bytes().toString(Charsets.UTF_8)))
                    .put("reference", reference?.json() ?: JSONObject.NULL).put("page", book.page).put("modified", book.modified)
                atomic(directory.resolve("journal.json"), DeltaFormat.canonical(journal))
                publish(context, storage, directory, book, prepared)
                val paths = manifest.files.associate { it.path to NotebookChanges.pathRevision(context.filesDir, id, it.path) }
                remember(manifest, paths, NotebookChanges.revision(context.filesDir, id), reference)
                importHistory(context, storage, id)
                DriveOnlyNotes(context).clear(id)
                directory.resolve("journal.json").delete()
            }
            return true
        } finally { if (!directory.resolve("journal.json").isFile) directory.deleteRecursively() }
    }
    companion object {
        private val recovered = mutableSetOf<String>()
        private val publishing = ThreadLocal.withInitial { false }
        fun atomic(file: File, bytes: ByteArray) {
            file.parentFile!!.mkdirs()
            val temp = File.createTempFile(".delta-", ".tmp", file.parentFile)
            try { temp.outputStream().use { it.write(bytes); it.fd.sync() }; Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING) }
            finally { temp.delete() }
        }
        fun reference(hash: String, size: Long, generation: Int, manifest: Boolean) = DeltaFormat.Ref(
            if (manifest) "penlens-manifest-v2-g$generation-$hash.json" else "penlens-chunk-v2-g$generation-$hash.bin", hash, size)
        fun metadata(book: Notebook): ByteArray = DeltaFormat.canonical(JSONObject().put("version", 1).put("id", book.id)
            .put("name", book.name).put("kind", book.kind.name).put("folder", book.folder).put("pages", book.pages))
        internal fun importHistory(context: Context, storage: LocalNotebooks, id: String) {
            val f = storage.attachments(id).resolve(kr.penlens.context.ConversationWire.NAME)
            if (f.isFile) kr.penlens.context.ConversationStore(context).importNoteHistory(id, f.readBytes())
        }
        private fun publish(context: Context, storage: LocalNotebooks, dir: File, book: Notebook, ink: File) {
            val old = dir.resolve("old").apply { mkdirs() }; val ready = dir.resolve("ready")
            fun swap(name: String, target: File) {
                val backup = old.resolve(name); val source = ready.resolve(name)
                val started = old.resolve("$name.started")
                if (!started.exists()) {
                    if (target.exists()) { backup.parentFile!!.mkdirs(); Files.move(target.toPath(), backup.toPath(), ATOMIC_MOVE) }
                    atomic(started, byteArrayOf(1))
                }
                if (source.exists()) { target.parentFile!!.mkdirs(); Files.move(source.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING) }
            }
            val wasPublishing = publishing.get(); publishing.set(true)
            try { DocumentTextRevisions.publication(book.id) {
                if (!old.resolve("attach.started").exists()) {
                    storage.attachments(book.id).listFiles().orEmpty().filter { it.name == "penlens-tutor-v1.json" && it.isFile }.forEach {
                        val target = ready.resolve("attach/${it.name}")
                        if (!target.exists()) { target.parentFile!!.mkdirs(); it.copyTo(target) }
                    }
                }
                swap("source.pdf", storage.pdf(book.id)); swap("attach", storage.attachments(book.id))
                val audio = storage.recordings(book.id); val next = ready.resolve("audio")
                if (!old.resolve("audio.started").exists()) next.mkdirs()
                audio.listFiles().orEmpty().filter { !it.name.matches(Regex("[0-9]{10,19}[.]m4a")) }.forEach { if (!old.resolve("audio.started").exists() && it.isFile && !next.resolve(it.name).exists()) it.copyTo(next.resolve(it.name)) }
                swap("audio", audio)
                if (ink.exists()) storage.inkStore.install(book.id, ink, old.resolve("binary"))
                storage.save(book); storage.addFolder(book.folder)
                NoteRecordings(context).recover(book.id, installed = true)
                NotebookChanges.changed(context.filesDir, book.id)
                storage.confirmPageLayout()
                DocumentTextRevisions.reloaded(book.id)
            } } finally { publishing.set(wasPublishing) }
        }
        fun recover(context: Context, storage: LocalNotebooks) = synchronized(NotebookChanges.lock) {
            if (publishing.get() || !recovered.add(context.filesDir.absolutePath)) return@synchronized
            context.filesDir.resolve("sync-v2-install").listFiles().orEmpty().forEach { dir ->
                val journal = dir.resolve("journal.json"); if (!journal.isFile) { dir.deleteRecursively(); return@forEach }
                val o = DeltaFormat.parse(journal.readBytes(), 16L shl 20)
                val m = DeltaFormat.manifest(o.getJSONObject("manifest"))
                val store = DeltaStore(context, storage, o.getString("scope")); val meta = store.image(m).meta
                val book = Notebook(m.id, meta.getString("name"), Kind.valueOf(meta.getString("kind")), meta.getString("folder"), m.slots.size, o.getInt("page"), o.getLong("modified"))
                publish(context, storage, dir, book, dir.resolve("binary"))
                store.remember(m, m.files.associate { it.path to NotebookChanges.pathRevision(context.filesDir, m.id, it.path) },
                    NotebookChanges.revision(context.filesDir, m.id), if (o.isNull("reference")) null else DeltaFormat.ref(o.getJSONObject("reference"), true))
                importHistory(context, storage, m.id)
                DriveOnlyNotes(context).clear(m.id); journal.delete(); dir.deleteRecursively()
            }
        }
    }
}
