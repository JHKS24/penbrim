package kr.penlens.sync

import kr.penlens.assist.TranscriptText
import kr.penlens.storage.RecordingNames
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

object TranscriptionProtocol {
    const val REQUESTS = "penlens-transcribe-requests-v1.json"
    const val MAX_BYTES = 2 * 1024 * 1024
    const val MAX_ENTRIES = 3000
    const val MAX_SEGMENTS = 20000
    const val MAX_TEXT = 1_000_000
    const val MAX_MILLIS = 7 * 24 * 60 * 60 * 1000L
    private val HOST = Regex("[a-f0-9-]{36}")
    val RESULT_NAME = Regex("penlens-transcript-v1-[a-f0-9]{64}-[0-9]{10,19}[.]json")
    data class Request(val id: String, val recording: String, val language: String, val at: Long, val host: String)
    data class Segment(val start: Long, val end: Long, val text: String)
    data class Result(val id: String, val recording: String, val language: String, val at: Long, val segments: List<Segment>) {
        fun text(): String = segments.joinToString("\n\n") { TranscriptText.paragraph(it.start, it.text) }
    }
    fun resultName(id: String, recording: String): String {
        require(RecordingNames.ID.matches(id) && RecordingNames.recording(recording))
        val hash = MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        return "penlens-transcript-v1-$hash-${recording.removeSuffix(".m4a")}.json"
    }
    fun language(value: String) = value in listOf("ko-KR", "en-US")
    private fun root(bytes: ByteArray): JSONObject {
        require(bytes.size in 1..MAX_BYTES)
        return RecordingNames.json(bytes).also { require(RecordingNames.integer(it.get("version")) == 1L) }
    }
    private fun common(row: JSONObject) {
        require(RecordingNames.ID.matches(RecordingNames.string(row.get("id"))) && RecordingNames.recording(RecordingNames.string(row.get("recording"))) &&
            language(RecordingNames.string(row.get("language"))) && RecordingNames.integer(row.get("at")) > 0)
    }
    fun requests(bytes: ByteArray): List<Request> {
        val rows = root(bytes).getJSONArray("entries")
        require(rows.length() <= MAX_ENTRIES)
        val unique = mutableSetOf<Triple<String, String, String>>()
        return List(rows.length()) { i ->
            val row = rows.getJSONObject(i); common(row)
            val host = RecordingNames.string(row.get("host")); require(HOST.matches(host))
            val request = Request(RecordingNames.string(row.get("id")), RecordingNames.string(row.get("recording")), RecordingNames.string(row.get("language")), RecordingNames.integer(row.get("at")), host)
            require(unique.add(Triple(request.id, request.recording, request.host)))
            request
        }
    }
    fun result(bytes: ByteArray, expectedName: String? = null): Result {
        val root = root(bytes); common(root)
        require(RecordingNames.string(root.get("engine")) == "apple-speech")
        val rows = root.getJSONArray("segments")
        require(rows.length() in 1..MAX_SEGMENTS)
        var previous = 0L; var textSize = 0
        val segments = List(rows.length()) { i ->
            val row = rows.getJSONArray(i); require(row.length() == 3)
            val start = RecordingNames.integer(row.get(0)); val end = RecordingNames.integer(row.get(1)); val text = RecordingNames.string(row.get(2))
            textSize += text.length
            require(start in previous..MAX_MILLIS && end in start..MAX_MILLIS && text.isNotBlank() && text.length <= 16000 && textSize <= MAX_TEXT)
            require(text.none { it.isISOControl() && it !in "\n\r\t" })
            previous = start
            Segment(start, end, text)
        }
        val result = Result(RecordingNames.string(root.get("id")), RecordingNames.string(root.get("recording")), RecordingNames.string(root.get("language")), RecordingNames.integer(root.get("at")), segments)
        require(expectedName == null || resultName(result.id, result.recording) == expectedName)
        return result
    }
    private fun common(id: String, recording: String, language: String, at: Long) = JSONObject()
        .put("id", id).put("recording", recording).put("language", language).put("at", at)
    fun encodeRequests(entries: List<Request>): ByteArray {
        val rows = JSONArray()
        entries.forEach { rows.put(common(it.id, it.recording, it.language, it.at).put("host", it.host)) }
        return JSONObject().put("version", 1).put("entries", rows).toString().toByteArray(Charsets.UTF_8).also { requests(it) }
    }
    fun encodeResult(result: Result): ByteArray {
        val rows = JSONArray(); result.segments.forEach { rows.put(JSONArray().put(it.start).put(it.end).put(it.text)) }
        return common(result.id, result.recording, result.language, result.at).put("version", 1).put("engine", "apple-speech")
            .put("segments", rows).toString().toByteArray(Charsets.UTF_8).also { result(it) }
    }
}
