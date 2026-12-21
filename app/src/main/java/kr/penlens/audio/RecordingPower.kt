package kr.penlens.audio

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import java.io.Closeable
import java.util.concurrent.TimeUnit

internal class RecordingPower(context: Context, stalled: () -> Unit) : Closeable {
    private val wake = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PenLens:recording").apply { setReferenceCounted(false) }
    private val policy = RecordingPowerPolicy(object : RecordingPowerPolicy.Lock {
        override fun acquire(timeoutMillis: Long) = wake.acquire(timeoutMillis)
        override fun release() { if (wake.isHeld) runCatching { wake.release() } }
    }, SystemClock::elapsedRealtime, stalled)
    private val renewal = RecordingSessions.timer.scheduleAtFixedRate({
        runCatching { policy.renew() }.onFailure { policy.close(); stalled() }
    }, 20, 20, TimeUnit.SECONDS)
    internal val isHeld get() = wake.isHeld
    fun progress() = policy.progress()
    fun recording() = policy.recording()
    fun draining() = policy.draining()
    override fun close() { renewal.cancel(false); policy.close() }
}
