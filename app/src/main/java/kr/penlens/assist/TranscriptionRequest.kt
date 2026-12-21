package kr.penlens.assist

import java.io.File
import kr.penlens.error.ErrorCode
import kr.penlens.error.line
import kr.penlens.sync.SyncRetry

internal class TranscriptionRequest(private val target: TranscriptionTarget) {
    private val http = AudioTranscription.Request()
    private val connection = ConnectionAttempt()
    @Volatile private var cancelled = false

    fun cancel() {
        cancelled = true
        if (target.peer == null) http.cancel()
        else Thread({ connection.close() }, "penbrim-mac-cancel").apply { isDaemon = true; start() }
    }

    fun transcribe(file: File, length: Long, allowSilence: Boolean = false): String {
        val peer = target.peer ?: return http.transcribe(file, target.key, length, allowSilence,
            AudioTranscription.Endpoint(target.address, target.model, target.engine, target.local))
        if (file.length() != length) throw AudioTranscription.Failure(ErrorCode.TRN_568.line())
        val text = try { peer.transcribe(file, target.model, connection) { cancelled } }
        catch (e: Exception) {
            if (e is AudioTranscription.Failure) throw e
            val code = when {
                cancelled -> ErrorCode.TRN_572
                SyncRetry.localNetworkRefused(e) -> ErrorCode.TRN_634
                else -> ErrorCode.TRN_629
            }
            throw AudioTranscription.Failure(code.line())
        }
        if (!allowSilence && text.isBlank()) throw AudioTranscription.Failure(ErrorCode.TRN_576.line())
        return text
    }
}
