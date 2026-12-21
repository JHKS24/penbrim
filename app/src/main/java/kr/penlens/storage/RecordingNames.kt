package kr.penlens.storage

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

object RecordingNames {
    const val NAME = "penlens-recordings-v1.json"
    const val MAX_BYTES = 2 * 1024 * 1024
    const val MAX_RECORDINGS = 3000
    const val MAX_TRANSCRIPTS = 100
    val ID = Regex("[A-Za-z0-9_-]{1,80}")
    val RECORDING = Regex("[0-9]{10,19}[.]m4a")
    val servers = setOf("groq", "local", "compatible")
    data class Link(val file: String, val engine: String, val at: Long)
    data class Row(val file: String, val number: Int, val title: String?, val transcripts: List<Link>)
    data class Index(val next: Int, val recordings: List<Row>)

    fun recording(name: String): Boolean = RECORDING.matches(name) &&
        name.removeSuffix(".m4a").toLongOrNull()?.let { it > 0 } == true
    fun attachment(name: String): Boolean = name.isNotBlank() && name !in listOf(".", "..", NAME) &&
        name.toByteArray(Charsets.UTF_8).size <= 240 && name.none { it == '/' || it == '\\' || it.isISOControl() }
    fun integer(value: Any?): Long = when (value) {
        is Int -> value.toLong()
        is Long -> value
        else -> throw CodedIOException(ErrorCode.TRN_541)
    }
    fun string(value: Any?): String = value as? String ?: throw CodedIOException(ErrorCode.TRN_542)
    fun json(bytes: ByteArray): JSONObject = JSONObject(Charsets.UTF_8.newDecoder()
        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        .decode(java.nio.ByteBuffer.wrap(bytes)).toString())
    fun parse(bytes: ByteArray): Index {
        require(bytes.size <= MAX_BYTES)
        val root = json(bytes)
        require(integer(root.get("version")) == 1L)
        val next = integer(root.get("next"))
        require(next in 1..Int.MAX_VALUE.toLong())
        val rows = root.getJSONArray("recordings")
        require(rows.length() <= MAX_RECORDINGS)
        val files = mutableSetOf<String>(); val numbers = mutableSetOf<Int>()
        val attachments = mutableSetOf<String>()
        val parsed = List(rows.length()) { i ->
            val row = rows.getJSONObject(i)
            val file = string(row.get("file"))
            val number = integer(row.get("number"))
            require(recording(file) && files.add(file) && number in 1 until next && numbers.add(number.toInt()))
            require(row.has("title"))
            val title = if (row.isNull("title")) null else string(row.get("title"))
            require(title == null || (title.isNotBlank() && title.length <= 120 && title.none { it.isISOControl() }))
            val links = row.getJSONArray("transcripts")
            require(links.length() <= MAX_TRANSCRIPTS)
            Row(file, number.toInt(), title, List(links.length()) { j ->
                val link = links.getJSONObject(j)
                val name = string(link.get("file")); val engine = string(link.get("engine")); val at = integer(link.get("at"))
                require(attachment(name) && name.endsWith(".txt") && attachments.add(name) &&
                    engine in listOf("device", "mac", "openai") && at > 0)
                val provider = link.optString("provider").takeIf { engine == "openai" && it in servers }
                Link(name, provider ?: engine, at)
            })
        }
        return Index(next.toInt(), parsed)
    }
    fun encode(index: Index): ByteArray {
        val rows = JSONArray()
        index.recordings.forEach { row ->
            val links = JSONArray()
            row.transcripts.forEach {
                val provider = it.engine.takeIf(servers::contains)
                links.put(JSONObject().put("file", it.file).put("engine", if (provider == null) it.engine else "openai")
                    .put("provider", provider).put("at", it.at))
            }
            rows.put(JSONObject().put("file", row.file).put("number", row.number)
                .put("title", row.title ?: JSONObject.NULL).put("transcripts", links))
        }
        return JSONObject().put("version", 1).put("next", index.next).put("recordings", rows).toString()
            .toByteArray(Charsets.UTF_8).also { parse(it) }
    }

    internal fun read(file: File, limit: Int = MAX_BYTES): ByteArray {
        require(file.isFile && file.length() in 1..limit.toLong())
        return file.inputStream().use { it.readNBytes(limit + 1) }.also { require(it.size <= limit) }
    }
    internal fun atomic(file: File, bytes: ByteArray, staging: File = file.parentFile!!) {
        file.parentFile!!.mkdirs()
        staging.mkdirs()
        val temp = File.createTempFile(".recording-", ".tmp", staging)
        try {
            temp.outputStream().use { it.write(bytes); it.fd.sync() }
            NotebookChanges.willPublish(file)
            Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { temp.delete() }
    }
    fun safeTitle(title: String): String {
        val cleaned = title.map { if (it.isISOControl() || it in "/\\:*?\"<>|") '_' else it }.joinToString("")
            .trim().trimEnd('.', ' ').ifBlank { "녹음" }
        var end = cleaned.length.coerceAtMost(120)
        while (cleaned.substring(0, end).toByteArray(Charsets.UTF_8).size > 160 ||
            (end > 0 && cleaned[end - 1].isHighSurrogate())) end--
        return cleaned.substring(0, end)
    }
}

object RecordingDeletions {
    const val NAME = "penlens-recording-deletions-v1.json"
    const val MAX_ENTRIES = 30000
    internal fun prune(attachments: File, recordings: File, deleted: Set<String>, staging: File) {
        if (deleted.isEmpty()) return
        val names = File(attachments, RecordingNames.NAME)
        val index = runCatching { RecordingNames.parse(RecordingNames.read(names)) }.getOrNull()
        val transcripts = index?.recordings.orEmpty().filter { it.file in deleted }
            .flatMap { it.transcripts }.map { it.file }.toSet()
        fun remove(file: File) {
            if (!file.deleteRecursively() && file.exists()) throw CodedIOException(ErrorCode.TRN_543)
        }
        recordings.listFiles().orEmpty().filter { it.name.substringBefore('.') + ".m4a" in deleted }.forEach(::remove)
        attachments.listFiles().orEmpty().filter { file ->
            file.name in transcripts || Regex("[0-9]{10,19}-([0-9]{10,19})-전사[.]txt").matchEntire(file.name)
                ?.groupValues?.get(1)?.let { "$it.m4a" in deleted } == true
        }.forEach(::remove)
        if (index != null && index.recordings.any { it.file in deleted })
            RecordingNames.atomic(names, RecordingNames.encode(index.copy(recordings = index.recordings.filterNot { it.file in deleted })), staging)
        if (read(attachments) != deleted) write(attachments, deleted, staging)
    }
    fun read(attachments: File): Set<String> {
        val file = File(attachments, NAME)
        if (!file.exists()) return emptySet()
        val root = RecordingNames.json(RecordingNames.read(file))
        require(RecordingNames.integer(root.get("version")) == 1L)
        val rows = root.getJSONArray("recordings")
        require(rows.length() <= MAX_ENTRIES)
        val result = linkedSetOf<String>()
        repeat(rows.length()) {
            val name = RecordingNames.string(rows.get(it))
            require(RecordingNames.recording(name) && result.add(name))
        }
        return result
    }
    fun write(attachments: File, deleted: Set<String>, staging: File) {
        require(deleted.size <= MAX_ENTRIES && deleted.all(RecordingNames::recording))
        val bytes = JSONObject().put("version", 1).put("recordings", JSONArray(deleted.sorted()))
            .toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= RecordingNames.MAX_BYTES)
        RecordingNames.atomic(File(attachments, NAME), bytes, staging)
    }
}
