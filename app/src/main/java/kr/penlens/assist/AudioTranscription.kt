package kr.penlens.assist

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.net.HttpURLConnection
import java.net.Proxy
import org.json.JSONObject
import kr.penlens.error.ErrorCode
import kr.penlens.error.line
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorLine
import kr.penlens.error.ErrorText

internal object AudioTranscription {
    const val MAX_AUDIO_BYTES = 25_000_000L
    const val MODEL = "gpt-transcribe"
    private const val MAX_RESPONSE_BYTES = 2_000_000

    internal class Failure(line: ErrorLine, val status: Int = 0) : CodedIOException(line) {
        constructor(message: String, status: Int = 0) : this(ErrorText.app(message), status)
    }

    class Endpoint(val address: String, val model: String, val engine: String, val local: Boolean)
    private val openAi = Endpoint("https://api.openai.com/v1/audio/transcriptions", MODEL, "openai", false)

    internal class Request {
        private val canceled = AtomicBoolean()
        private val current = AtomicReference<HttpURLConnection?>()

        fun cancel() {
            canceled.set(true)
            Thread({
                current.get()?.disconnect()
            }, "penlens-transcript-cancel").apply { isDaemon = true }.start()
        }

        fun transcribe(audio: File, key: String, approvedLength: Long, allowSilence: Boolean = false,
                       target: Endpoint = openAi): String {
            try {
                validateRecording(audio, target.engine)
                if (audio.length() != approvedLength) throw Failure(ErrorCode.TRN_568.line())
                if (target.engine == "openai" && !validKey(key)) throw Failure(ErrorCode.TRN_569.line())
                checkCanceled()
                val multipart = Multipart(approvedLength, target = target)
                val url = URL(target.address)
                val connection = (if (target.local) url.openConnection(Proxy.NO_PROXY) else url.openConnection()) as HttpURLConnection
                current.set(connection)
                try {
                    checkCanceled()
                    connection.instanceFollowRedirects = false
                    connection.useCaches = false
                    connection.connectTimeout = 20_000
                    connection.readTimeout = 120_000
                    connection.requestMethod = "POST"
                    connection.doOutput = true
                    if (key.isNotEmpty()) connection.setRequestProperty("Authorization", "Bearer " + key)
                    connection.setRequestProperty("Accept", "application/json")
                    connection.setRequestProperty("Content-Type", multipart.contentType)
                    connection.setFixedLengthStreamingMode(multipart.length)
                    audio.inputStream().buffered().use { src ->
                        connection.outputStream.use { dst -> multipart.write(src, dst, ::checkCanceled) }
                    }
                    checkCanceled()
                    val code = connection.responseCode
                    if (code !in 200..299) throw Failure(if (target.engine == "openai") httpError(code) else ErrorCode.TRN_626.line(code), code)
                    val raw = connection.inputStream.buffered().use { src ->
                        val data = ByteArrayOutputStream(4096)
                        val chunk = ByteArray(8192)
                        while (true) {
                            checkCanceled()
                            val count = src.read(chunk)
                            if (count < 0) break
                            if (data.size() + count > MAX_RESPONSE_BYTES) throw Failure(ErrorCode.TRN_570.line())
                            data.write(chunk, 0, count)
                        }
                        data.toString("UTF-8")
                    }
                    if (target.engine == "openai") kr.penlens.provider.ApiUsage.shared?.addAudio(target.model, kr.penlens.provider.ApiUsage.mediaSeconds(audio))
                    checkCanceled()
                    return parse(raw, allowSilence)
                } finally {
                    current.compareAndSet(connection, null)
                    connection.disconnect()
                }
            } catch (e: Exception) {
                checkCanceled()
                if (e is Failure) throw e
                throw Failure(when {
                    e is java.net.SocketException && e.message.orEmpty().contains("EPERM") -> ErrorCode.TRN_634
                    target.engine == "openai" -> ErrorCode.TRN_571
                    else -> ErrorCode.TRN_627
                }.line())
            }
        }

        private fun checkCanceled() {
            if (canceled.get() || Thread.currentThread().isInterrupted) throw Failure(ErrorCode.TRN_572.line())
        }
    }

    fun validKey(key: String) = key.startsWith("sk-") && key.length in 12..1024 && key.all { it.isLetterOrDigit() && it.code < 128 || it == '-' || it == '_' }

    fun validateRecording(file: File, engine: String = "openai") {
        if (!file.isFile || !file.extension.equals("m4a", ignoreCase = true))
            throw Failure(ErrorCode.TRN_573.line())
        val length = file.length()
        if (length <= 0) throw Failure(ErrorCode.TRN_574.line())
        if (length > MAX_AUDIO_BYTES && engine in listOf("openai", "groq")) throw Failure(ErrorCode.TRN_635.line())
    }

    internal fun parse(raw: String, allowSilence: Boolean = false): String {
        val text = try { JSONObject(raw).opt("text") as? String } catch (_: Exception) { null }
        val clean = text?.trim().orEmpty()
        if (clean.isEmpty() && text != null && allowSilence) return ""
        if (clean.isEmpty()) throw Failure(ErrorCode.TRN_576.line())
        return clean
    }

    internal fun httpError(status: Int): ErrorLine = when (status) {
        401, 403 -> ErrorCode.TRN_552.line()
        413 -> ErrorCode.TRN_553.line()
        429 -> ErrorCode.TRN_554.line()
        in 500..599 -> ErrorCode.TRN_555.line()
        else -> ErrorCode.TRN_556.line(status)
    }

    internal class Multipart(private val audioSize: Long, private val boundary: String = "PenLens-" + UUID.randomUUID(), target: Endpoint = openAi) {
        init {
            require(audioSize > 0 && (target.engine !in listOf("openai", "groq") || audioSize <= MAX_AUDIO_BYTES))
            require(boundary.matches(Regex("[A-Za-z0-9-]{8,72}")))
        }

        private val header = ("--$boundary\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\n${target.model}\r\n" +
            "--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"recording.m4a\"\r\n" +
            "Content-Type: audio/mp4\r\n\r\n").toByteArray(Charsets.US_ASCII)
        private val footer = "\r\n--$boundary--\r\n".toByteArray(Charsets.US_ASCII)
        val length = header.size.toLong() + audioSize + footer.size
        val contentType = "multipart/form-data; boundary=$boundary"

        fun write(input: InputStream, output: OutputStream, canceled: () -> Unit = {}) {
            canceled()
            output.write(header)
            val scratch = ByteArray(32 * 1024)
            var pending = audioSize
            while (pending > 0) {
                canceled()
                val count = input.read(scratch, 0, minOf(pending, scratch.size.toLong()).toInt())
                if (count <= 0) throw Failure(ErrorCode.TRN_577.line())
                output.write(scratch, 0, count)
                pending -= count
            }
            canceled()
            if (input.read() != -1) throw Failure(ErrorCode.TRN_577.line())
            output.write(footer)
        }
    }
}
