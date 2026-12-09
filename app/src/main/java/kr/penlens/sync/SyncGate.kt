package kr.penlens.sync

import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kr.penlens.storage.NotebookChanges

internal object SyncGate {
    private val mutex = ReentrantLock(true)
    @Volatile var waitForWifi = false
    private val foregroundWaiting = AtomicInteger()
    private val background = ThreadLocal.withInitial { false }
    class Yield internal constructor() : Error("Foreground sync requested")
    fun <T> run(body: () -> T): T = acquire(false, body)
    fun <T> background(body: () -> T): T = acquire(true, body)
    private fun <T> acquire(lowPriority: Boolean, body: () -> T): T {
        val nested = mutex.isHeldByCurrentThread
        val priority = !nested && !lowPriority
        if (priority) foregroundWaiting.incrementAndGet()
        try { mutex.lockInterruptibly() } finally { if (priority) foregroundWaiting.decrementAndGet() }
        val old = background.get()
        if (!nested) background.set(lowPriority)
        return try { if (Thread.currentThread().isInterrupted) throw InterruptedException("Sync stopped"); body() } finally { background.set(old); mutex.unlock() }
    }
    fun isBackground() = background.get()
    inline fun <T> attempt(body: () -> T): Result<T> = try { Result.success(body()) }
        catch (error: InterruptedException) { throw error }
        catch (error: Exception) { Result.failure(error) }
    fun checkpoint() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Sync stopped")
        if (background.get() && (waitForWifi || foregroundWaiting.get() > 0) && !Thread.holdsLock(NotebookChanges.lock)) throw Yield()
    }
}

class SyncAuthorizationRequired(message: String) : IOException(message)
