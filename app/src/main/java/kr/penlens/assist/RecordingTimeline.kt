package kr.penlens.assist

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

internal object RecordingTimeline {
    @Volatile var onCheckpointProblem: (() -> Unit)? = null
    private const val MAX_ENTRIES = 20_000
    private const val MAX_BYTES = 2_000_000L
    private const val MAX_RECORDING_MILLIS = 7L * 24 * 60 * 60 * 1000
    private const val MAX_PAGE = 100_000

    data class Anchor(val atMillis: Long, val page: Int, val x: Float? = null, val y: Float? = null)

    fun begin(recording: File, startedElapsedMillis: Long) = Session(recording, startedElapsedMillis)

    internal class Session(private val recording: File, private val startedElapsedMillis: Long) {
        private val anchors = mutableListOf<Anchor>()
        private var finished = false
        private var revision = 0L
        private var persisted = -1L
        private val ticker = worker.scheduleAtFixedRate({ checkpoint() }, 15, 15, java.util.concurrent.TimeUnit.SECONDS)

        private fun changed(boundary: Boolean) {
            revision++
            if (boundary) worker.execute { checkpoint() }
        }
        private val checkpointLock = Any()
        fun checkpoint(): Boolean = synchronized(checkpointLock) {
            val (version, snapshot) = synchronized(this) snapshot@{
                if (finished || anchors.isEmpty() || persisted == revision) return@snapshot null
                revision to anchors.toList()
            } ?: return@synchronized true
            val success = write(pending(recording), JSONObject(encode(snapshot)).put("recording", recording.name).toString())
            if (success) synchronized(this) { persisted = version }
            else runCatching { onCheckpointProblem?.invoke() }
            success
        }

        @Synchronized
        fun mark(page: Int, x: Float? = null, y: Float? = null, elapsedMillis: Long) {
            if (finished || elapsedMillis < startedElapsedMillis || anchors.size >= MAX_ENTRIES) return
            val marker = Anchor(elapsedMillis - startedElapsedMillis, page, x, y)
            if (!valid(marker)) return
            val last = anchors.lastOrNull()
            if (last != null) {
                if (marker.atMillis < last.atMillis) return
                if (last.page == page) {
                    if (x == null) return
                    if (last.x != null && last.y != null && y != null && marker.atMillis - last.atMillis < 300 &&
                        abs(last.x - x) + abs(last.y - y) < .05f) return
                }
                if (marker.atMillis == last.atMillis) { anchors[anchors.lastIndex] = marker; changed(last.page != page); return }
            }
            val boundary = anchors.isEmpty() || anchors.last().page != page
            anchors += marker
            changed(boundary)
        }

        @Synchronized
        fun lastStroke(): Anchor? = anchors.lastOrNull { it.x != null }

        fun finishDetailed(durationMillis: Long, audioPublished: Boolean = true): Boolean = finishWith(audioPublished, durationMillis)
        fun finish(success: Boolean): Boolean = finishWith(success, null)
        private fun finishWith(success: Boolean, durationMillis: Long?): Boolean {
            val snapshot = synchronized(this) {
                if (finished) return false
                finished = true; ticker.cancel(false)
                anchors.filter { durationMillis == null || it.atMillis <= durationMillis }
            }
            return synchronized(checkpointLock) {
                if (snapshot.isNotEmpty()) {
                    if (!write(pending(recording), JSONObject(encode(snapshot)).put("recording", recording.name).toString()))
                        runCatching { onCheckpointProblem?.invoke() }
                }
                if (!success || snapshot.isEmpty() || !recording.isFile || recording.length() == 0L) return@synchronized false
                val output = sidecar(recording) ?: return@synchronized false
                val ok = write(output, encode(snapshot))
                if (ok) pending(recording).delete() else runCatching { onCheckpointProblem?.invoke() }
                ok
            }
        }
    }

