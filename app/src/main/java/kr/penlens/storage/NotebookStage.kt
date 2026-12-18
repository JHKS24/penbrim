package kr.penlens.storage

import kr.penlens.domain.Notebook
import kr.penlens.domain.Stroke
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal class NotebookStage(val book: Notebook, val directory: File,
    private val pending: Map<Int, List<Stroke>>, private val legacy: Map<Int, String>,
    val revisions: Map<String, String> = emptyMap(), val capturedPaths: Set<String> = emptySet()) : Closeable {
    val pdf get() = directory.resolve("source.pdf")
    val attachments get() = directory.resolve("attach")
    val recordings get() = directory.resolve("audio")
    fun ink(page: Int): List<Stroke> = pending[page] ?: directory.resolve("ink/$page.pli").takeIf { it.isFile }
        ?.let(InkCodec::decode) ?: legacy[page]?.let(InkCodec::decodeJson) ?: emptyList()
    override fun close() { directory.deleteRecursively() }

    class Copies : Closeable {
        private val open = mutableListOf<Pair<java.io.InputStream, File>>()
        fun link(from: File, to: File) {
            if (!Files.isRegularFile(from.toPath(), NOFOLLOW_LINKS)) throw CodedIOException(ErrorCode.EDT_545)
            to.parentFile!!.mkdirs()
            try { Files.createLink(to.toPath(), from.toPath()) }
            catch (_: UnsupportedOperationException) { open += from.inputStream() to to }
            catch (_: java.nio.file.FileSystemException) { open += from.inputStream() to to }
        }
        fun finish() { try { open.forEach { (input, file) -> file.outputStream().use { input.copyTo(it) } } } finally { close() } }
        override fun close() { open.forEach { runCatching { it.first.close() } }; open.clear() }
    }

    companion object {
        fun link(from: File, to: File) {
            if (!Files.isRegularFile(from.toPath(), NOFOLLOW_LINKS)) throw CodedIOException(ErrorCode.EDT_545)
            to.parentFile!!.mkdirs()
            try { Files.createLink(to.toPath(), from.toPath()) }
            catch (_: UnsupportedOperationException) { from.copyTo(to) }
            catch (_: java.nio.file.FileSystemException) { from.copyTo(to) }
        }
    }
}
