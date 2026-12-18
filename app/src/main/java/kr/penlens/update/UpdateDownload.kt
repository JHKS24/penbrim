package kr.penlens.update

import kr.penlens.update.GitHubRelease.toHex
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal object UpdateDownload {
    const val MAX_APK = 128L * 1024 * 1024

    fun copy(input: InputStream, file: File, update: GitHubRelease.Update) = cleanOnFailure(file) {
        requireSize(update)
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        file.outputStream().buffered().use { output ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                if (Thread.currentThread().isInterrupted) throw CodedIOException(ErrorCode.UPD_511)
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > update.size) throw invalid()
                digest.update(buffer, 0, count)
                output.write(buffer, 0, count)
            }
        }
        if (total != update.size || digest.digest().toHex() != update.sha256) throw invalid()
    }

    private fun requireSize(update: GitHubRelease.Update) {
        if (update.size !in 1..MAX_APK) throw invalid()
    }

    private inline fun <T> cleanOnFailure(file: File, action: () -> T): T = try { action() } catch (error: Exception) {
        file.delete()
        throw error
    }

    private fun invalid() = CodedIOException(ErrorCode.UPD_018)
}
