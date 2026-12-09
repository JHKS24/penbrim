package kr.penlens.render

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.FrameMetrics
import android.view.MotionEvent
import android.view.Window
import java.util.concurrent.ConcurrentHashMap

internal object Perf {
    const val TAG = "PenLensPerf"
    @JvmField val on: Boolean = runCatching { Log.isLoggable(TAG, Log.DEBUG) }.getOrDefault(false)
    private val marks = ConcurrentHashMap<String, Long>()

    fun now(): Long = if (android.os.Build.VERSION.SDK_INT >= 35) SystemClock.uptimeNanos() else System.nanoTime()

    fun begin(name: String) { if (on) marks[name] = now() }

    fun pending(name: String) = on && marks.containsKey(name)

    fun end(name: String, detail: String = "") {
        if (!on) return
        val start = marks.remove(name) ?: return
        Log.d(TAG, "$name ms=${ms(now() - start)} $detail".trimEnd())
    }

    fun span(name: String, start: Long, detail: String = "") {
        if (on) Log.d(TAG, "$name ms=${ms(now() - start)} $detail".trimEnd())
    }

    fun log(line: String) { if (on) Log.d(TAG, line) }

    fun ms(nanos: Long) = "%.2f".format(nanos / 1e6)

    fun eventNanos(e: MotionEvent): Long =
        if (Build.VERSION.SDK_INT >= 34) { if (e.historySize > 0) e.getHistoricalEventTimeNanos(0) else e.eventTimeNanos }
        else (if (e.historySize > 0) e.getHistoricalEventTime(0) else e.eventTime) * 1_000_000L

    fun activity(context: Context): Activity? {
        var c: Context? = context
        while (c is ContextWrapper) { if (c is Activity) return c; c = c.baseContext }
        return null
    }
}

internal class FrameProbe(private val window: Window) {
    class Note(val input: Long, val kind: String, val touch: Long, val draw: Long, val rec: Long, val dry: Long, val wet: Long)

    private val notes = ConcurrentHashMap<Long, Note>()
    private val thread = HandlerThread("penlens-perf").apply { start() }
    private val listener = Window.OnFrameMetricsAvailableListener { _, m, dropped -> report(m, dropped) }

    fun start() = runCatching { window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper)) }

    fun stop() {
        runCatching { window.removeOnFrameMetricsAvailableListener(listener) }
        thread.quitSafely()
    }

    fun note(drawingTimeMs: Long, note: Note) { notes[drawingTimeMs] = note }

    private fun report(m: FrameMetrics, dropped: Int) {
        val vsync = m.getMetric(FrameMetrics.VSYNC_TIMESTAMP)
        val key = vsync / 1_000_000L
        val n = notes.remove(key)
        if (notes.size > 64) notes.keys.filter { it < key - 2_000 }.forEach { notes.remove(it) }
        val intended = m.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)
        val total = m.getMetric(FrameMetrics.TOTAL_DURATION)
        val gpu = if (Build.VERSION.SDK_INT >= 31) m.getMetric(FrameMetrics.GPU_DURATION) else 0L
        val sync = m.getMetric(FrameMetrics.SYNC_DURATION)
        val cmd = m.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION)
        val lat = if (n != null && n.input > 0) Perf.ms(intended + total - n.input) else "-"
        val first = m.getMetric(FrameMetrics.FIRST_DRAW_FRAME)
        Log.d(Perf.TAG, "frame kind=${n?.kind ?: "-"} lat=$lat total=${Perf.ms(total)} touch=${n?.let { Perf.ms(it.touch) } ?: "-"} " +
            "draw=${n?.let { Perf.ms(it.draw) } ?: "-"} rec=${n?.let { Perf.ms(it.rec) } ?: "-"} dry=${n?.let { Perf.ms(it.dry) } ?: "-"} " +
            "wet=${n?.let { Perf.ms(it.wet) } ?: "-"} sync=${Perf.ms(sync)} cmd=${Perf.ms(cmd)} gpu=${Perf.ms(gpu)} dropped=$dropped first=$first")
    }
}
