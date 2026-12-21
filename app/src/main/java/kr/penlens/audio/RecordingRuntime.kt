package kr.penlens.audio

import android.content.Context
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kr.penlens.error.ErrorLog

internal object RecordingRuntime {
    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "recording-evidence").apply { isDaemon = true } }
    private var app: Context? = null
    private var store: RecordingDiagnostics? = null
    private val states = linkedMapOf<String, RecordingDiagnostics.Snapshot>()
    private var heartbeat: ScheduledFuture<*>? = null
    @Volatile var previous: List<RecordingDiagnostics.Snapshot> = emptyList()
        private set
    @Synchronized fun install(context: Context) {
        if (store != null) return
        app = context.applicationContext
        store = RecordingDiagnostics(File(context.applicationContext.filesDir, "recording-evidence"),
            elapsed = SystemClock::elapsedRealtime, uptime = SystemClock::uptimeMillis)
        previous = store!!.read()
        kr.penlens.assist.RecordingTimeline.onCheckpointProblem = { update { it.copy(cause = "CHECKPOINT_FAILURE") }; flush() }
    }
    @Synchronized fun begin(context: Context, id: String = java.util.UUID.randomUUID().toString()): String {
        install(context)
        states[id] = store!!.begin(Process.myPid(), runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode.toString()
        }.getOrDefault("?")).copy(id = id)
        if (heartbeat == null) heartbeat = worker.scheduleAtFixedRate({
            val pss = runCatching { Debug.getPss().toInt() }.getOrDefault(0)
            update { it.copy(pssKb = pss) }; flush()
        }, 60, 60, TimeUnit.SECONDS)
        flush(id)
        return id
    }
    @Synchronized fun update(change: (RecordingDiagnostics.Snapshot) -> RecordingDiagnostics.Snapshot) {
        states.keys.toList().forEach { id -> states[id] = change(states.getValue(id)) }
    }
    @Synchronized fun phase(id: String, phase: String, cause: String = "", clean: Boolean = false) {
        states[id] = (states[id] ?: return).copy(phase = phase, cause = cause, clean = clean)
        flush(id)
        if (phase in listOf("COMPLETE", "PARTIAL", "FAILED")) {
            states.remove(id)
            if (states.isEmpty()) { heartbeat?.cancel(false); heartbeat = null }
        }
    }
    @Synchronized fun pcm(id: String, first: Long, last: Long) {
        states[id]?.let { states[id] = it.copy(firstPcm = if (it.firstPcm < 0) first else it.firstPcm, lastPcm = last) }
    }
    @Synchronized fun encoded(id: String, samples: Long, bytes: Long, drops: Long) {
        states[id]?.let { states[id] = it.copy(samples = samples, bytes = bytes, drops = drops) }
    }
    fun readError(retry: Boolean) { update { it.copy(readErrors = it.readErrors + 1, rebuilds = it.rebuilds + if (retry) 1 else 0) }; flush() }
    fun silence(value: Boolean) = update { it.copy(silenced = value) }
    fun trim(level: Int) { update { it.copy(trim = level) }; flush() }
    fun service(requested: Boolean, running: Boolean, failed: Boolean = false) {
        update { it.copy(requested = requested, running = running, cause = if (failed) "SERVICE_FAILURE" else it.cause) }; flush()
    }
    @Synchronized private fun flush(id: String? = null) {
        (if (id == null) states.values.toList() else listOfNotNull(states[id])).forEach { s ->
            val stamped = store?.stamp(s) ?: return
            worker.execute {
                ErrorLog.attempt("RecordingRuntime.write") { store?.write(stamped) }
                runCatching { app?.getSystemService(android.app.ActivityManager::class.java)?.setProcessStateSummary(
                    "${stamped.id} ${stamped.phase} ${stamped.samples} ${stamped.bytes}".take(128).toByteArray(Charsets.US_ASCII)) }
            }
        }
    }
}