    private val worker = java.util.concurrent.Executors.newSingleThreadScheduledExecutor {
        Thread(it, "recording-anchors").apply { isDaemon = true }
    }
    private fun pending(recording: File) = File(recording.parentFile, recording.name + ".anchors.pending.json")
    private fun write(output: File, json: String): Boolean = try {
        val temp = File.createTempFile(".recording-anchor-", ".tmp", output.parentFile)
        try {
            temp.outputStream().use { it.write(json.toByteArray(Charsets.UTF_8)); it.fd.sync() }
            Files.move(temp.toPath(), output.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            true
        } finally { temp.delete() }
    } catch (_: Exception) { false }

    fun recover(recording: File, durationMillis: Long): Boolean {
        val checkpoint = pending(recording)
        val output = sidecar(recording) ?: return false
        if (!recording.isFile || !checkpoint.isFile || checkpoint.length() !in 1..MAX_BYTES) return false
        return runCatching {
            val raw = checkpoint.inputStream().use { it.readNBytes(MAX_BYTES.toInt() + 1) }
            check(raw.size <= MAX_BYTES)
            val text = raw.toString(Charsets.UTF_8)
            check(JSONObject(text).getString("recording") == recording.name)
            val anchors = decode(text).filter { it.atMillis <= durationMillis }
            if (!write(output, encode(anchors))) return false
            checkpoint.delete()
            true
        }.getOrDefault(false)
    }

    fun read(recording: File): List<Anchor> {
        val source = sidecar(recording) ?: return emptyList()
        if (!recording.isFile || !source.isFile || source.length() !in 1..MAX_BYTES) return emptyList()
        return try {
            val raw = source.inputStream().buffered().use { input ->
                val out = java.io.ByteArrayOutputStream()
                val bytes = ByteArray(8192)
                while (true) {
                    val n = input.read(bytes)
                    if (n < 0) break
                    if (out.size() + n > MAX_BYTES) return emptyList()
                    out.write(bytes, 0, n)
                }
                out.toString("UTF-8")
            }
            decode(raw)
        } catch (_: Exception) { emptyList() }
    }

    fun at(anchors: List<Anchor>, timeMillis: Long): Anchor? {
        var low = 0
        var high = anchors.size - 1
        while (low <= high) {
            val middle = (low + high) ushr 1
            if (anchors[middle].atMillis <= timeMillis) low = middle + 1 else high = middle - 1
        }
        return anchors.getOrNull(high)
    }

    private fun sidecar(recording: File): File? {
        val parent = recording.absoluteFile.parentFile ?: return null
        if (!recording.extension.equals("m4a", ignoreCase = true)) return null
        return File(parent, recording.name + ".anchors.json")
    }

    private fun encode(anchors: List<Anchor>): String = JSONObject().put("version", 1).put("anchors",
        JSONArray().apply {
            anchors.forEach { a ->
                put(JSONArray().put(a.atMillis).put(a.page).apply {
                    if (a.x != null && a.y != null) { put(a.x.toDouble()); put(a.y.toDouble()) }
                })
            }
        }).toString()

    private fun decode(raw: String): List<Anchor> {
        val content = JSONObject(raw)
        if (content.getInt("version") != 1) throw IOException()
        val values = content.getJSONArray("anchors")
        if (values.length() > MAX_ENTRIES) throw IOException()
        var previous = -1L
        return List(values.length()) { index ->
            val entry = values.getJSONArray(index)
            if (entry.length() != 2 && entry.length() != 4) throw IOException()
            val anchor = Anchor(entry.getLong(0), entry.getInt(1),
                if (entry.length() == 4) entry.getDouble(2).toFloat() else null,
                if (entry.length() == 4) entry.getDouble(3).toFloat() else null)
            if (!valid(anchor) || anchor.atMillis <= previous) throw IOException()
            previous = anchor.atMillis
            anchor
        }
    }

    private fun valid(anchor: Anchor) = anchor.atMillis in 0..MAX_RECORDING_MILLIS && anchor.page in 0..MAX_PAGE &&
        ((anchor.x == null && anchor.y == null) ||
            (anchor.x != null && anchor.y != null && anchor.x in 0f..1f && anchor.y in 0f..1f))
}
