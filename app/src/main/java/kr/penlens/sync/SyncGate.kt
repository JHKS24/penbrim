package kr.penlens.sync

import java.io.IOException
import java.util.concurrent.locks.ReentrantLock
import kr.penlens.storage.NotebookChanges
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorLine
import kr.penlens.error.ErrorText

internal object SyncGate {
    private val nearby = ThreadLocal<NearbyRemote>()
    fun openNearby(target: NearbyTarget): NearbyRemote = nearby.get() ?: target.open().also { nearby.set(it) }
    private val mutex = ReentrantLock(true)
    @Volatile var waitForWifi = false
    private val workers = ReentrantLock(true)
    private var changes = 0L
    private val background = ThreadLocal.withInitial { false }
    class Yield internal constructor() : Error("Foreground sync requested")
    fun <T> run(body: () -> T): T = acquire(false, body)
    fun <T> background(body: () -> T): T {
        workers.lockInterruptibly()
        return try { acquire(true, body) } finally { workers.unlock() }
    }
    fun invalidatePass() { if (mutex.isHeldByCurrentThread && !isBackground()) changes++ }
    private fun <T> acquire(lowPriority: Boolean, body: () -> T): T {
        val nested = mutex.isHeldByCurrentThread
        mutex.lockInterruptibly()
        val old = background.get()
        if (!nested) background.set(lowPriority)
        return try { if (Thread.currentThread().isInterrupted) throw InterruptedException("Sync stopped"); body() } finally {
            background.set(old)
            mutex.unlock()
            if (!nested) {
                val peer = nearby.get()
                nearby.remove()
                peer?.close()
            }
        }
    }
    fun isBackground() = background.get() == true
    inline fun <T> attempt(body: () -> T): Result<T> = try { Result.success(body()) }
        catch (error: InterruptedException) { throw error }
        catch (error: Exception) { Result.failure(error) }
    fun checkpoint() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Sync stopped")
        if (!isBackground() || Thread.holdsLock(NotebookChanges.lock)) return
        if (waitForWifi) throw Yield()
        if (!mutex.hasQueuedThreads()) return
        val holds = mutex.holdCount
        val before = changes
        repeat(holds) { mutex.unlock() }
        repeat(holds) { mutex.lock() }
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Sync stopped")
        if (waitForWifi || before != changes) throw Yield()
    }
}

class SyncAuthorizationRequired(line: ErrorLine) : CodedIOException(line) {
    constructor(message: String) : this(ErrorText.app(message))
}
