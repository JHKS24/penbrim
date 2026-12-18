package kr.penlens.artifact

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.zip.ZipInputStream
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal object ArtifactFiles {
    const val TOTAL_LIMIT = 32L * 1024 * 1024
    const val FILE_LIMIT = 16L * 1024 * 1024
    private const val MAX_ENTRIES = 512
    private val safeChar = Regex("[\\p{L}\\p{N} ._@~()+,-]+")
    private val formats = mapOf(
        "html" to "text/html", "htm" to "text/html", "css" to "text/css",
        "js" to "text/javascript", "mjs" to "text/javascript", "json" to "application/json",
        "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "webp" to "image/webp",
        "gif" to "image/gif", "svg" to "image/svg+xml", "ico" to "image/x-icon",
        "woff2" to "font/woff2", "woff" to "font/woff", "ttf" to "font/ttf",
        "avif" to "image/avif", "wasm" to "application/wasm"
    )
    fun mime(path: String): String? = formats[path.substringAfterLast('.', "").lowercase(Locale.ROOT)]
    fun isHtml(name: String) = mime(name) == "text/html"
    fun validLink(raw: String): Boolean {
        val uri = runCatching { java.net.URI(raw) }.getOrNull() ?: return false
        return raw.length <= 2500 && uri.scheme.equals("https", true) && uri.userInfo == null &&
            uri.port in listOf(-1, 443) && when (uri.host?.lowercase(Locale.ROOT)) {
                "chatgpt.com", "www.chatgpt.com" -> uri.path.orEmpty().matches(Regex("/(?:share|canvas/shared)/[A-Za-z0-9_-]+/?"))
                "claude.ai", "www.claude.ai", "claudeusercontent.com", "www.claudeusercontent.com" ->
                    uri.path.orEmpty().matches(Regex("/(?:public/artifacts|artifacts|share)/[A-Za-z0-9_-]+/?"))
                else -> false
            }
    }
    fun checkedPath(relative: String): List<String>? {
        if (relative.length !in 1..512) return null
        val pieces = relative.split('/')
        return pieces.takeIf { it.size <= 24 && it.all { s ->
            s.length in 1..100 && s != "." && s != ".." && s == s.trim() && safeChar.matches(s)
        } }
    }

    fun copy(input: InputStream, output: OutputStream, limit: Long): Long {
        val buf = ByteArray(16384)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n == 0) continue
            total += n
            if (total > limit) throw CodedIOException(ErrorCode.CHT_513)
            output.write(buf, 0, n)
        }
        return total
    }

    fun extract(input: InputStream, root: File): String {
        var total = 0L
        var count = 0
        val seen = mutableSetOf<String>()
        val pages = mutableListOf<String>()
        ZipInputStream(input.buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (++count > MAX_ENTRIES) throw CodedIOException(ErrorCode.CHT_514)
                val path = entry.name.removeSuffix("/")
                val parts = checkedPath(path) ?: throw CodedIOException(ErrorCode.CHT_515)
                if (!seen.add(path.lowercase(Locale.ROOT))) throw CodedIOException(ErrorCode.CHT_516)
                val file = File(root, path)
                if (entry.isDirectory || parts.any { it.startsWith('.') || it == "__MACOSX" || it == "node_modules" } || mime(path) == null) {
                    total += copy(zip, object : OutputStream() { override fun write(b: Int) = Unit; override fun write(b: ByteArray, off: Int, len: Int) = Unit }, minOf(FILE_LIMIT, TOTAL_LIMIT - total))
                } else {
                    file.parentFile?.mkdirs()
                    total += file.outputStream().use { copy(zip, it, minOf(FILE_LIMIT, TOTAL_LIMIT - total)) }
                    if (isHtml(path)) pages += path
                }
                zip.closeEntry()
            }
        }
        val index = pages.filter { it.substringAfterLast('/').equals("index.html", true) }
        return index.sortedWith(compareBy<String>({ it.count { c -> c == '/' } }, { it })).firstOrNull()
            ?: pages.singleOrNull() ?: throw CodedIOException(ErrorCode.CHT_517)
    }
}
