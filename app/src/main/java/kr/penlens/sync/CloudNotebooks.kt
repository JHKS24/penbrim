package kr.penlens.sync

import kr.penlens.storage.DocumentTextRevisions
import kr.penlens.storage.NotebookChanges
import kr.penlens.storage.NotebookStage
import android.content.Context
import kr.penlens.domain.Kind
import kr.penlens.domain.Notebook
import kr.penlens.domain.Stroke
import kr.penlens.storage.InkCodec
import kr.penlens.storage.LocalNotebooks
import kr.penlens.storage.NoteRecordings
import kr.penlens.storage.RecordingDeletions
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode
import kr.penlens.error.ErrorLine
import kr.penlens.error.ErrorText
import kr.penlens.error.line

data class RestoreResult(val added: Int, val skipped: Int, val conflicts: Int)
data class SyncResult(val uploaded: Int, val added: Int, val skipped: Int, val conflicts: Int,
                      val updated: Int = 0, val removed: Int = 0, val deferred: Set<String> = emptySet(), val incremental: Boolean = false,
                      val heldUploads: Set<String> = emptySet(), val failed: Map<String, String> = emptyMap())

class CloudNotebooks(context: Context, private val storage: LocalNotebooks,
                     val macTranscription: MacTranscription = MacTranscription(context)) {
    private val context = context.applicationContext
    private val prefs = this.context.getSharedPreferences("cloud-notebooks-v1", Context.MODE_PRIVATE)
    private val documents get() = context.filesDir.resolve("documents")
    private val recordings get() = context.filesDir.resolve("recordings")
    private val backups get() = context.filesDir.resolve("sync-backup")
    private val recoveryArchive by lazy { ConflictArchive(this.context, storage) }
    internal fun hasRecovery(id: String) = context.filesDir.resolve("sync-v2/conflict-recovery/saved/$id").isFile
    internal fun restoreRecovery(id: String) = SyncGate.run { recoveryArchive.restore(id) }

    val driveOnly = DriveOnlyNotes(this.context)
    private data class Entry(val id: String, val host: String, val hash: String) {
        val name get() = "penlens-v1-$hash.zip"
    }
    private data class Index(val exists: Boolean, val etag: String?, val entries: List<Entry>)
    private data class Deletions(val exists: Boolean, val etag: String?, val rows: Map<String, Pair<String, Long>>)
    internal class Contention(line: ErrorLine = ErrorCode.BAK_557.line()) : CodedIOException(line)

    fun test(target: CloudTarget): Unit = SyncGate.run<Unit> {
        val (dav, scope) = open(target)
        if (!delta(dav, scope).active(false)) readIndex(dav)
    }

    fun upload(target: CloudTarget): Int = SyncGate.run {
        val (dav, scope, plain) = open(target)
        storage.flush()
        if (plain != null) {
            AIShareHooks.migrate(plain, dav).forEach { plain.delete(it) }
            macTranscription.migrate(plain, dav, "$scope/plain/${(target as GoogleDriveTarget).seal!!.id}")
        }
        return@run session { stage ->
            var uploaded = retrying { run(dav, scope, stage, pull = false).uploaded }
            if (target is GoogleDriveTarget && macTranscription.exchange(dav, scope) > 0)
                uploaded += retrying { run(dav, scope, stage, pull = false).uploaded }
            uploaded
        }
    }

    fun restore(target: CloudTarget): RestoreResult = SyncGate.run {
        val (dav, scope) = open(target)
        storage.flush()
        val incremental = delta(dav, scope)
        if (incremental.active(false)) {
            val result = incremental.run(true, emptySet()) { _, _, _ -> }
            result.failed.values.firstOrNull()?.let { throw ErrorText.exception(it) }
            return@run RestoreResult(result.added, result.skipped, result.conflicts)
        }
        return@run session { pullHistory(dav, it, scope) }
    }

    fun sync(target: CloudTarget): SyncResult = SyncGate.run {
        val (dav, scope, plain) = open(target)
        storage.flush()
        pruneBackups()
        val migrated = if (plain != null) AIShareHooks.migrate(plain, dav) + macTranscription.migrate(plain, dav, "$scope/plain/${(target as GoogleDriveTarget).seal!!.id}") else emptyList()
        return@run session { stage ->
            val result = retrying { run(dav, scope, stage, pull = true) }
            val extra = if (target is GoogleDriveTarget && macTranscription.exchange(dav, scope) > 0)
                retrying { run(dav, scope, stage, pull = false).uploaded } else 0
            result.copy(uploaded = result.uploaded + extra)
        }.also { plain?.let { folder -> cleanPlain(folder); migrated.forEach { folder.delete(it) } } }
    }

    private val pass = ThreadLocal<AutomaticPass>()
    private var automatic: AutomaticPass?
        get() = pass.get()
        set(value) = pass.set(value)
    private class AutomaticPass(val excluded: Set<String>, val progress: (Int, Int, Boolean) -> Unit, val stage: (SyncStage) -> Unit = {}) { var heartbeat = 0L }
    private data class IdleDrive(val target: GoogleDriveTarget, val drive: DriveFolder, val local: Long, val remote: Long, val heartbeat: Long)
    private var idleDrive: IdleDrive? = null

    internal fun syncAutomatic(target: CloudTarget, excluded: Set<String> = emptySet(),
                               received: (Set<String>) -> Unit = {}, force: Boolean = false, beforeSync: () -> Unit = {},
                               stage: (SyncStage) -> Unit = {},
                               progress: (Int, Int, Boolean) -> Unit = { _, _, _ -> }): SyncResult = SyncGate.run {
        val previous = idleDrive?.takeIf { it.target === target }
        idleDrive = null
        val local = NotebookChanges.syncVersion(context.filesDir)
        var remote: Long? = null
        if (!force && excluded.isEmpty() && previous != null && previous.local == local &&
            System.currentTimeMillis() - previous.heartbeat in 0 until SyncCapabilities.HEARTBEAT_MS) {
            remote = previous.drive.pollChanges()
            if (previous.remote == remote) {
                idleDrive = previous
                return@run SyncResult(0, 0, 0, 0, incremental = true)
            }
        }
        beforeSync()
        val drive = (target as? GoogleDriveTarget)?.let {
            previous?.drive ?: DriveFolder(it).also { d -> d.indexed(context.filesDir.resolve("sync-index/${driveScope(d)}")) }
        }
        if (drive != null && remote == null) remote = drive.pollChanges()
        automatic = AutomaticPass(excluded, progress, stage)
        try {
            val (dav, scope, plain) = open(target, drive)
            pruneBackups()
            val migrated = if (plain != null) AIShareHooks.migrate(plain, dav) + macTranscription.migrate(plain, dav, "$scope/plain/${(target as GoogleDriveTarget).seal!!.id}") else emptyList()
            session { stage ->
                val result = NotebookChanges.receiving(received) { run(dav, scope, stage, pull = true) }
                val imported = mutableSetOf<String>()
                if (target is GoogleDriveTarget && macTranscription.exchange(dav, scope) {
                        imported += it; received(setOf(it))
                    } > 0) {
                    automatic = AutomaticPass((excluded - imported) + result.failed.keys, progress, automatic!!.stage)
                    val extra = run(dav, scope, stage, pull = false)
                    result.copy(uploaded = result.uploaded + extra.uploaded, deferred = result.deferred + extra.deferred,
                        heldUploads = result.heldUploads + extra.heldUploads, failed = result.failed + extra.failed)
                } else result
            }.also { result ->
                plain?.let { folder -> cleanPlain(folder); migrated.forEach { folder.delete(it) } }
                val heartbeat = automatic!!.heartbeat
                if (drive != null && remote != null && heartbeat > 0 && result.incremental && excluded.isEmpty() &&
                    result.deferred.isEmpty() && result.heldUploads.isEmpty() && result.failed.isEmpty())
                    idleDrive = IdleDrive(target as GoogleDriveTarget, drive, local, remote, heartbeat)
            }
        } finally { automatic = null }
    }

    private data class Opened(val folder: RemoteFolder, val scope: String, val plain: RemoteFolder?)

    private fun open(target: CloudTarget, polled: DriveFolder? = null): Opened = when (target) {
        is WebDavConfig -> {
            val scope = cloudScope(target)
            val dav = WebDav(target, context.filesDir.resolve("sync-index/$scope")).also { it.checkCollection(); it.objects(true) }
            Opened(MetadataFolder(dav, context.cacheDir.resolve("sync-meta-$scope")), scope, null)
        }
        is GoogleDriveTarget -> {
            val drive = polled ?: DriveFolder(target)
            val scope = driveScope(drive)
            if (polled == null) drive.indexed(context.filesDir.resolve("sync-index/$scope")).pollChanges()
            val cached = MetadataFolder(drive, context.cacheDir.resolve("sync-meta-$scope"))
            val ring = readKeyring(cached)
            val seal = target.seal
            if (ring == null && prefs.contains("unseal/$scope")) SyncGate.attempt { sweepSealed(drive, scope) }
            val opened = when {
                ring == null && seal == null -> Opened(cached, scope, null)
                ring == null -> throw DriveUnsealed()
                seal == null || seal.id != ring.id -> throw DriveLocked()
                else -> Opened(EncryptedFolder(cached, seal), scope, drive)
            }
            if (seal != null && ring != null && drive.get(DeltaFormat.FORMAT, DeltaFormat.MAX_CONTROL).code == 200) {
                val ai = AIShareHooks.migrate(drive, opened.folder)
                val names = DeltaMigration(drive, opened.folder, context.filesDir.resolve("sync-v2-migration/$scope/plain-${seal.id}")).run()
                val transcripts = macTranscription.migrate(drive, opened.folder, "$scope/plain/${seal.id}")
                (names + ai).forEach { drive.delete(it) }; transcripts.forEach { drive.delete(it) }
                context.filesDir.resolve("sync-v2-migration/$scope/plain-${seal.id}").deleteRecursively()
            }
            mode(scope, ring?.id ?: "plain")
            AIShareHooks.exchange(context.filesDir, opened.folder, scope)
            opened
        }
    }

    data class DriveBackup(val keyring: String?, val hasNotes: Boolean)

    fun inspect(target: GoogleDriveTarget): DriveBackup = SyncGate.run {
        val drive = DriveFolder(target)
        val ring = readKeyring(drive)
        return@run DriveBackup(ring?.id, ring != null || drive.get(DeltaFormat.FORMAT, DeltaFormat.MAX_CONTROL).code == 200 || readIndex(drive).entries.isNotEmpty())
    }

    fun unlock(target: GoogleDriveTarget, passphrase: String): DriveSeal = SyncGate.run {
        val ring = readKeyring(DriveFolder(target)) ?: throw CodedIOException(ErrorCode.BAK_503)
        return@run ring.unlock(passphrase) ?: throw CodedIOException(ErrorCode.ENC_003)
    }

    fun encrypt(target: GoogleDriveTarget, passphrase: String, onSeal: (DriveSeal) -> Unit): Unit = SyncGate.run<Unit> {
        SyncGate.invalidatePass()
        val drive = DriveFolder(target)
        val scope = driveScope(drive)
        drive.indexed(context.filesDir.resolve("sync-index/$scope")); drive.objects(true)
        if (readKeyring(drive) != null) throw CodedIOException(ErrorCode.BAK_504)
        if (drive.get(DeltaFormat.FORMAT, DeltaFormat.MAX_CONTROL).code == 200) {
            val (ring, seal) = Keyring.create(passphrase)
            if (drive.putIndex(Keyring.NAME, ring.json(), null) == 412) throw Contention()
            onSeal(seal)
            val sealed = EncryptedFolder(drive, seal)
            val ai = AIShareHooks.migrate(drive, sealed)
            val names = DeltaMigration(drive, sealed, context.filesDir.resolve("sync-v2-migration/$scope/plain-${seal.id}")).run()
            val transcripts = macTranscription.migrate(drive, sealed, "$scope/plain/${seal.id}")
            mode(scope, seal.id)
            (names + ai).forEach { drive.delete(it) }; transcripts.forEach { drive.delete(it) }
            context.filesDir.resolve("sync-v2-migration/$scope/plain-${seal.id}").deleteRecursively()
            return@run
        }
        storage.flush()
        pruneBackups()
        mode(scope, "plain")
        session { stage -> retrying { run(drive, scope, stage, pull = true) } }
        reviveAll(drive, scope)
        val tombstones = drive.get(DELETIONS_NAME, INDEX_MAX)
        val (ring, seal) = Keyring.create(passphrase)
        if (drive.putIndex(Keyring.NAME, ring.json(), null) == 412)
            throw CodedIOException(ErrorCode.BAK_504)
        onSeal(seal)
        val sealed = EncryptedFolder(drive, seal)
        val transcriptions = macTranscription.migrate(drive, sealed, "$scope/plain/${seal.id}")
        val ai = AIShareHooks.migrate(drive, sealed)
        if (tombstones.code == 200 && sealed.get(DELETIONS_NAME, INDEX_MAX).code == 404)
            sealed.putIndex(DELETIONS_NAME, tombstones.data, null)
        mode(scope, seal.id)
        session { stage -> retrying { run(sealed, scope, stage, pull = true) } }
        cleanPlain(drive)
        transcriptions.forEach { drive.delete(it) }
        ai.forEach { drive.delete(it) }
    }

    fun decrypt(target: GoogleDriveTarget, onPlain: () -> Unit): Unit = SyncGate.run<Unit> {
        SyncGate.invalidatePass()
        val seal = target.seal ?: throw DriveLocked()
        val drive = DriveFolder(target)
        val scope = driveScope(drive)
        drive.indexed(context.filesDir.resolve("sync-index/$scope")); drive.objects(true)
        val ring = readKeyring(drive) ?: throw DriveUnsealed()
        if (ring.id != seal.id) throw DriveLocked()
        val sealed = EncryptedFolder(drive, seal)
        prefs.edit().putString("unseal/$scope", seal.id).apply()
        if (sealed.get(DeltaFormat.FORMAT, DeltaFormat.MAX_CONTROL).code == 200) {
            storage.flush()
            session { stage -> retrying { run(sealed, scope, stage, pull = true) } }
            reviveAll(sealed, scope)
            val ai = AIShareHooks.migrate(sealed, drive)
            val names = DeltaMigration(sealed, drive, context.filesDir.resolve("sync-v2-migration/$scope/${seal.id}-plain")).run()
            val transcripts = macTranscription.migrate(sealed, drive, "$scope/${seal.id}/plain")
            drive.delete(Keyring.NAME); onPlain(); mode(scope, "plain")
            (names + ai).forEach { sealed.delete(it) }; transcripts.forEach { sealed.delete(it) }
            context.filesDir.resolve("sync-v2-migration/$scope/${seal.id}-plain").deleteRecursively()
            sweepSealed(drive, scope)
            return@run
        }
        storage.flush()
        pruneBackups()
        session { stage -> retrying { run(sealed, scope, stage, pull = true) } }
        reviveAll(sealed, scope)
        val tombstones = sealed.get(DELETIONS_NAME, INDEX_MAX)
        macTranscription.migrate(sealed, drive, "$scope/${seal.id}/plain")
        AIShareHooks.migrate(sealed, drive)
        drive.delete(Keyring.NAME)
        onPlain()
        if (tombstones.code == 200 && drive.get(DELETIONS_NAME, INDEX_MAX).code == 404)
            drive.putIndex(DELETIONS_NAME, tombstones.data, null)
        mode(scope, "plain")
        session { stage -> retrying { run(drive, scope, stage, pull = true) } }
        sweepSealed(drive, scope)
    }

    fun changePassphrase(target: GoogleDriveTarget, passphrase: String): Unit = SyncGate.run<Unit> {
        val seal = target.seal ?: throw DriveLocked()
        val drive = DriveFolder(target)
        val reply = drive.get(Keyring.NAME, KEYRING_MAX)
        if (reply.code == 404) throw DriveUnsealed()
        val ring = Keyring.parse(reply.data)
        if (ring.id != seal.id) throw DriveLocked()
        if (drive.putIndex(Keyring.NAME, ring.rewrap(seal, passphrase).json(), reply.tag) == 412)
            throw CodedIOException(ErrorCode.BAK_505)
    }

    fun wipeSealed(target: GoogleDriveTarget): Unit = SyncGate.run<Unit> {
        SyncGate.invalidatePass()
        val drive = DriveFolder(target)
        drive.delete(Keyring.NAME)
        removeSealed(drive)
    }

    private fun removeSealed(drive: DriveFolder) =
        drive.names().filter { it.startsWith("penlens-e1-") }.forEach { SyncGate.attempt { drive.delete(it) } }

    private fun sweepSealed(drive: DriveFolder, scope: String) {
        val stale = drive.names().filter { it.startsWith("penlens-e1-") }
        if (readKeyring(drive) == null && stale.count { SyncGate.attempt { drive.delete(it) }.isFailure } > 0) return
        prefs.edit().remove("unseal/$scope").apply()
    }

    private fun cleanPlain(plain: RemoteFolder) {
        SyncGate.attempt {
            val index = readIndex(plain)
            if (index.exists) index.entries.map { it.name }.distinct().forEach { SyncGate.attempt { plain.delete(it) } }
            plain.delete(DELETIONS_NAME)
            plain.delete(INDEX_NAME)
        }
    }

    private fun readKeyring(drive: RemoteFolder): Keyring? {
        val reply = drive.get(Keyring.NAME, KEYRING_MAX)
        return if (reply.code == 404) null else Keyring.parse(reply.data)
    }

    private fun driveScope(drive: DriveFolder) =
        sha256("google-drive\n${drive.account(cached = true).id}".toByteArray(StandardCharsets.UTF_8))

    private fun mode(scope: String, id: String) {
        if ((prefs.getString("mode/$scope", null) ?: "plain") == id) return
        val edit = prefs.edit()
        prefs.all.keys.filter { it.startsWith("mine/$scope/") }.forEach { edit.remove(it) }
        edit.putString("mode/$scope", id).apply()
    }

    fun forget(id: String) {
        val hash = prefs.all.entries.firstOrNull { it.key.startsWith("base/") && it.key.endsWith("/$id") }?.value as? String
        prefs.edit().putString("tomb/$id", hash ?: "").remove("snap/$id").apply()
        NotebookChanges.changed(context.filesDir, id)
        driveOnly.clear(id)
    }

    private fun <T> retrying(work: () -> T): T {
        var attempt = 0
        while (true) {
            try { return work() } catch (busy: Contention) { if (++attempt >= 4) throw busy; Thread.sleep(250L shl (attempt - 1)) }
        }
    }

    private fun <T> session(work: (File) -> T): T {
        SyncGate.invalidatePass()
        context.cacheDir.listFiles().orEmpty().filter { it.name.matches(Regex("cloud-[a-f0-9-]{36}")) }
            .forEach { it.deleteRecursively() }
        val stage = context.cacheDir.resolve("cloud-${UUID.randomUUID()}")
        if (!stage.mkdir()) throw CodedIOException(ErrorCode.BAK_506)
        return try { work(stage) } finally { stage.deleteRecursively() }
    }

    private fun host(): String = SyncInstallation.host(context)

    private fun base(scope: String, id: String): String? =
        prefs.getString("base/$scope/$id", null) ?: prefs.getString("imported/$scope/$id", null)

    private fun delta(dav: RemoteFolder, scope: String) = DeltaSync(context, storage, dav, scope)

    fun enableIncremental(target: CloudTarget): Unit = SyncGate.run<Unit> {
        SyncGate.invalidatePass()
        val (dav, scope) = open(target)
        delta(dav, scope).enable()
    }

    internal fun incremental(target: CloudTarget): Boolean = when (target) {
        is WebDavConfig -> prefs.getBoolean("delta/${cloudScope(target)}", false)
        is GoogleDriveTarget -> target.accountId?.let { prefs.getBoolean("delta/${sha256("google-drive\n$it".toByteArray(StandardCharsets.UTF_8))}", false) } ?: false
    }

    private fun run(dav: RemoteFolder, scope: String, stage: File, pull: Boolean): SyncResult {
        val issues = linkedMapOf<String, String>()
        val excluded = automatic?.excluded.orEmpty()
        val conversations = kr.penlens.context.ConversationStore(context)
        for (book in storage.notebooks()) {
            if (book.id in excluded || driveOnly.has(book.id)) continue
            try { conversations.migrateHistories(listOf(book.id)) }
            catch (error: Exception) { SyncRetry.record(issues, book.id, error) }
        }
        fun done(result: SyncResult): SyncResult {
            issues.putAll(result.failed)
            if (issues.isEmpty()) return result
            if (automatic == null) throw ErrorText.exception(issues.values.first())
            return result.copy(failed = issues)
        }
        val incremental = delta(dav, scope)
        val active = incremental.active(false)
        SyncCapabilities.check(context, incremental, alreadyV2 = active)
        if (active || incremental.active(false)) {
            val result = incremental.run(pull, excluded + issues.keys, stage = automatic?.stage ?: {}, progress = automatic?.progress ?: { _, _, _ -> })
            automatic?.heartbeat = incremental.heartbeat
            return done(result)
        }
        val host = host()
        val index = readIndex(dav)
        if (index.exists && index.etag == null) throw CodedIOException(ErrorCode.BAK_507)
        val deletions = if (pull) readDeletions(dav) else Deletions(false, null, emptyMap())
        val latest = index.entries.associateBy { it.id }
        val ownLast = index.entries.filter { it.host == host }.associateBy { it.id }
        val tombs = prefs.all.filterKeys { it.startsWith("tomb/") }.mapKeys { it.key.removePrefix("tomb/") }
            .mapValues { it.value as? String ?: "" }
        val agreed = mutableMapOf<String, String>()
        var added = 0; var skipped = 0; var conflicts = 0; var updated = 0; var removed = 0
        val deferred = mutableSetOf<String>()
        val fresh = mutableSetOf<String>()
        if (pull) settle(dav, scope, stage, latest, deletions, agreed, fresh, deferred).let { (kept, gone) ->
            skipped += kept; removed += gone; updated += fresh.size
        }
        val away = driveOnly.ids()
        val books = storage.notebooks().filter { it.id !in tombs && it.id !in away }
        val trashed = storage.trashed()
        val zips = mutableMapOf<String, File>()
        val push = mutableListOf<Entry>()
        val copies = mutableListOf<Notebook>()

        for (book in books) try {
            SyncGate.checkpoint()
            if (book.id in excluded || book.id in issues) continue
            storage.inkStore.flush(id = book.id)
            val local = localHash(book, stage, zips, dav is EncryptedFolder)
            val base = base(scope, book.id) ?: ownLast[book.id]?.hash
            val remote = latest[book.id]
            if (NotebookChanges.isOpen(context.filesDir, book.id) &&
                ((remote != null && remote.hash != local && remote.hash != base) ||
                    (remote == null && book.id in deletions.rows))) {
                deferred += book.id
                continue
            }
            fun keepBoth(remote: Entry) {
                val created = importCopy(remote, dav, stage, scope)
                val copy = created ?: storage.notebooks().firstOrNull { it.id == conflictId(remote.hash) }
                if (copy != null) {
                    val beforeCopy = if (created == null) localHash(copy, stage, zips, dav is EncryptedFolder) else null
                    synchronized(NotebookChanges.lock) {
                        if (NotebookChanges.isOpen(context.filesDir, book.id) || NotebookChanges.isOpen(context.filesDir, copy.id)) throw Contention()
                        val deleted = RecordingDeletions.read(storage.attachments(book.id)) + RecordingDeletions.read(storage.attachments(copy.id))
                        val names = NoteRecordings(context)
                        names.mergeDeletions(book.id, deleted)
                        names.mergeDeletions(copy.id, deleted)
                    }
                    if (created != null) { conflicts++; copies += copy }
                    val hash = localHash(copy, stage, zips, dav is EncryptedFolder)
                    if (created != null || hash != beforeCopy) push += Entry(copy.id, host, hash)
                }
                push += Entry(book.id, host, localHash(book, stage, zips, dav is EncryptedFolder))
            }
            val mine = prefs.getString("mine/$scope/${book.id}", null)
            val lost = pull && remote != null && mine != null && mine != ownLast[book.id]?.hash &&
                remote.hash != mine && deletions.rows[book.id] == null
            val parked = prefs.getString("gone/$scope/${book.id}", null)
            if (parked != null && (remote != null || parked != local || book.id !in trashed))
                prefs.edit().remove("gone/$scope/${book.id}").apply()
            when {
                remote == null -> {
                    val gone = deletions.rows[book.id]?.first
                    if (pull && gone != null && base != null && local == base && (gone.isEmpty() || gone == base)) {
                        val applied = synchronized(NotebookChanges.lock) {
                            if (NotebookChanges.isOpen(context.filesDir, book.id)) return@synchronized false
                            if (snapshotSignature(storage.notebooks().first { it.id == book.id }, dav is EncryptedFolder) !=
                                prefs.getString("snap/${book.id}", null)?.substringBefore('\n')) throw Contention()
                            if (book.id !in trashed) {
                                storage.moveToTrash(book.id)
                                NotebookChanges.changed(context.filesDir, book.id)
                            }
                            true
                        }
                        if (!applied) { deferred += book.id; continue }
                        prefs.edit().remove("base/$scope/${book.id}").remove("imported/$scope/${book.id}")
                            .remove("mine/$scope/${book.id}").putString("gone/$scope/${book.id}", local).apply()
                        removed++
                    } else if (parked == local && book.id in trashed) skipped++
                    else push += Entry(book.id, host, local)
                }
                remote.hash == local -> { agreed[book.id] = local; if (book.id !in fresh) skipped++ }
                !pull -> if (base == null || remote.hash == base || ownLast[book.id]?.hash == remote.hash) push += Entry(book.id, host, local)
                lost -> keepBoth(remote)
                base != null && local == base -> {
                    if (!replace(book, remote, dav, stage)) { deferred += book.id; continue }
                    agreed[book.id] = remote.hash
                    zips.remove(book.id)
                    prefs.edit().remove("snap/${book.id}").apply()
                    updated++
                    val fresh = storage.notebooks().first { it.id == book.id }
                    val merged = localHash(fresh, stage, zips, dav is EncryptedFolder)
                    if (merged != remote.hash) push += Entry(book.id, host, merged)
                }
                base != null && remote.hash == base -> push += Entry(book.id, host, local)
                else -> keepBoth(remote)
            }
        } catch (error: Exception) { SyncRetry.record(issues, book.id, error) }
        if (pull) {
            val owned = storage.notebooks().map { it.id }.toMutableSet()
            for ((id, entry) in latest) try {
                if (id in owned || id in excluded || id in issues) continue
                val tomb = tombs[id]
                if (tomb != null && (tomb.isEmpty() || tomb == entry.hash || index.entries.any { it.id == id && it.hash == tomb })) {
                    skipped++; continue
                }
                if (deletions.rows[id]?.first?.let { it.isEmpty() || it == entry.hash } == true) { skipped++; continue }
                val restored = download(entry, dav, stage) { source, temp -> unpack(source, entry, id, false, temp) }
                owned += restored.id
                agreed[id] = entry.hash
                if (tomb != null) prefs.edit().remove("tomb/$id").apply()
                added++
            } catch (error: Exception) { SyncRetry.record(issues, id, error) }
        }
        val erased: Map<String, String> = if (pull) tombs - excluded - issues.keys else emptyMap()
        val stale = ownLast.filter { (id, row) -> latest[id]?.let { it.hash != row.hash && agreed[id] == it.hash } == true }.keys
        if (erased.isNotEmpty()) publishDeletions(dav, deletions, erased)
        val uploaded = publish(dav, index, push, erased, stale, zips, stage, storage.notebooks(), issues)
        val edit = prefs.edit()
        (agreed + push.associate { it.id to it.hash }).forEach { (id, hash) ->
            edit.putString("base/$scope/$id", hash).remove("imported/$scope/$id")
        }
        stale.forEach { edit.remove("mine/$scope/$it") }
        push.forEach { edit.putString("mine/$scope/${it.id}", it.hash) }
        erased.keys.forEach { edit.remove("tomb/$it").remove("base/$scope/$it").remove("mine/$scope/$it") }
        edit.apply()
        return done(SyncResult(uploaded, added, skipped, conflicts, updated, removed, deferred))
    }

    private fun publish(dav: RemoteFolder, index: Index, push: MutableList<Entry>, erased: Map<String, String>, stale: Set<String>,
                        zips: MutableMap<String, File>, stage: File, books: List<Notebook>, issues: MutableMap<String, String>): Int {
        val host = host()
        val anchor = mutableMapOf<String, Int>()
        index.entries.forEachIndexed { i, row -> erased[row.id]?.let { if (row.host == host || row.hash == it) anchor[row.id] = i } }
        fun gone(i: Int, row: Entry) = anchor[row.id]?.let { i <= it } == true
        if (push.isEmpty() && stale.isEmpty() && anchor.isEmpty()) return 0
        val known = index.entries.mapTo(mutableSetOf()) { it.hash }
        for ((done, entry) in push.withIndex()) try {
            SyncGate.checkpoint()
            automatic?.progress?.invoke(done, push.size, true)
            if (entry.hash in known) continue
            val file = zips[entry.id] ?: stage.resolve("push-${entry.id}.zip").also { out ->
                val book = books.first { it.id == entry.id }
                if (snapshot(book, out, dav is EncryptedFolder) != entry.hash) {
                    prefs.edit().remove("snap/${entry.id}").apply()
                    throw Contention()
                }
                zips[entry.id] = out
            }
            if (dav.putNew(entry.name, file) == 412) {
                val check = stage.resolve("verify.zip")
                dav.download(entry.name, check, FILE_MAX)
                if (sha256(check) != entry.hash) throw CodedIOException(ErrorCode.BAK_508)
            }
            known.add(entry.hash)
        } catch (error: Exception) { SyncRetry.record(issues, entry.id, error) }
        if (issues.isNotEmpty()) {
            for ((id, prior) in index.entries.associateBy { it.id }) {
                issues[conflictId(prior.hash)]?.let { issues[id] = it }
            }
            push.removeAll { it.id in issues }
            if (push.isEmpty() && stale.isEmpty() && anchor.isEmpty()) return 0
        }
        val pushed = push.map { it.id }.toSet()
        val kept = index.entries.filterIndexed { i, it -> !((it.host == host && (it.id in pushed || it.id in stale)) || gone(i, it)) }
        val combined = kept + push
        if (combined.size > ENTRY_MAX) throw CodedIOException(ErrorCode.BAK_509)
        val records = JSONArray()
        combined.forEach { records.put(JSONObject().put("id", it.id).put("host", it.host).put("sha256", it.hash)) }
        val bytes = JSONObject().put("version", 1).put("entries", records).toString().toByteArray(StandardCharsets.UTF_8)
        if (bytes.size > INDEX_MAX) throw CodedIOException(ErrorCode.BAK_510)
        if (dav.putIndex(INDEX_NAME, bytes, index.etag) == 412) throw Contention()
        val confirmed = readIndex(dav)
        if (!confirmed.entries.containsAll(push)) throw CodedIOException(ErrorCode.BAK_511)
        val live = confirmed.entries.mapTo(mutableSetOf()) { it.hash }
        index.entries.filter { it.hash !in live }.map { it.name }.distinct().forEach { name ->
            SyncGate.attempt { dav.delete(name) }
        }
        return push.size
    }

    private fun readDeletions(dav: RemoteFolder): Deletions {
        val response = dav.get(DELETIONS_NAME, INDEX_MAX)
        if (response.code == 404) return Deletions(false, null, emptyMap())
        return try {
            val json = JSONObject(String(response.data, StandardCharsets.UTF_8))
            if (json.getInt("version") != 1) return Deletions(true, response.tag, emptyMap())
            val rows = json.getJSONArray("deleted")
            Deletions(true, response.tag, (0 until minOf(rows.length(), DELETIONS_MAX)).associate { i ->
                val item = rows.getJSONObject(i)
                val id = item.getString("id")
                if (!ID.matches(id)) throw CodedIOException(ErrorCode.BAK_512)
                id to (item.optString("sha256", "") to item.optLong("at", 0L))
            })
        } catch (_: org.json.JSONException) { throw CodedIOException(ErrorCode.BAK_513) }
    }

    private fun publishDeletions(dav: RemoteFolder, current: Deletions, tombs: Map<String, String>) {
        var state = current
        repeat(4) {
            val merged = LinkedHashMap(state.rows)
            val now = System.currentTimeMillis()
            tombs.forEach { (id, hash) -> merged[id] = hash to now }
            val rows = JSONArray()
            merged.entries.sortedByDescending { it.value.second }.take(DELETIONS_MAX).forEach { (id, v) ->
                rows.put(JSONObject().put("id", id).put("sha256", v.first).put("at", v.second))
            }
            val bytes = JSONObject().put("version", 1).put("deleted", rows).toString().toByteArray(StandardCharsets.UTF_8)
            if (state.exists && state.etag == null) throw CodedIOException(ErrorCode.BAK_514)
            if (dav.putIndex(DELETIONS_NAME, bytes, if (state.exists) state.etag else null) != 412) return
            state = readDeletions(dav)
        }
        throw Contention()
    }

    private fun localHash(book: Notebook, stage: File, zips: MutableMap<String, File>, sealed: Boolean): String {
        val signature = synchronized(NotebookChanges.lock) {
            NoteRecordings(context).recover(book.id)
            snapshotSignature(storage.notebooks().first { it.id == book.id }, sealed)
        }
        prefs.getString("snap/${book.id}", null)?.let { cached ->
            val (sig, hash) = cached.split('\n', limit = 2).let { it.getOrNull(0) to it.getOrNull(1) }
            if (sig == signature && hash != null && HASH.matches(hash)) return hash
        }
        val out = stage.resolve("push-${book.id}.zip")
        var captured = signature
        val hash = snapshot(book, out, sealed) { captured = snapshotSignature(it, sealed) }
        zips[book.id] = out
        prefs.edit().putString("snap/${book.id}", "$captured\n$hash").apply()
        return hash
    }

    private fun preserveAbsentTutor(local: File, staged: File) {
        local.listFiles().orEmpty().filter { it.isFile && it.name == "penlens-tutor-v1.json" }.forEach {
            val target = staged.resolve(it.name)
            if (!target.exists()) { staged.mkdirs(); it.copyTo(target) }
        }
    }

    private fun snapshotSignature(book: Notebook, sealed: Boolean): String = sealed.toString() + signature(book)

    private fun signature(book: Notebook): String {
        fun list(dir: File, keep: (File) -> Boolean) = dir.listFiles().orEmpty().filter { it.isFile && keep(it) }
            .sortedBy { it.name }.joinToString(",") { "${it.name}:${it.length()}:${it.lastModified()}" }
        val pdf = storage.pdf(book.id)
        return listOf(SNAPSHOT_FORMAT, NotebookChanges.revision(context.filesDir, book.id), book.id, book.name, book.kind.name, book.folder, book.pages.toString(),
            if (pdf.isFile) "${pdf.length()}:${pdf.lastModified()}" else "-",
            list(documents.resolve("${book.id}-attachments")) { safeAttachment(it.name) },
            list(recordings.resolve(book.id)) { RECORDING.matches(it.name) },
            storage.inkStore.signature(book.id)).joinToString("|").let { sha256(it.toByteArray(StandardCharsets.UTF_8)) }
    }

    internal fun snapshot(book: Notebook, out: File, sealed: Boolean = false, captured: (Notebook) -> Unit = {}): String {
        if (driveOnly.has(book.id)) throw CodedIOException(ErrorCode.BAK_515)
        return storage.stage(book.id, out.parentFile!!, captured).use { source -> snapshot(source, out, sealed) }
    }

    internal fun snapshot(source: NotebookStage, out: File, sealed: Boolean = false): String {
        val book = source.book
        if (driveOnly.has(book.id)) throw CodedIOException(ErrorCode.BAK_515)
        if (!ID.matches(book.id) || book.pages !in 1..PAGE_MAX)
            throw CodedIOException(ErrorCode.BAK_516)
        val meta = JSONObject().put("version", 1).put("id", book.id)
            .put("name", book.name).put("kind", book.kind.name).put("folder", book.folder).put("pages", book.pages)
        var total = 0L
        out.outputStream().buffered().use { outer ->
            ZipOutputStream(outer).use { zip ->
                fun entry(name: String, open: () -> java.io.InputStream) {
                    val crc = CRC32()
                    val size = open().use { input ->
                        val sink = object : java.io.OutputStream() {
                            override fun write(b: Int) { crc.update(b) }
                            override fun write(b: ByteArray, off: Int, count: Int) { crc.update(b, off, count) }
                        }
                        limitedCopy(input, sink, FILE_MAX - total)
                    }
                    zip.putNextEntry(ZipEntry(name).apply {
                        time = 0L
                        method = ZipEntry.STORED
                        this.size = size
                        compressedSize = size
                        this.crc = crc.value
                    })
                    open().use { total += limitedCopy(it, zip, FILE_MAX - total) }
                    zip.closeEntry()
                }
                entry("notebook.json") { meta.toString().byteInputStream() }
                if (book.kind == Kind.PDF) {
                    val pdf = source.pdf
                    if (!pdf.isFile) throw CodedIOException(ErrorCode.BAK_517)
                    entry("source.pdf", pdf::inputStream)
                }
                for (page in 0 until book.pages) {
                    val ink = source.ink(page)
                    if (ink.isNotEmpty()) {
                        val bytes = InkCodec.wire(ink).toByteArray(StandardCharsets.UTF_8)
                        if (bytes.size > ITEM_MAX) throw CodedIOException(ErrorCode.BAK_518)
                        entry("ink/$page.json") { bytes.inputStream() }
                    }
                }
                source.attachments.listFiles().orEmpty().sortedBy { it.name }.forEach {
                    if (!it.isFile || !safeAttachment(it.name) || it.canonicalFile.parentFile != it.parentFile.canonicalFile)
                        throw CodedIOException(ErrorCode.BAK_519)
                    entry("attach/${it.name}") { it.inputStream() }
                }
                source.recordings.listFiles().orEmpty().filter { RECORDING.matches(it.name) }.sortedBy { it.name }.forEach {
                    if (!it.isFile || it.canonicalFile.parentFile != it.parentFile.canonicalFile)
                        throw CodedIOException(ErrorCode.BAK_520)
                    entry("audio/${it.name}") { it.inputStream() }
                }
            }
        }
        if (out.length() > FILE_MAX) throw CodedIOException(ErrorCode.BAK_521)
        return sha256(out)
    }

    private fun conflictId(hash: String) =
        UUID.nameUUIDFromBytes(("penlens-conflict-v1:$hash").toByteArray(StandardCharsets.UTF_8)).toString()

    private fun importCopy(remote: Entry, dav: RemoteFolder, stage: File, scope: String): Notebook? {
        val id = conflictId(remote.hash)
        if (storage.notebooks().any { it.id == id }) return null
        val copy = download(remote, dav, stage) { source, temp ->
            synchronized(NotebookChanges.lock) {
                if (NotebookChanges.isOpen(context.filesDir, remote.id)) throw Contention()
                unpack(source, remote, id, true, temp, RecordingDeletions.read(storage.attachments(remote.id)))
            }
        }
        prefs.edit().putString("imported/$scope/$id", remote.hash).apply()
        return copy
    }

    private fun <T> download(entry: Entry, dav: RemoteFolder, stage: File, progress: ((Long) -> Unit)? = null,
                             use: (File, File) -> T): T {
        val source = stage.resolve("pull.zip")
        automatic?.progress?.invoke(0, 1, false)
        dav.download(entry.name, source, FILE_MAX, progress)
        if (sha256(source) != entry.hash) throw CodedIOException(ErrorCode.BAK_522)
        val temp = stage.resolve(UUID.randomUUID().toString())
        if (!temp.mkdir()) throw CodedIOException(ErrorCode.BAK_506)
        return try { use(source, temp) } finally { temp.deleteRecursively() }
    }

    private fun replace(book: Notebook, remote: Entry, dav: RemoteFolder, stage: File): Boolean =
        download(remote, dav, stage) { source, temp ->
            val staged = read(source, remote, temp)
            if (staged.kind != book.kind) throw CodedIOException(ErrorCode.BAK_523)
            val incomingInk = storage.inkStore.prepare(staged.ink, temp.resolve("binary-ink"))
            val backup = backups.resolve("${book.id}-${UUID.randomUUID()}")
            if (!backup.mkdirs()) throw CodedIOException(ErrorCode.BAK_524)
            var publishing = false
            try {
                storage.stage(book.id, temp).use { frozen ->
                    val inkBackup = backup.resolve("ink").apply { mkdirs() }
                    for (page in 0 until frozen.book.pages) {
                        val ink = frozen.ink(page)
                        if (ink.isNotEmpty()) inkBackup.resolve("$page.json").writeText(InkCodec.wire(ink))
                    }
                    synchronized(NotebookChanges.lock) {
                        if (NotebookChanges.isOpen(context.filesDir, book.id)) return@download false
                        val hashed = prefs.getString("snap/${book.id}", null)?.substringBefore('\n')
                        val now = storage.notebooks().firstOrNull { it.id == book.id }
                        if (hashed == null || now == null || snapshotSignature(now, dav is EncryptedFolder) != hashed) throw Contention()
                        val pdf = storage.pdf(book.id)
                        val attachments = documents.resolve("${book.id}-attachments")
                        publishing = true
                        DocumentTextRevisions.publication(book.id) {
                            val deleted = RecordingDeletions.read(attachments) + RecordingDeletions.read(staged.attachments)
                            NoteRecordings(context).mergeDeletions(book.id, deleted)
                            RecordingDeletions.prune(staged.attachments, staged.recordings, deleted, temp)
                            if (staged.pdf.isFile && pdf.isFile) move(pdf, backup.resolve("source.pdf"))
                            preserveAbsentTutor(attachments, staged.attachments)
                            if (attachments.exists()) move(attachments, backup.resolve("attach"))
                            if (staged.pdf.isFile) move(staged.pdf, pdf)
                            if (staged.attachments.isDirectory) move(staged.attachments, attachments)
                            if (staged.recordings.isDirectory) {
                                val audio = recordings.resolve(book.id).apply { mkdirs() }
                                staged.recordings.listFiles().orEmpty().forEach { file ->
                                    val target = audio.resolve(file.name)
                                    if (file.name !in deleted && !target.exists()) move(file, target)
                                }
                            }
                            NoteRecordings(context).recover(book.id)
                            storage.inkStore.install(book.id, incomingInk, backup.resolve("binary-ink"))
                            storage.save(now.copy(name = staged.name, folder = staged.folder, pages = staged.pages,
                                page = now.page.coerceIn(0, staged.pages - 1), modified = System.currentTimeMillis()))
                            storage.addFolder(staged.folder)
                            NotebookChanges.changed(context.filesDir, book.id)
                            DeltaStore.importHistory(context, storage, book.id)
                            DocumentTextRevisions.reloaded(book.id)
                        }
                        true
                    }
                }
            } finally { if (!publishing) backup.deleteRecursively() }
        }

    private fun move(from: File, to: File) {
        try { Files.move(from.toPath(), to.toPath(), ATOMIC_MOVE) }
        catch (_: Exception) { if (!from.renameTo(to)) throw CodedIOException(ErrorCode.BAK_525) }
    }

    private fun pruneBackups() {
        val cutoff = System.currentTimeMillis() - 3L * 24 * 60 * 60 * 1000
        backups.listFiles().orEmpty().filter { it.lastModified() < cutoff }.forEach { it.deleteRecursively() }
    }

    class DriveOnlyElsewhere : CodedIOException(ErrorCode.BAK_526)
    class DriveOnlyErased : CodedIOException(ErrorCode.BAK_527)

    fun leaveOnDrive(target: CloudTarget, books: List<Notebook>, cover: (Notebook) -> ByteArray?,
                                   shown: (Notebook) -> Int): List<String> = SyncGate.run {
        if (books.isEmpty()) return@run emptyList()
        val (dav, scope) = open(target)
        if (!dav.sizes) return@run emptyList()
        val incremental = delta(dav, scope)
        if (incremental.active(false)) return@run incremental.leave(books, cover, shown, ::removeContent)
        storage.flush()
        return@run session { stage ->
            val latest = readIndex(dav).entries.associateBy { it.id }
            val left = mutableListOf<String>()
            for (picked in books) {
                val book = storage.notebooks().firstOrNull { it.id == picked.id } ?: continue
                if (book != picked || book.id in storage.trashed() || driveOnly.has(book.id)) continue
                val newest = latest[book.id] ?: continue
                val before = signature(book)
                val zip = stage.resolve("leave.zip")
                val hash = try { snapshot(book, zip, dav is EncryptedFolder) } catch (_: IOException) { continue }
                if (hash != newest.hash || base(scope, book.id) != hash) continue
                val stored = if (dav is EncryptedFolder) SyncCrypto.sealedSize(zip.length()) else zip.length()
                if (dav.size(newest.name) != stored) continue
                val pages = shown(book).coerceIn(1, PAGE_MAX)
                val image = try { cover(book) } catch (_: Exception) { continue }
                synchronized(NotebookChanges.lock) {
                    if (NotebookChanges.isOpen(context.filesDir, book.id) || kr.penlens.context.ConversationStore.inFlight(context.filesDir, book.id) || signature(book) != before ||
                        storage.notebooks().firstOrNull { it.id == book.id } != book) return@synchronized
                    driveOnly.write(DriveOnlyNotes.Record(book.id, hash, scope, pages, System.currentTimeMillis()), image)
                    removeContent(book)
                    prefs.edit().remove("snap/${book.id}").apply()
                    left += book.id
                }
            }
            left
        }
    }

    fun bringBack(target: CloudTarget, id: String, progress: (Long, Long) -> Unit): Notebook = SyncGate.run {
        val record = driveOnly.record(id) ?: return@run storage.notebooks().firstOrNull { it.id == id }
            ?: throw CodedIOException(ErrorCode.CHT_017)
        val (dav, scope) = open(target)
        if (record.scope.isNotEmpty() && record.scope != scope) throw DriveOnlyElsewhere()
        val incremental = delta(dav, scope)
        if (incremental.active(false)) return@run incremental.bringBack(id, progress)
        storage.flush()
        return@run session { stage ->
            val host = host()
            val index = readIndex(dav)
            val newest = index.entries.lastOrNull { it.id == id }
            val mine = prefs.getString("mine/$scope/$id", null)
            val lost = newest != null && mine != null && mine == record.hash &&
                index.entries.lastOrNull { it.id == id && it.host == host }?.hash != mine && newest.hash != mine
            val versions = (if (lost) listOf(record.hash, newest?.hash) else listOf(newest?.hash, record.hash))
                .filterNotNull().filter { HASH.matches(it) }.distinct()
            for (hash in versions) {
                val entry = Entry(id, host, hash)
                val book = storage.notebooks().firstOrNull { it.id == id } ?: throw CodedIOException(ErrorCode.CHT_017)
                val total = try { dav.size(entry.name) ?: continue } catch (_: FileNotFoundException) { continue }
                try {
                    revive(book, entry, dav, stage, keepTime = false) { done -> progress(done, total) }
                } catch (_: FileNotFoundException) { continue }
                if (hash == newest?.hash) prefs.edit().putString("base/$scope/$id", hash).remove("imported/$scope/$id").apply()
                return@session storage.notebooks().first { it.id == id }
            }
            val erased = readDeletions(dav).rows[id]?.first
            if (newest == null && erased != null && (erased.isEmpty() || erased == record.hash)) {
                drop(record, scope)
                throw DriveOnlyErased()
            }
            throw CodedIOException(ErrorCode.DRV_020)
        }
    }

    private fun settle(dav: RemoteFolder, scope: String, stage: File, latest: Map<String, Entry>, deletions: Deletions,
                       agreed: MutableMap<String, String>, fresh: MutableSet<String>, deferred: MutableSet<String>): Pair<Int, Int> {
        var stayed = 0; var erased = 0
        for (record in driveOnly.all().values) {
            if (NotebookChanges.isOpen(context.filesDir, record.id)) { deferred += record.id; continue }
            if (record.scope.isNotEmpty() && record.scope != scope) continue
            val book = storage.notebooks().firstOrNull { it.id == record.id }
            if (book == null) { driveOnly.clear(record.id); continue }
            val remote = latest[record.id]
            if (remote != null && remote.hash == record.hash) { agreed[record.id] = remote.hash; stayed++; continue }
            val versions = listOfNotNull(record.hash.takeIf { HASH.matches(it) }, remote?.hash).distinct()
            val came = versions.firstOrNull { hash ->
                try { revive(book, Entry(book.id, host(), hash), dav, stage, keepTime = hash == record.hash); true }
                catch (_: FileNotFoundException) { false }
            }
            val gone = deletions.rows[record.id]?.first
            when {
                came != null -> if (came != record.hash) fresh += record.id
                remote == null && gone != null && (gone.isEmpty() || gone == record.hash) -> { drop(record, scope); erased++ }
            }
        }
        return stayed to erased
    }

    fun bringAllBack(target: CloudTarget, step: (Int, Int) -> Unit): Pair<Int, Int> = SyncGate.run {
        val (dav, scope) = open(target)
        storage.flush()
        val marks = driveOnly.marks()
        val stay = storage.notebooks().filter(marks::covers).mapTo(HashSet()) { it.id }
        val (brought, missed) = reviveAll(dav, scope, strict = false, step, stay)
        return@run brought to missed + driveOnly.all().values.count { it.scope.isNotEmpty() && it.scope != scope && it.id !in stay }
    }

    private fun reviveAll(dav: RemoteFolder, scope: String, strict: Boolean = true,
                          step: ((Int, Int) -> Unit)? = null, stay: Set<String> = emptySet()): Pair<Int, Int> {
        val away = driveOnly.all().values.filter { (it.scope.isEmpty() || it.scope == scope) && it.id !in stay }
        if (away.isEmpty()) return 0 to 0
        val incremental = delta(dav, scope)
        if (incremental.active(false)) {
            var brought = 0; var missed = 0
            away.forEachIndexed { i, record ->
                step?.invoke(i, away.size)
                try { incremental.bringBack(record.id) { _, _ -> }; brought++ }
                catch (error: Exception) { if (strict) throw error; missed++ }
            }
            return brought to missed
        }
        return session { stage ->
            val latest = readIndex(dav).entries.associateBy { it.id }
            var brought = 0; var missed = 0
            away.forEachIndexed { done, record ->
                step?.invoke(done, away.size)
                val book = storage.notebooks().firstOrNull { it.id == record.id }
                if (book == null) { driveOnly.clear(record.id); return@forEachIndexed }
                val versions = listOfNotNull(record.hash.takeIf { HASH.matches(it) }, latest[record.id]?.hash).distinct()
                val came = versions.firstOrNull { hash ->
                    try { revive(book, Entry(book.id, host(), hash), dav, stage, keepTime = true); true }
                    catch (_: FileNotFoundException) { false }
                }
                when {
                    came != null -> brought++
                    strict -> throw CodedIOException(ErrorCode.BAK_528, book.name.take(40))
                    else -> missed++
                }
            }
            brought to missed
        }
    }

    private fun revive(book: Notebook, entry: Entry, dav: RemoteFolder, stage: File, keepTime: Boolean,
                       progress: ((Long) -> Unit)? = null) {

        download(entry, dav, stage, progress) { source, temp ->
            val staged = read(source, entry, temp)
            if (staged.kind != book.kind) throw CodedIOException(ErrorCode.BAK_523)
            val incomingInk = storage.inkStore.prepare(staged.ink, temp.resolve("binary-ink"))
            storage.flush()
            val pdf = storage.pdf(book.id)
            val attachments = documents.resolve("${book.id}-attachments")
            synchronized(NotebookChanges.lock) {
                if (NotebookChanges.isOpen(context.filesDir, book.id)) throw Contention()
                DocumentTextRevisions.publication(book.id) {
                    val deleted = RecordingDeletions.read(attachments) + RecordingDeletions.read(staged.attachments)
                    RecordingDeletions.prune(staged.attachments, staged.recordings, deleted, temp)
                    if (staged.pdf.isFile) { pdf.delete(); move(staged.pdf, pdf) }
                    preserveAbsentTutor(attachments, staged.attachments)
                    if (attachments.exists()) move(attachments, temp.resolve("old-attach"))
                    if (staged.attachments.isDirectory) move(staged.attachments, attachments)
                    if (staged.recordings.isDirectory) {
                        val audio = recordings.resolve(book.id).apply { mkdirs() }
                        staged.recordings.listFiles().orEmpty().forEach { file ->
                            val target = audio.resolve(file.name)
                            if (file.name !in deleted) { target.delete(); move(file, target) }
                        }
                    }
                    storage.inkStore.install(book.id, incomingInk, temp.resolve("old-ink"))
                    NotebookChanges.changed(context.filesDir, book.id)
                    val now = storage.notebooks().firstOrNull { it.id == book.id } ?: book
                    storage.save(now.copy(name = staged.name, folder = staged.folder, pages = staged.pages,
                        page = now.page.coerceIn(0, staged.pages - 1), modified = if (keepTime) now.modified else System.currentTimeMillis()))
                    storage.addFolder(staged.folder)
                    prefs.edit().remove("snap/${book.id}").apply()
                    driveOnly.clear(book.id)
                    NoteRecordings(context).recover(book.id)
                    DeltaStore.importHistory(context, storage, book.id)
                    DocumentTextRevisions.reloaded(book.id)
                }
            }
        }
    }

    private fun removeContent(book: Notebook) {
        DocumentTextRevisions.publication(book.id) {

            storage.inkStore.deleteNote(book.id)
            storage.pdf(book.id).delete()
            documents.resolve("${book.id}-attachments").deleteRecursively()
            recordings.resolve(book.id).listFiles().orEmpty().filter { it.isFile && RECORDING.matches(it.name) }.forEach { it.delete() }

        }
    }

    private fun drop(record: DriveOnlyNotes.Record, scope: String) {
        val id = record.id
        storage.inkStore.settle(id)
        synchronized(NotebookChanges.lock) {
            if (NotebookChanges.isOpen(context.filesDir, id) || driveOnly.record(id) != record) throw Contention()
            storage.purgeSettled(id)
            driveOnly.clear(id)
            prefs.edit().remove("base/$scope/$id").remove("imported/$scope/$id").remove("mine/$scope/$id").remove("snap/$id").apply()
        }
    }

    private fun pullHistory(dav: RemoteFolder, stage: File, scope: String): RestoreResult {
        val all = readIndex(dav).entries.asReversed().distinctBy { it.hash }
        val cache = mutableMapOf<String, String>()
        val zips = mutableMapOf<String, File>()
        val owned = storage.notebooks().associateByTo(mutableMapOf()) { it.id }
        var added = 0; var skipped = 0; var conflicts = 0
        for (entry in all) {
            val existing = owned[entry.id]
            val here = existing?.let { book ->
                cache.getOrPut(book.id) { if (driveOnly.has(book.id)) driveOnly.record(book.id)?.hash.orEmpty() else localHash(book, stage, zips, dav is EncryptedFolder) }
            }
            if (existing != null && here == entry.hash) {
                skipped++; continue
            }
            val id = if (existing == null) entry.id else conflictId(entry.hash)
            if (id in owned) { skipped++; continue }
            val restored = download(entry, dav, stage) { source, temp -> unpack(source, entry, id, existing != null, temp) }
            owned[id] = restored
            prefs.edit().putString("imported/$scope/$id", entry.hash).apply()
            if (existing == null) added++ else conflicts++
        }
        return RestoreResult(added, skipped, conflicts)
    }

    private class Staged(val name: String, val kind: Kind, val folder: String, val pages: Int,
                         val pdf: File, val attachments: File, val recordings: File, val ink: File)

    private fun read(source: File, entry: Entry, stage: File): Staged {
        var metadata: JSONObject? = null
        val seen = mutableSetOf<String>()
        var count = 0
        var used = 0L
        val stagedPdf = stage.resolve("source.pdf")
        val stagedAttachments = stage.resolve("attach")
        val stagedRecordings = stage.resolve("audio")
        val stagedInk = stage.resolve("ink").apply { mkdir() }
        try {
            ZipInputStream(source.inputStream().buffered()).use { zip ->
                while (true) {
                    val item = zip.nextEntry ?: break
                    val name = item.name
                    if (++count > ITEMS || item.isDirectory || !seen.add(name))
                        throw CodedIOException(ErrorCode.BAK_529)
                    fun copy(file: File, cap: Long) {
                        file.outputStream().use { used += limitedCopy(zip, it, minOf(cap, FILE_MAX - used)) }
                    }
                    when {
                        name == "notebook.json" -> {
                            val meta = stage.resolve("notebook.json")
                            copy(meta, 64L * 1024)
                            metadata = JSONObject(meta.readText())
                        }
                        name == "source.pdf" -> copy(stagedPdf, FILE_MAX)
                        INK.matches(name) -> copy(stagedInk.resolve(name.substringAfter('/')), ITEM_MAX)
                        name.startsWith("attach/") && safeAttachment(name.substringAfter('/')) -> {
                            if (!stagedAttachments.isDirectory && !stagedAttachments.mkdir())
                                throw CodedIOException(ErrorCode.BAK_530)
                            copy(stagedAttachments.resolve(name.substringAfter('/')), FILE_MAX)
                        }
                        name.startsWith("audio/") && RECORDING.matches(name.substringAfter('/')) -> {
                            if (!stagedRecordings.isDirectory && !stagedRecordings.mkdir())
                                throw CodedIOException(ErrorCode.BAK_531)
                            copy(stagedRecordings.resolve(name.substringAfter('/')), FILE_MAX)
                        }
                        else -> throw CodedIOException(ErrorCode.BAK_532)
                    }
                    zip.closeEntry()
                }
            }
            val obj = metadata ?: throw CodedIOException(ErrorCode.BAK_533)
            val pages = obj.getInt("pages")
            val kind = Kind.valueOf(obj.getString("kind"))
            val name = obj.getString("name")
            val folder = obj.getString("folder")
            if (obj.getInt("version") != 1 || obj.getString("id") != entry.id || pages !in 1..PAGE_MAX ||
                name.isBlank() || name.length > 512 || (folder.isNotEmpty() && folder.isBlank()) || folder.length > 256 ||
                (name + folder).any { it.isISOControl() } || (kind == Kind.PDF) != stagedPdf.isFile)
                throw CodedIOException(ErrorCode.BAK_534)
            if (stagedPdf.isFile) {
                val prefix = ByteArray(1024)
                val n = stagedPdf.inputStream().use { it.read(prefix) }
                if (n < 5 || !String(prefix, 0, n, StandardCharsets.ISO_8859_1).contains("%PDF-"))
                    throw CodedIOException(ErrorCode.BAK_535)
            }
            for (file in stagedInk.listFiles().orEmpty()) {
                if (file.nameWithoutExtension.toInt() !in 0 until pages) throw CodedIOException(ErrorCode.BAK_014)
                decodeInk(JSONArray(file.readText()))
            }
            RecordingDeletions.read(stagedAttachments)
            return Staged(name, kind, folder, pages, stagedPdf, stagedAttachments, stagedRecordings, stagedInk)
        } catch (_: org.json.JSONException) {
            throw CodedIOException(ErrorCode.BAK_536)
        } catch (_: IllegalArgumentException) {
            throw CodedIOException(ErrorCode.BAK_537)
        }
    }

    private fun unpack(source: File, entry: Entry, id: String, conflict: Boolean, stage: File,
                       deleted: Set<String> = emptySet()): Notebook {
        val staged = read(source, entry, stage)
        RecordingDeletions.prune(staged.attachments, staged.recordings,
            deleted + RecordingDeletions.read(staged.attachments), stage)
        val result = Notebook(id, if (conflict) staged.name.take(488) + " (클라우드 사본)" else staged.name,
            staged.kind, staged.folder, staged.pages, 0, System.currentTimeMillis())
        val prepared = storage.inkStore.prepare(staged.ink, staged.ink.resolveSibling("${staged.ink.name}-binary"))
        synchronized(NotebookChanges.lock) {
            commit(result, staged.pdf, staged.attachments, staged.recordings, staged.ink, prepared)
            NoteRecordings(context).recover(result.id)
        }
        return result
    }

    private fun commit(book: Notebook, stagedPdf: File, stagedAttachments: File,
                       stagedRecordings: File, stagedInk: File, preparedInk: File) {

        val pdf = storage.pdf(book.id)
        val attachments = documents.resolve("${book.id}-attachments")
        val audio = recordings.resolve(book.id)
        if (pdf.exists() || attachments.exists() || audio.exists() || storage.notebooks().any { it.id == book.id })
            throw CodedIOException(ErrorCode.BAK_538)
        DocumentTextRevisions.publication(book.id) {
            var createdPdf = false
            var createdAttachments = false
            var createdRecordings = false
            var visible = false
            try {
                if (stagedPdf.isFile) {
                    if (!stagedPdf.renameTo(pdf)) throw CodedIOException(ErrorCode.BAK_539)
                    createdPdf = true
                }
                if (stagedAttachments.isDirectory) {
                    if (!stagedAttachments.renameTo(attachments)) throw CodedIOException(ErrorCode.BAK_540)
                    createdAttachments = true
                }
                if (stagedRecordings.isDirectory) {
                    if (!recordings.isDirectory && !recordings.mkdir()) throw CodedIOException(ErrorCode.TRN_523)
                    if (!stagedRecordings.renameTo(audio)) throw CodedIOException(ErrorCode.TRN_520)
                    createdRecordings = true
                }
                val slots = stagedInk.listFiles().orEmpty().map { "ink/${it.nameWithoutExtension.toInt()}.json" }
                if (slots.isNotEmpty()) {
                    storage.inkStore.install(book.id, preparedInk, stagedInk.resolveSibling("${stagedInk.name}-old"))
                    NotebookChanges.willChange(context.filesDir, book.id, *slots.toTypedArray())
                    NotebookChanges.changed(context.filesDir, book.id, *slots.toTypedArray())
                }
                storage.addFolder(book.folder)
                storage.save(book)
                visible = true
                DeltaStore.importHistory(context, storage, book.id)
                DocumentTextRevisions.reloaded(book.id)
            } finally {
                if (!visible) {
                    if (createdPdf) pdf.delete()
                    if (createdAttachments) attachments.deleteRecursively()
                    if (createdRecordings) audio.deleteRecursively()
                }
            }

        }
    }

    private fun readIndex(dav: RemoteFolder): Index {
        val response = dav.get(INDEX_NAME, INDEX_MAX)
        if (response.code == 404) return Index(false, null, emptyList())
        val tag = strongTag(response.tag)
        try {
            val json = JSONObject(String(response.data, StandardCharsets.UTF_8))
            if (json.getInt("version") != 1) throw CodedIOException(ErrorCode.BAK_002)
            val rows = json.getJSONArray("entries")
            if (rows.length() > ENTRY_MAX) throw CodedIOException(ErrorCode.BAK_509)
            return Index(true, tag, List(rows.length()) { i ->
                val item = rows.getJSONObject(i)
                val entry = Entry(item.getString("id"), item.getString("host"), item.getString("sha256"))
                if (!ID.matches(entry.id) || !DEVICE.matches(entry.host) || !HASH.matches(entry.hash))
                    throw CodedIOException(ErrorCode.BAK_541)
                entry
            })
        } catch (_: org.json.JSONException) {
            throw CodedIOException(ErrorCode.BAK_542)
        }
    }

    private fun strongTag(raw: String?) = raw?.trim()?.takeIf { v ->
        v.length in 3..202 && v.first() == '"' && v.last() == '"' &&
            v.substring(1, v.lastIndex).none { it == '"' || it.isISOControl() || it.isWhitespace() }
    }

    private fun safeAttachment(name: String): Boolean = name.isNotBlank() && name != "." && name != ".." &&
        name.toByteArray(StandardCharsets.UTF_8).size <= 240 &&
        name.none { it == '/' || it == '\\' || it.isISOControl() }

    private fun decodeInk(records: JSONArray): List<Stroke> {
        if (records.length() > 100_000) throw CodedIOException(ErrorCode.EDT_025)
        var total = 0
        for (i in 0 until records.length()) {
            val record = records.getJSONArray(i)
            val x = record.getJSONArray(3)
            total += x.length()
            if (total > 750_000) throw CodedIOException(ErrorCode.BAK_020)
            fun finite(value: Double, bound: Double) {
                if (!value.isFinite() || kotlin.math.abs(value) > bound) throw CodedIOException(ErrorCode.CHT_527)
            }
            kr.penlens.domain.Tool.valueOf(record.getString(0))
            record.getInt(1)
            finite(record.getDouble(2), 100_000.0)
            for (j in 0 until x.length()) {
                val p = x.getJSONArray(j)
                finite(p.getDouble(0), 100_000.0); finite(p.getDouble(1), 100_000.0); finite(p.getDouble(2), 10_000.0)
            }
        }
        return InkCodec.decodeJson(records.toString())
    }

    private fun cloudScope(config: WebDavConfig): String = MessageDigest.getInstance("SHA-256")
        .digest((config.collectionUrl.trim().trimEnd('/') + "\n" + config.username).toByteArray(StandardCharsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun sha256(file: File): String {
        val hash = MessageDigest.getInstance("SHA-256")
        DigestInputStream(file.inputStream().buffered(), hash).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (input.read(buffer) != -1) {  }
        }
        return hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    companion object {
        private const val INDEX_NAME = "penlens-catalog-v1.json"
        private const val DELETIONS_NAME = "penlens-deletions-v1.json"
        private const val SNAPSHOT_FORMAT = "s1"
        private const val INDEX_MAX = 2L * 1024 * 1024
        private const val KEYRING_MAX = 64L * 1024
        private const val FILE_MAX = 192L * 1024 * 1024
        private const val ITEM_MAX = 16L * 1024 * 1024
        private const val PAGE_MAX = 5_000
        private const val ENTRY_MAX = 3_000
        private const val DELETIONS_MAX = 5_000
        private const val ITEMS = 8_000
        private val ID = Regex("[A-Za-z0-9_-]{1,80}")
        private val DEVICE = Regex("[a-f0-9-]{36}")
        private val HASH = Regex("[0-9a-f]{64}")
        private val INK = Regex("ink/(0|[1-9][0-9]{0,3})[.]json")
        private val RECORDING = Regex("[0-9]{10,19}[.]m4a")
    }
}
