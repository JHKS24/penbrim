package kr.penlens.sync

import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorLine
import kr.penlens.error.ErrorText

internal class SyncPolicy(var idleMs: Long = 30_000) {
    private data class Dirty(val generation: Long, val last: Long, val first: Long,
                             val attempts: Int = 0, val retryAt: Long = 0)
    private val dirty = linkedMapOf<String, Dirty>()
    private val deferred = mutableSetOf<String>()
    private var serial = 0L
    val ids: Set<String> get() = dirty.keys.toSet()
    val pending: Int get() = dirty.size
    fun changed(id: String, now: Long) {
        dirty[id] = dirty[id]?.copy(generation = ++serial, last = now) ?: Dirty(++serial, now, now)
    }
    fun close(id: String) {
        deferred.remove(id)
        dirty[id]?.let { dirty[id] = it.copy(generation = ++serial) }
    }
    private fun due(row: Dirty) = if (row.attempts > 0) row.retryAt else
        minOf(row.last + idleMs, row.first + maxOf(60_000, idleMs))
    fun nextAt(): Long? = dirty.filterKeys { it !in deferred }.minOfOrNull { due(it.value) }
    fun eligible(now: Long, urgent: Boolean): Set<String> = dirty.filter { (id, row) ->
        id !in deferred && (urgent || now >= due(row))
    }.keys
    data class Ticket(val generation: Long, val started: Long)
    fun begin(ids: Set<String>, now: Long) = dirty.filterKeys { it in ids }.mapValues { Ticket(it.value.generation, now) }
    fun complete(batch: Map<String, Ticket>, waiting: Set<String>, blockUploads: Boolean = true,
                 failed: Set<String> = emptySet(), now: Long = 0) {
        if (blockUploads) deferred.addAll(waiting.filter { it !in batch || batch[it]?.generation == dirty[it]?.generation }) else deferred.clear()
        for ((id, ticket) in batch) {
            if (id in failed || (blockUploads && id in waiting)) continue
            val row = dirty.getValue(id)
            if (row.generation == ticket.generation) dirty.remove(id)
            else dirty[id] = Dirty(row.generation, row.last, ticket.started)
        }
        for (id in failed) {
            deferred.remove(id)
            val row = dirty[id] ?: Dirty(++serial, now, now)
            dirty[id] = row.copy(attempts = row.attempts + 1, retryAt = now + SyncRetry.incrementalDelay(row.attempts))
        }
    }
}

internal data class SyncFailure(val message: String, val needsReconnect: Boolean, val retryAt: Long?)
internal object SyncRetry {
    fun record(failures: MutableMap<String, String>, id: String, error: Exception) {
        if (stopsPass(error)) throw error
        failures[id] = error.message ?: "노트 동기화를 다시 시도할게요."
    }
    fun stopsPass(error: Exception) = generateSequence<Throwable>(error) { it.cause }.any {
        it is InterruptedException || it is java.util.concurrent.CancellationException ||
            it is SyncAuthorizationRequired || it is DriveLocked || it is DriveUnsealed ||
            it is DeltaFormat.Unsupported || it is CloudNotebooks.Contention ||
            (it is SyncHttpFailure && it.folderWide) ||
            it is java.net.SocketException || it is java.net.UnknownHostException ||
            it is java.io.InterruptedIOException || it is javax.net.ssl.SSLException
    }
    const val INITIAL_MS = 30_000L
    fun delay(attempt: Int): Long = (INITIAL_MS * (1L shl attempt.coerceIn(0, 10))).coerceAtMost(5 * 60 * 60_000L)
    fun incrementalDelay(attempt: Int): Long = ((1000L shl attempt.coerceIn(0, 6)) + java.util.concurrent.ThreadLocalRandom.current().nextLong(1001)).coerceAtMost(64000)
    fun retryAfter(header: String?): Long {
        header?.toLongOrNull()?.let { return it.coerceIn(0, 86400) * 1000 }
        return try { (java.time.ZonedDateTime.parse(header, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - System.currentTimeMillis()).coerceIn(0, 86400000) }
        catch (_: Exception) { 0 }
    }
    fun failure(error: Throwable, attempt: Int, now: Long, incremental: Boolean = false): SyncFailure {
        val auth = generateSequence(error) { it.cause }.any { it is SyncAuthorizationRequired }
        val locked = error is DriveLocked || error is DriveUnsealed
        return SyncFailure(error.message?.take(240) ?: "동기화하지 못했어요.", auth,
            if (auth || locked || error is DeltaFormat.Unsupported || (error as? SyncHttpFailure)?.permanent == true) null else now + maxOf(if (incremental) incrementalDelay(attempt) else delay(attempt), (error as? SyncHttpFailure)?.retryAfterMs ?: 0))
    }
}

internal class SyncHttpFailure(line: ErrorLine, val permanent: Boolean, val retryAfterMs: Long = 0,
                               val folderWide: Boolean = true, cause: Throwable? = null) : CodedIOException(line, cause) {
    constructor(message: String, permanent: Boolean, retryAfterMs: Long = 0, folderWide: Boolean = true) :
        this(ErrorText.app(message), permanent, retryAfterMs, folderWide)
}
