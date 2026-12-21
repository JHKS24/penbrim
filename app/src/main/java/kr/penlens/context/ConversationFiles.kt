package kr.penlens.context

import kr.penlens.storage.RecordingNames
import kr.penlens.sync.DeltaFormat
import java.io.File
import java.io.IOException
import java.util.Locale
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode
import kr.penlens.error.ErrorLog

internal data class TurnFile(val kind: String, val name: String, val file: String)

internal class KeepItem(val kind: String, val name: String, val bytes: ByteArray? = null, val source: File? = null)

internal object ConversationFiles {
    private val turnId = Regex("[A-Za-z0-9_-]+")
    private val validExtension = Regex("[a-z0-9]{1,16}")
    private val storedName = Regex("penlens-ai-file-([A-Za-z0-9_-]+)-[1-9][0-9]*[.]${validExtension.pattern}")
    private val limits = mapOf("picture" to (40L * 1024 * 1024), "pdf" to (30L * 1024 * 1024), "text" to (2L * 1024 * 1024))
    fun room(files: List<TurnFile>, kind: String): Boolean = if (kind == "picture")
        files.count { it.kind == "picture" } < 5 else files.count { it.kind != "picture" } < 3

    fun owner(file: String, kind: String? = null): String? {
        if (kind != null && kind !in limits) return null
        return storedName.matchEntire(file)?.groupValues?.get(1)?.takeIf { RecordingNames.attachment(file) }
    }

    fun valid(value: TurnFile): Boolean = owner(value.file, value.kind) != null

    fun display(name: String, limit: Int = 120) = name.take(limit).dropLastWhile { it.isHighSurrogate() }

    fun note(scope: String): String? = scope.takeIf { it.startsWith("note:") }?.removePrefix("note:")?.takeIf(DeltaFormat.idPattern::matches)

    fun directory(root: File, scope: String): File? = if (scope.startsWith("note:"))
        note(scope)?.let { File(root, "documents/$it-attachments") } else File(root, "ai-files")

    fun target(root: File, scope: String, value: TurnFile): File? {
        if (!valid(value)) return null
        val directory = directory(root, scope) ?: return null
        val file = File(directory, value.file)
        return file.takeIf { it.canonicalFile.parentFile == directory.canonicalFile &&
            directory.canonicalFile.toPath().startsWith(root.canonicalFile.toPath()) }
    }

    fun away(root: File, scope: String) = note(scope)?.let { File(root, "drive-only/$it.json").exists() } == true

    data class Prepared(val kind: String, val name: String, val extension: String, val staged: File) {
        fun descriptor(id: String, number: Int) = TurnFile(kind, name, "penlens-ai-file-$id-$number.$extension")
    }

    fun prepare(root: File, id: String, items: List<KeepItem>): List<Prepared> {
        if (!turnId.matches(id) || id.length > 200) return emptyList()
        val result = mutableListOf<Prepared>()
        for (item in items) {
            val limit = limits[item.kind] ?: continue
            if (!room(result.map { it.descriptor(id, 1) }, item.kind)) continue
            var staged: File? = null
            try {
                if ((item.bytes == null) == (item.source == null)) continue
                val name = display(item.name)
                val extension = (item.source?.extension ?: File(item.name).extension).lowercase(Locale.ROOT)
                    .takeIf(validExtension::matches) ?: when (item.kind) {
                        "picture" -> "jpg"
                        "pdf" -> "pdf"
                        else -> "txt"
                    }
                if (!valid(TurnFile(item.kind, name, "penlens-ai-file-$id-1.$extension"))) continue
                val size = item.bytes?.size?.toLong() ?: item.source!!.length()
                if (size !in 1..limit) continue
                staged = File.createTempFile(".ai-file-", ".part", root)
                (item.bytes?.inputStream() ?: item.source!!.inputStream()).use { input ->
                    staged.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            if (total > limit) throw CodedIOException(ErrorCode.EDT_067)
                            output.write(buffer, 0, count)
                        }
                        if (total == 0L) throw CodedIOException(ErrorCode.CHT_538)
                        output.fd.sync()
                    }
                }
                result += Prepared(item.kind, name, extension, staged)
                staged = null
            } catch (e: IOException) {
                ErrorLog.swallowed(e, "ConversationFiles.prepare")
            } catch (e: SecurityException) {
                ErrorLog.swallowed(e, "ConversationFiles.prepare")
            } finally { staged?.delete() }
        }
        return result
    }
}
