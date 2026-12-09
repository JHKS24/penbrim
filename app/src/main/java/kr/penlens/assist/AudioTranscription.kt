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
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject

internal object AudioTranscription {
    const val MAX_AUDIO_BYTES = 25_000_000L
    const val MODEL = "gpt-transcribe"
    private const val MAX_RESPONSE_BYTES = 2_000_000
    private const val URL_STRING = "https://api.openai.com/v1/audio/transcriptions"

    internal class Failure(message: String, val status: Int = 0) : IOException(message)

    internal class Request {
        private val canceled = AtomicBoolean()
        private val current = AtomicReference<HttpsURLConnection?>()

        fun cancel() {
            canceled.set(true)
            current.get()?.let { active ->
                Thread({ runCatching { active.disconnect() } }, "penlens-transcript-cancel").apply { isDaemon = true }.start()
            }
        }

        fun transcribe(audio: File, key: String, approvedLength: Long, allowSilence: Boolean = false): String {
            try {
                validateRecording(audio)
                checkLength(approvedLength)
                if (audio.length() != approvedLength) throw Failure("확인한 뒤 녹음 파일이 바뀌었어요. 다시 선택해 주세요.")
                val credential = key.trim()
                if (!validKey(credential)) throw Failure("설정에서 OpenAI API 키를 먼저 연결해 주세요.")
                checkCanceled()
                val multipart = Multipart(approvedLength)
                val connection = URL(URL_STRING).openConnection() as HttpsURLConnection
                current.set(connection)
                try {
                    checkCanceled()
                    connection.instanceFollowRedirects = false
                    connection.useCaches = false
                    connection.connectTimeout = 20_000
                    connection.readTimeout = 120_000
                    connection.requestMethod = "POST"
                    connection.doOutput = true
                    connection.setRequestProperty("Authorization", "Bearer $credential")
                    connection.setRequestProperty("Accept", "application/json")
                    connection.setRequestProperty("Content-Type", multipart.contentType)
                    connection.setFixedLengthStreamingMode(multipart.length)
                    audio.inputStream().buffered().use { src ->
                        connection.outputStream.use { dst -> multipart.write(src, dst, ::checkCanceled) }
                    }
                    checkCanceled()
                    val code = connection.responseCode
                    if (code !in 200..299) throw Failure(httpError(code), code)
                    val raw = connection.inputStream.buffered().use { src ->
                        val data = ByteArrayOutputStream(4096)
                        val chunk = ByteArray(8192)
                        while (true) {
                            checkCanceled()
                            val count = src.read(chunk)
                            if (count < 0) break
                            if (data.size() + count > MAX_RESPONSE_BYTES) throw Failure("받은 전사 결과가 너무 커요.")
                            data.write(chunk, 0, count)
                        }
                        data.toString("UTF-8")
                    }
                    kr.penlens.provider.ApiUsage.shared?.addAudio(MODEL, kr.penlens.provider.ApiUsage.mediaSeconds(audio))
                    checkCanceled()
                    return parse(raw, allowSilence)
                } finally {
                    current.compareAndSet(connection, null)
                    connection.disconnect()
                }
            } catch (e: Failure) { throw e }
            catch (_: Exception) {
                checkCanceled()
                throw Failure("OpenAI 전사 서버에 연결하지 못했어요. 인터넷 연결을 확인하고 다시 시도해 주세요.")
            }
        }

        private fun checkCanceled() {
            if (canceled.get() || Thread.currentThread().isInterrupted) throw Failure("전사를 중지했어요.")
        }
    }

    fun validKey(key: String) = key.startsWith("sk-") && key.length in 12..1024 && key.all { it.isLetterOrDigit() && it.code < 128 || it == '-' || it == '_' }

    fun validateRecording(file: File) {
        if (!file.isFile || !file.extension.equals("m4a", ignoreCase = true))
            throw Failure("저장된 M4A 녹음 파일을 선택해 주세요.")
        checkLength(file.length())
    }

    private fun checkLength(length: Long) {
        if (length <= 0) throw Failure("녹음 파일이 비어 있어요.")
        if (length > MAX_AUDIO_BYTES) throw Failure("25MB가 넘는 녹음은 전사할 수 없어요. 더 짧은 녹음을 선택해 주세요.")
    }

    internal fun parse(raw: String, allowSilence: Boolean = false): String {
        val text = try { JSONObject(raw).opt("text") as? String } catch (_: Exception) { null }
        val clean = text?.trim().orEmpty()
        if (clean.isEmpty() && text != null && allowSilence) return ""
        if (clean.isEmpty()) throw Failure("인식된 말이 없거나 OpenAI 전사 응답이 올바르지 않아요.")
        return clean
    }

    internal fun httpError(status: Int): String = when (status) {
        401, 403 -> "OpenAI API 키 또는 모델 권한을 확인해 주세요."
        413 -> "이 녹음은 OpenAI에 보내기에는 너무 커요."
        429 -> "OpenAI API 사용 한도에 도달했어요. 사용량과 결제를 확인해 주세요."
        in 500..599 -> "OpenAI 전사 서비스에서 오류가 발생했어요. 잠시 후 다시 시도해 주세요."
        else -> "OpenAI가 전사 요청을 처리하지 못했어요. (HTTP $status)"
    }

    internal class Multipart(private val audioSize: Long, private val boundary: String = "PenLens-" + UUID.randomUUID()) {
        init {
            checkLength(audioSize)
            require(boundary.matches(Regex("[A-Za-z0-9-]{8,72}")))
        }

        private val header = ("--$boundary\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\n$MODEL\r\n" +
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
                if (count <= 0) throw Failure("보내는 중 녹음 파일이 바뀌었어요. 다시 선택해 주세요.")
                output.write(scratch, 0, count)
                pending -= count
            }
            canceled()
            if (input.read() != -1) throw Failure("보내는 중 녹음 파일이 바뀌었어요. 다시 선택해 주세요.")
            output.write(footer)
        }
    }
}
