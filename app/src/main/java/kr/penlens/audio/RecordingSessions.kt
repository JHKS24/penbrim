package kr.penlens.audio

import java.io.File
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal object RecordingSessions {
    private val paths = ConcurrentHashMap<String, Any>()
    val workers = Executors.newCachedThreadPool { Thread(it, "recording-lifetime").apply { isDaemon = true } }
    val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "recording-deadlines").apply { isDaemon = true } }
    private val stops = ConcurrentHashMap<Any, () -> Unit>()
    private val failures = ConcurrentHashMap<Any, (java.io.IOException) -> Unit>()
    private val identities = ConcurrentHashMap<Any, String>()
    @Volatile var currentSessionId: String? = null
        private set
    private val audioActive = ConcurrentHashMap.newKeySet<Any>()
    private val finalizing = ConcurrentHashMap.newKeySet<Any>()
    @Volatile var onAudioFinished: (() -> Unit)? = null
    fun reserve(file: File, owner: Any): Boolean = paths.putIfAbsent(file.canonicalPath, owner) == null
    fun release(file: File, owner: Any) { identities.remove(owner); failures.remove(owner); paths.remove(file.canonicalPath, owner); stops.remove(owner); finalizing.remove(owner); audioActive.remove(owner) }
    fun register(owner: Any, sessionId: String = java.util.UUID.randomUUID().toString(), onFailure: (java.io.IOException) -> Unit = {}, stop: () -> Unit) {
        identities[owner] = sessionId; failures[owner] = onFailure; currentSessionId = sessionId; stops[owner] = stop; audioActive.add(owner)
    }
    fun stopSession(sessionId: String): Boolean {
        val owner = identities.entries.firstOrNull { it.value == sessionId }?.key ?: return false
        stops[owner]?.invoke() ?: return false
        return true
    }
    fun failSession(sessionId: String, error: java.io.IOException): Boolean {
        val owner = identities.entries.firstOrNull { it.value == sessionId }?.key ?: return false
        failures[owner]?.invoke(error)
        stops[owner]?.invoke()
        return true
    }
    fun draining(owner: Any) { finalizing.add(owner) }
    fun audioFinished(owner: Any) { finalizing.remove(owner); audioActive.remove(owner); if (audioActive.isEmpty()) onAudioFinished?.invoke() }
    fun hasAudioWork() = audioActive.isNotEmpty()
    fun isFinalizing() = finalizing.isNotEmpty()
    fun stopAll() { stops.values.toList().forEach { it() } }
}

internal class RecordingPowerPolicy(
    private val lock: Lock,
    private val clock: () -> Long,
    private val stalled: () -> Unit,
) : Closeable {
    interface Lock { fun acquire(timeoutMillis: Long); fun release() }
    private var closed = false
    private var deadline = clock() + 10_000
    private var progress = clock()
    init { lock.acquire(60_000) }
    @Synchronized fun progress() { progress = clock() }
    @Synchronized fun recording() { deadline = 0; progress = clock() }
    @Synchronized fun draining() { deadline = clock() + 15_000 }
    fun renew() {
        val stop = synchronized(this) {
            if (closed) return
            if ((deadline > 0 && clock() <= deadline) || (deadline == 0L && clock() - progress < 20_000)) {
                lock.acquire(60_000); false
            } else { close(); true }
        }
        if (stop) stalled()
    }
    @Synchronized override fun close() { if (!closed) { closed = true; runCatching { lock.release() } } }
}
