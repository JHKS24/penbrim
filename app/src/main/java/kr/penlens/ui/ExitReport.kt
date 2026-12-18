package kr.penlens.ui

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import kr.penlens.R
import kr.penlens.audio.RecordingDiagnostics
import kr.penlens.audio.RecordingRuntime
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kr.penlens.error.ErrorLog

internal object ExitReport {
    private const val PREFS = "penlens-exit"
    private const val SEEN = "seen"
    private const val CRASH_FILE = "last-crash.txt"
    private const val MAX_TRACE = 8_000
    private const val LOOK_BACK_MILLIS = 3L * 24 * 60 * 60 * 1000
    @Volatile private var installed = false

    class Report(val headline: String, val details: String)

    fun install(context: Context) {
        if (installed) return
        installed = true
        RecordingRuntime.install(context)
        val file = File(context.applicationContext.filesDir, CRASH_FILE)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            ErrorLog.attempt("ExitReport.write") { file.writeText("${System.currentTimeMillis()}\n${thread.name}\n${error.stackTraceToString().take(16_000)}") }
            previous?.uncaughtException(thread, error)
        }
    }

    fun pending(context: Context): Report? {
        val manager = context.getSystemService(ActivityManager::class.java)
        val exits = runCatching { manager?.getHistoricalProcessExitReasons(null, 0, 32) }.getOrNull().orEmpty()
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val seen = prefs.getLong(SEEN, 0L)
        val since = if (seen == 0L) System.currentTimeMillis() - LOOK_BACK_MILLIS else seen
        val own = exits.filter { it.processName == context.packageName }.sortedByDescending { it.timestamp }
        val byPid = RecordingRuntime.previous.filter { !it.clean }.flatMap { prior ->
            runCatching { manager?.getHistoricalProcessExitReasons(null, prior.pid, 8) }.getOrNull().orEmpty()
        }
        val candidates = (own + byPid).distinctBy { it.pid to it.timestamp }
        val selection = RecordingDiagnostics.select(RecordingRuntime.previous, candidates.map {
            RecordingDiagnostics.Exit(it.pid, it.processName, it.timestamp, it.reason, it.importance)
        }, context.packageName, since, prefs.getStringSet("recording-seen-ids", emptySet()).orEmpty())
        val unfinished = selection.interrupted
        val exit = selection.exit?.let { e -> candidates.firstOrNull { it.pid == e.pid && it.timestamp == e.at } }
        val detail = exit?.let { details(context, it) }
        if (selection.seen > since) prefs.edit().putLong(SEEN, maxOf(seen, selection.seen)).apply()
        if (unfinished != null) {
            prefs.edit().putStringSet("recording-seen-ids", (prefs.getStringSet("recording-seen-ids", emptySet()).orEmpty() + unfinished.id)
                .intersect(RecordingRuntime.previous.mapTo(HashSet()) { it.id })).apply()
            val progress = context.getString(R.string.exit_recording_header, unfinished.id) + ", PID ${unfinished.pid}, build=${unfinished.build}, ${unfinished.phase}, clean=${unfinished.clean}\n" +
                "wall=${unfinished.wall}, elapsed=${unfinished.elapsed}, uptime=${unfinished.uptime}\n" +
                "service=${unfinished.requested}/${unfinished.running}, PCM=${unfinished.firstPcm}..${unfinished.lastPcm}, " +
                "samples=${unfinished.samples}, bytes=${unfinished.bytes}, drops=${unfinished.drops}\n" +
                "readErrors=${unfinished.readErrors}, rebuilds=${unfinished.rebuilds}, silenced=${unfinished.silenced}, " +
                "trim=${unfinished.trim}, PSS=${unfinished.pssKb} KiB, cause=${unfinished.cause}"
            return Report(context.getString(R.string.exit_unfinished_recording), progress + "\n" +
                (detail ?: context.getString(R.string.exit_no_record)))
        }
        return exit?.let { Report(headline(context, it), detail.orEmpty()) }
    }

    private fun reasonName(reason: Int): String = when (reason) {
        0 -> "UNKNOWN"; 1 -> "EXIT_SELF"; 2 -> "SIGNALED"; 3 -> "LOW_MEMORY"; 4 -> "CRASH"
        5 -> "CRASH_NATIVE"; 6 -> "ANR"; 7 -> "INITIALIZATION_FAILURE"; 8 -> "PERMISSION_CHANGE"
        9 -> "EXCESSIVE_RESOURCE_USAGE"; 10 -> "USER_REQUESTED"; 11 -> "USER_STOPPED"
        12 -> "DEPENDENCY_DIED"; 13 -> "OTHER"; 14 -> "FREEZER"; 15 -> "PACKAGE_STATE_CHANGE"
        16 -> "PACKAGE_UPDATED"; else -> "UNKNOWN_$reason"
    }

    private fun headline(context: Context, exit: ApplicationExitInfo): String {
        val message = context.getString(when (exit.reason) {
            ApplicationExitInfo.REASON_CRASH -> R.string.exit_reason_crash
            ApplicationExitInfo.REASON_CRASH_NATIVE -> R.string.exit_reason_native
            ApplicationExitInfo.REASON_ANR -> R.string.exit_reason_anr
            ApplicationExitInfo.REASON_LOW_MEMORY -> R.string.exit_reason_low_memory
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> R.string.exit_reason_resources
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> R.string.exit_reason_startup
            else -> R.string.exit_reason_android
        })
        return if (exit.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) message
            else context.getString(R.string.exit_background, message)
    }

    private fun details(context: Context, exit: ApplicationExitInfo): String {
        val version = runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            "${info.versionName} (${info.longVersionCode})"
        }.getOrDefault("?")
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date(exit.timestamp))
        val lines = mutableListOf(
            "Penbrim ${context.packageName} $version, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}",
            context.getString(R.string.exit_time, time),
            context.getString(R.string.exit_reason, reasonName(exit.reason), exit.reason, exit.description.orEmpty()).trimEnd(),
            context.getString(R.string.exit_status, exit.importance, exit.status) + if (exit.reason == ApplicationExitInfo.REASON_SIGNALED)
                " " + when (exit.status) { 6 -> "SIGABRT"; 7 -> "SIGBUS"; 9 -> "SIGKILL"; 11 -> "SIGSEGV"; 15 -> "SIGTERM"; else -> "SIGNAL" } else "",
            context.getString(R.string.exit_memory, exit.pss / 1024, exit.rss / 1024),
        )
        val crash = File(context.filesDir, CRASH_FILE)
        val stack = crash.takeIf { it.isFile }?.let { file ->
            runCatching { file.inputStream().use { it.readNBytes(20_000).decodeToString() } }.getOrNull()?.let { text ->
                val at = text.substringBefore('\n').toLongOrNull() ?: 0L
                text.substringAfter('\n').takeIf { kotlin.math.abs(exit.timestamp - at) < 15_000 }
            }
        }
        val trace = stack ?: runCatching {
            exit.traceInputStream?.let(RecordingDiagnostics::trace)
        }.getOrNull()
        if (!trace.isNullOrBlank()) lines += listOf("", trace.take(MAX_TRACE))
        ErrorLog.attempt("ExitReport.delete") { crash.delete() }
        return lines.joinToString("\n")
    }
}
