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
        val kind = kind(name, mime) ?: throw IOException("$name: 사진, PDF, 텍스트 파일만 붙일 수 있어요.")
        val limit = when (kind) {
            ChatAttachment.Kind.PICTURE -> PICTURE_BYTES
            ChatAttachment.Kind.PDF -> PDF_BYTES
            ChatAttachment.Kind.TEXT -> TEXT_BYTES
        }
        val dir = File(folder(context), UUID.randomUUID().toString()).apply { mkdirs() }
        val safe = name.filterNot { it == '/' || it == '\\' || it.isISOControl() }.take(120).ifBlank { "file" }
        val file = File(dir, safe)
        try {
            val input = context.contentResolver.openInputStream(uri) ?: throw IOException("$name: 파일을 열지 못했어요.")
            input.use { source ->
                file.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = source.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > limit) throw IOException("$name: ${limit / (1024 * 1024)}MB보다 커서 붙일 수 없어요.")
                        out.write(buffer, 0, n)
                    }
                    if (total == 0L) throw IOException("$name: 빈 파일이에요.")
                }
            }
        } catch (e: IOException) {
            dir.deleteRecursively(); throw e
        } catch (e: SecurityException) {
            dir.deleteRecursively(); throw IOException("$name: 파일을 열 권한이 없어요.", e)
        }
        return ChatAttachment(safe, kind, file, name.filterNot { it.isISOControl() }.ifBlank { safe })
    }

    class Prepared(val pictures: List<String>, val files: List<ChatFile>, val texts: List<ChatText>)

    fun prepare(attached: List<ChatAttachment>): Prepared {
        val pictures = attached.filter { it.kind == ChatAttachment.Kind.PICTURE }.map { picture(it) }
        val files = attached.filter { it.kind == ChatAttachment.Kind.PDF }.map {
            if (!it.file.isFile) throw IOException("${it.name}: 붙인 파일이 기기에서 지워졌어요. 다시 붙여 주세요.")
            ChatFile(it.name, it.file)
        }
        val texts = attached.filter { it.kind == ChatAttachment.Kind.TEXT }.map {
            val bytes = runCatching { it.file.readBytes() }.getOrElse { _ -> throw IOException("${it.name}: 붙인 파일을 읽지 못했어요. 다시 붙여 주세요.") }
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            val text = runCatching { decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString() }
                .getOrElse { _ -> throw IOException("${it.name}: UTF-8 텍스트가 아니라서 보낼 수 없어요.") }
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
            throw IOException("${item.name}: 사진을 읽지 못했어요.", e)
        }
        val opaque = if (!bitmap.hasAlpha()) bitmap else Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888).also {
            android.graphics.Canvas(it).apply { drawColor(android.graphics.Color.WHITE); drawBitmap(bitmap, 0f, 0f, null) }
        }
        try {
            val bytes = ByteArrayOutputStream()
            if (!opaque.compress(Bitmap.CompressFormat.JPEG, 86, bytes)) throw IOException("${item.name}: 사진을 준비하지 못했어요.")
            return Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
        } finally { if (opaque !== bitmap) opaque.recycle(); bitmap.recycle() }
    }
}
