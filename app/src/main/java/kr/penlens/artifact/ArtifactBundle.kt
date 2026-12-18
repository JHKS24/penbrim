package kr.penlens.artifact

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal object ArtifactBundle {
    private const val META = "penlens-artifact.json"
    private const val INK = "penlens-notes.json"
    private const val PREFIX = "content/"
    private const val META_CAP = 16L * 1024
    private const val MAX_ENTRIES = 514
    private const val TYPE_WEB = "web"
    private const val TYPE_TEXT = "text"
    private const val TYPE_LINK = "link"
    const val MAX_ARCHIVE = ArtifactFiles.TOTAL_LIMIT + ArtifactNoteCodec.MAX_BYTES + 1024L * 1024

    data class Manifest(val title: String, val type: String, val entry: String)
    data class Contents(val manifest: Manifest, val notes: ArtifactNotes)

    fun isBundle(file: File): Boolean = ZipFile(file).use { it.getEntry(META) != null }

    fun write(item: Artifact, source: File, notes: ArtifactNotes, output: OutputStream) {
        val manifest = Manifest(item.title, item.type, item.entry)
        validateManifest(manifest)
        val active = source.canonicalFile
        if (manifest.type != TYPE_LINK && (!active.isDirectory || !File(active, item.entry).isFile))
            throw CodedIOException(ErrorCode.CHT_501)
        ZipOutputStream(output).use { zip ->
            fun bytes(path: String, raw: String, cap: Long) {
                zip.putNextEntry(ZipEntry(path))
                raw.byteInputStream().use { ArtifactFiles.copy(it, zip, cap) }
                zip.closeEntry()
            }
            bytes(META, JSONObject().put("penlensArtifact", 1).put("title", item.title)
                .put("type", item.type).put("entry", item.entry).toString(), META_CAP)
            bytes(INK, ArtifactNoteCodec.encode(notes), ArtifactNoteCodec.MAX_BYTES)
            if (manifest.type == TYPE_LINK) return
            var size = 0L
            var count = 2
            for (file in active.walkTopDown().filter(File::isFile)) {
                if (++count > MAX_ENTRIES) throw CodedIOException(ErrorCode.CHT_502)
                val relative = file.relativeTo(active).invariantSeparatorsPath
                if (file.canonicalFile != file.absoluteFile || !allowed(manifest, relative))
                    throw CodedIOException(ErrorCode.CHT_503)
                zip.putNextEntry(ZipEntry(PREFIX + relative))
                size += file.inputStream().use {
                    ArtifactFiles.copy(it, zip, minOf(ArtifactFiles.FILE_LIMIT, ArtifactFiles.TOTAL_LIMIT - size))
                }
                zip.closeEntry()
            }
        }
    }

    fun read(file: File, destination: File): Contents {
        try {
            ZipFile(file).use { zip ->
                val meta = zip.getEntry(META) ?: throw CodedIOException(ErrorCode.CHT_504)
                val json = JSONObject(text(zip, meta, META_CAP))
                if (json.getInt("penlensArtifact") != 1) throw CodedIOException(ErrorCode.CHT_505)
                val manifest = Manifest(json.getString("title"), json.getString("type"), json.getString("entry"))
                validateManifest(manifest)
                val notes = zip.getEntry(INK)?.let { ArtifactNoteCodec.decode(text(zip, it, ArtifactNoteCodec.MAX_BYTES)) }
                    ?: ArtifactNotes()
                val seen = mutableSetOf<String>()
                var total = 0L
                val entries = zip.entries()
                var count = 0
                while (entries.hasMoreElements()) {
                    val item = entries.nextElement()
                    val path = item.name
                    if (++count > MAX_ENTRIES || item.isDirectory || !seen.add(path.lowercase(Locale.ROOT)))
                        throw CodedIOException(ErrorCode.CHT_506)
                    if (path == META || path == INK) continue
                    if (!path.startsWith(PREFIX) || !allowed(manifest, path.removePrefix(PREFIX)))
                        throw CodedIOException(ErrorCode.CHT_507)
                    val target = destination.resolve(path.removePrefix(PREFIX))
                    val parent = target.parentFile ?: throw CodedIOException(ErrorCode.CHT_508)
                    if (!parent.isDirectory && !parent.mkdirs())
                        throw CodedIOException(ErrorCode.CHT_509)
                    zip.getInputStream(item).use { input -> target.outputStream().use {
                        val limit = if (manifest.type == TYPE_TEXT) 1024L * 1024 else ArtifactFiles.FILE_LIMIT
                        total += ArtifactFiles.copy(input, it, minOf(limit, ArtifactFiles.TOTAL_LIMIT - total))
                    } }
                }
                if (manifest.type != TYPE_LINK && !destination.resolve(manifest.entry).isFile)
                    throw CodedIOException(ErrorCode.CHT_510)
                return Contents(manifest, if (manifest.type == TYPE_LINK) ArtifactNotes() else notes)
            }
        } catch (_: org.json.JSONException) {
            throw CodedIOException(ErrorCode.CHT_511)
        }
    }

    private fun text(zip: ZipFile, item: ZipEntry, cap: Long): String =
        java.io.ByteArrayOutputStream().also { out -> zip.getInputStream(item).use { ArtifactFiles.copy(it, out, cap) } }
            .toString(Charsets.UTF_8.name())

    private fun validateManifest(meta: Manifest) {
        if (meta.title.length !in 1..140 || meta.title.any(Char::isISOControl) ||
            when (meta.type) {
                TYPE_LINK -> !ArtifactFiles.validLink(meta.entry)
                TYPE_TEXT -> meta.entry != "source.txt"
                TYPE_WEB -> !safeContentPath(meta.entry) || ArtifactFiles.mime(meta.entry) !in setOf("text/html", "image/svg+xml")
                else -> true
            }) throw CodedIOException(ErrorCode.CHT_512)
    }

    private fun safeContentPath(relative: String) = ArtifactFiles.checkedPath(relative)
        ?.none { it.startsWith('.') || it == "__MACOSX" || it == "node_modules" } == true

    private fun allowed(manifest: Manifest, path: String): Boolean =
        when (manifest.type) {
            TYPE_WEB -> safeContentPath(path) && ArtifactFiles.mime(path) != null
            TYPE_TEXT -> path == "source.txt"
            else -> false
        }
}
