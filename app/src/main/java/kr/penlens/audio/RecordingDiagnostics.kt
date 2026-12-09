package kr.penlens.audio

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.*
import java.util.Properties
import java.util.UUID

internal class RecordingDiagnostics(
    private val directory: File,
    private val wall: () -> Long = System::currentTimeMillis,
    private val elapsed: () -> Long = { System.nanoTime() / 1_000_000 },
    private val uptime: () -> Long = elapsed,
    private val publish: (File, ByteArray) -> Unit = ::atomicBytes,
) {
    data class Snapshot(
        val id: String, val pid: Int, val build: String, val began: Long,
        val phase: String = "STARTING", val wall: Long = 0, val elapsed: Long = 0, val uptime: Long = 0,
        val requested: Boolean = false, val running: Boolean = false,
        val firstPcm: Long = -1, val lastPcm: Long = -1, val samples: Long = 0, val bytes: Long = 0,
        val drops: Long = 0, val readErrors: Int = 0, val rebuilds: Int = 0,
        val silenced: Boolean = false, val trim: Int = 0, val pssKb: Int = 0,
        val cause: String = "", val clean: Boolean = false,
    )
    data class Exit(val pid: Int, val process: String, val at: Long, val reason: Int, val importance: Int)

    fun begin(pid: Int, build: String) = Snapshot(UUID.randomUUID().toString(), pid, build.take(80), wall())
    fun stamp(s: Snapshot) = s.copy(wall = wall(), elapsed = elapsed(), uptime = uptime())
    fun write(snapshot: Snapshot): Boolean = runCatching {
        directory.mkdirs()
        directory.listFiles().orEmpty().filter {
            (it.name.startsWith(".evidence-") && it.name.endsWith(".tmp")) ||
                (it.name.matches(Regex("[a-f0-9-]{36}[.]properties")) && it.length() !in 1..32768)
        }.forEach { check(it.delete() || !it.exists()) }
        val s = snapshot.takeIf { it.wall > 0 } ?: stamp(snapshot)
        val p = Properties().apply {
            setProperty("version", "1")
            setProperty("id", s.id); setProperty("pid", "${s.pid}"); setProperty("build", s.build)
            setProperty("began", "${s.began}"); setProperty("phase", s.phase.take(40))
            setProperty("wall", "${s.wall}"); setProperty("elapsed", "${s.elapsed}"); setProperty("uptime", "${s.uptime}")
            setProperty("requested", "${s.requested}"); setProperty("running", "${s.running}")
            setProperty("firstPcm", "${s.firstPcm}"); setProperty("lastPcm", "${s.lastPcm}")
            setProperty("samples", "${s.samples}"); setProperty("bytes", "${s.bytes}"); setProperty("drops", "${s.drops}")
            setProperty("readErrors", "${s.readErrors}"); setProperty("rebuilds", "${s.rebuilds}")
            setProperty("silenced", "${s.silenced}"); setProperty("trim", "${s.trim}"); setProperty("pssKb", "${s.pssKb}")
            setProperty("cause", s.cause.take(80)); setProperty("clean", "${s.clean}")
        }
        val out = java.io.ByteArrayOutputStream().apply { p.store(this, null) }.toByteArray()
        check(out.size <= 32 * 1024)
        publish(File(directory, "${s.id}.properties"), out)
        files().sortedByDescending { if (it.name == "${s.id}.properties") Long.MAX_VALUE else it.lastModified() }.drop(2).forEach { check(it.delete() || !it.exists()) }
        check(files().size <= 2 && files().sumOf { it.length() } <= 65536)
    }.isSuccess

    fun read(): List<Snapshot> = files().sortedByDescending { it.lastModified() }.take(2).mapNotNull { file ->
        runCatching {
            check(file.length() in 1..32768)
            val p = Properties().apply { file.inputStream().use { load(it.readNBytes(32769).inputStream()) } }
            fun v(k: String) = p.getProperty(k) ?: error(k)
            check(v("version") == "1")
            val id = v("id"); UUID.fromString(id)
            Snapshot(id, v("pid").toInt(), v("build"), v("began").toLong(), v("phase"),
                v("wall").toLong(), v("elapsed").toLong(), v("uptime").toLong(),
                v("requested").toBoolean(), v("running").toBoolean(), v("firstPcm").toLong(), v("lastPcm").toLong(),
                v("samples").toLong(), v("bytes").toLong(), v("drops").toLong(), v("readErrors").toInt(),
                v("rebuilds").toInt(), v("silenced").toBoolean(), v("trim").toInt(), v("pssKb").toInt(),
                v("cause"), v("clean").toBoolean())
        }.getOrNull()
    }
    private fun files() = directory.listFiles().orEmpty().filter { it.name.matches(Regex("[a-f0-9-]{36}\\.properties")) }

    companion object {
        data class Selection(val exit: Exit?, val interrupted: Snapshot?, val seen: Long)
        fun select(snapshots: List<Snapshot>, exits: List<Exit>, process: String, since: Long,
            recordingSeen: Set<String> = emptySet(), perceptibleImportance: Int = 230): Selection {
            val own = exits.filter { it.process == process }.sortedByDescending { it.at }
            val interrupted = snapshots.firstOrNull {
                !it.clean && it.phase !in listOf("COMPLETE", "PARTIAL", "FAILED") && it.id !in recordingSeen
            }
            val correlated = interrupted?.let { matching(it, own, process) }
            val normal = own.firstOrNull { e -> e.at > since && when (e.reason) {
                4,5,6,7 -> true
                0,2,3,9,12,13,14 -> e.importance <= perceptibleImportance
                else -> false
            } }
            return Selection(if (interrupted != null) correlated else normal, interrupted, maxOf(since, own.maxOfOrNull { it.at } ?: since))
        }
        fun matching(s: Snapshot, exits: List<Exit>, process: String): Exit? = exits.filter {
            it.process == process && it.pid == s.pid && it.at >= s.began && it.at >= s.wall - 5_000
        }.maxByOrNull { it.at }
        fun trace(input: InputStream): String = input.use { it.readNBytes(8192).toString(Charsets.UTF_8) }
        fun atomicBytes(file: File, bytes: ByteArray) {
            val temp = File.createTempFile(".evidence-", ".tmp", file.parentFile)
            try {
                temp.outputStream().use { it.write(bytes); it.fd.sync() }
                Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } finally { temp.delete() }
        }
    }
}
