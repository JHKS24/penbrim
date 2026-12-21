package kr.penlens.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import kr.penlens.provider.ChatFile
import kr.penlens.provider.ChatLimits
import kr.penlens.provider.ChatText
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal data class ChatAttachment(val name: String, val kind: Kind, val file: File, val original: String = name) {
    enum class Kind { PICTURE, PDF, TEXT }
}

internal object ChatAttachments {
    const val PICTURE_BYTES = 40L * 1024 * 1024
    const val PDF_BYTES = 30L * 1024 * 1024
    const val TEXT_BYTES = 2L * 1024 * 1024

    private val TEXT_NAMES = Regex(".*\\.(txt|md|markdown|csv|tsv|json|tex|bib|py|kt|java|c|h|cpp|hpp|js|ts|html|xml|yaml|yml|m|r|sql|log)$", RegexOption.IGNORE_CASE)

    fun folder(context: Context) = File(context.cacheDir, "ai-attach")

    fun kind(name: String, mime: String?): ChatAttachment.Kind? = when {
        mime?.startsWith("image/") == true -> ChatAttachment.Kind.PICTURE
        mime == "application/pdf" || name.endsWith(".pdf", true) -> ChatAttachment.Kind.PDF
        mime?.startsWith("text/") == true || TEXT_NAMES.matches(name) -> ChatAttachment.Kind.TEXT
        else -> null
    }

    fun sweep(context: Context) {
        val dayAgo = System.currentTimeMillis() - 86_400_000L
        folder(context).listFiles().orEmpty().filter { it.lastModified() < dayAgo }.forEach { it.deleteRecursively() }
    }

    fun copy(context: Context, uri: Uri, name: String, mime: String?): ChatAttachment {
        val kind = kind(name, mime) ?: throw CodedIOException(ErrorCode.EDT_589, name)
        val limit = when (kind) {
            ChatAttachment.Kind.PICTURE -> PICTURE_BYTES
            ChatAttachment.Kind.PDF -> PDF_BYTES
            ChatAttachment.Kind.TEXT -> TEXT_BYTES
        }
        val dir = File(folder(context), UUID.randomUUID().toString()).apply { mkdirs() }
        val safe = name.filterNot { it == '/' || it == '\\' || it.isISOControl() }.take(120).ifBlank { "file" }
        val file = File(dir, safe)
        try {
            val input = context.contentResolver.openInputStream(uri) ?: throw CodedIOException(ErrorCode.EDT_590, name)
            input.use { source ->
                file.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = source.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > limit) throw CodedIOException(ErrorCode.CHT_002, name, limit / (1024 * 1024))
                        out.write(buffer, 0, n)
                    }
                    if (total == 0L) throw CodedIOException(ErrorCode.EDT_591, name)
                }
            }
        } catch (e: IOException) {
            dir.deleteRecursively(); throw e
        } catch (e: SecurityException) {
            dir.deleteRecursively(); throw CodedIOException(ErrorCode.EDT_592, name, cause = e)
        }
        return ChatAttachment(safe, kind, file, name.filterNot { it.isISOControl() }.ifBlank { safe })
    }

    class Prepared(val pictures: List<String>, val files: List<ChatFile>, val texts: List<ChatText>)

    fun prepare(attached: List<ChatAttachment>): Prepared {
        val pictures = attached.filter { it.kind == ChatAttachment.Kind.PICTURE }.map { picture(it) }
        val files = attached.filter { it.kind == ChatAttachment.Kind.PDF }.map {
            if (!it.file.isFile) throw CodedIOException(ErrorCode.EDT_593, it.name)
            ChatFile(it.name, it.file)
        }
        val texts = attached.filter { it.kind == ChatAttachment.Kind.TEXT }.map {
            val bytes = runCatching { it.file.readBytes() }.getOrElse { _ -> throw CodedIOException(ErrorCode.EDT_594, it.name) }
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            val text = runCatching { decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString() }
                .getOrElse { _ -> throw CodedIOException(ErrorCode.CHT_088, it.name) }
            ChatText(it.name, text.take(ChatLimits.TEXT_CHARS))
        }
        return Prepared(pictures, files, texts)
    }

    private fun picture(item: ChatAttachment): String {
        val bitmap = try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(item.file)) { decoder, info, _ ->
                val edge = maxOf(info.size.width, info.size.height)
                if (edge > ChatLimits.PICTURE_EDGE) {
                    val scale = ChatLimits.PICTURE_EDGE.toDouble() / edge
                    decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1), (info.size.height * scale).toInt().coerceAtLeast(1))
                }
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } catch (e: Exception) {
            throw CodedIOException(ErrorCode.CHT_087, item.name, cause = e)
        }
        val opaque = if (!bitmap.hasAlpha()) bitmap else Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888).also {
            android.graphics.Canvas(it).apply { drawColor(android.graphics.Color.WHITE); drawBitmap(bitmap, 0f, 0f, null) }
        }
        try {
            val bytes = ByteArrayOutputStream()
            if (!opaque.compress(Bitmap.CompressFormat.JPEG, 86, bytes)) throw CodedIOException(ErrorCode.EDT_595, item.name)
            return Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
        } finally { if (opaque !== bitmap) opaque.recycle(); bitmap.recycle() }
    }
}
