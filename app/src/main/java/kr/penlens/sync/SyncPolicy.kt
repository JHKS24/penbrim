package kr.penlens.sync

internal class SyncPolicy(var idleMs: Long = 30_000) {
    private data class Dirty(val generation: Long, val at: Long)
    private val dirty = linkedMapOf<String, Dirty>()
    private val deferred = mutableSetOf<String>()
    private var serial = 0L
    val ids: Set<String> get() = dirty.keys.toSet()
    val pending: Int get() = dirty.size
    fun changed(id: String, now: Long) { dirty[id] = Dirty(++serial, now) }
    fun close(id: String) {
        deferred.remove(id)
        dirty[id]?.let { dirty[id] = it.copy(generation = ++serial) }
    }
    fun nextAt(): Long? = dirty.filterKeys { it !in deferred }.minOfOrNull { it.value.at + idleMs }
    fun eligible(now: Long, urgent: Boolean): Set<String> = dirty.filter { (id, row) ->
        id !in deferred && (urgent || now >= row.at + idleMs)
    }.keys
    fun begin(ids: Set<String>, now: Long): Map<String, Long> = dirty.filterKeys { it in ids }.mapValues { it.value.generation }
    fun complete(batch: Map<String, Long>, waiting: Set<String>, blockUploads: Boolean = true) {
        if (blockUploads) deferred.addAll(waiting.filter { it !in batch || batch[it] == dirty[it]?.generation }) else deferred.clear()
        batch.forEach { (id, generation) -> if ((!blockUploads || id !in waiting) && dirty[id]?.generation == generation) dirty.remove(id) }
    }
}

internal data class SyncFailure(val message: String, val needsReconnect: Boolean, val retryAt: Long?)
internal object SyncRetry {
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

internal class SyncHttpFailure(message: String, val permanent: Boolean, val retryAfterMs: Long = 0) : java.io.IOException(message)
