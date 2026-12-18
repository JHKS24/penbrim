package kr.penlens.artifact

import android.content.Context
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.UUID
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal data class Artifact(
    val id: String, val title: String, val type: String, val entry: String, val created: Long
)

internal class ArtifactStore(context: Context) {
    private val tmp = context.cacheDir
    private val trust = context.getSharedPreferences("artifact-script-trust-v1", Context.MODE_PRIVATE)
    private val root = File(context.filesDir, "artifacts").apply { mkdirs() }

    fun list(): List<Artifact> = root.listFiles().orEmpty().mapNotNull { find(it.name) }.sortedByDescending { it.created }

    fun find(id: String): Artifact? {
        if (!UUID_PATTERN.matches(id)) return null
        return runCatching {
            val data = JSONObject(root.resolve(id).resolve("artifact.json").readText())
            Artifact(id, data.getString("title"), data.getString("type"), data.getString("entry"), data.getLong("created"))
        }.getOrNull()
    }

    fun addLink(raw: String): Artifact {
        val url = raw.trim()
        if (!ArtifactFiles.validLink(url)) throw CodedIOException(ErrorCode.CHT_530)
        val service = if (java.net.URI(url).host.endsWith("chatgpt.com", true)) "ChatGPT" else "Claude"
        return add("$service 공유 링크", "link") { url }
    }

    private fun itemDirectory(item: Artifact) = root.resolve(item.id)

    fun file(item: Artifact): File = itemDirectory(item).resolve("content")

    fun scriptsAllowed(item: Artifact): Boolean = item.type == "web" && trust.getBoolean(item.id, false)

    fun setScriptsAllowed(item: Artifact, allowed: Boolean) {
        if (item.type != "web") return
        trust.edit().putBoolean(item.id, allowed).apply()
    }

    @Synchronized fun notes(item: Artifact): ArtifactNotes {
        val target = noteFile(itemDirectory(item))
        if (!target.baseFile.exists()) return ArtifactNotes()
        if (target.baseFile.length() > ArtifactNoteCodec.MAX_BYTES) throw CodedIOException(ErrorCode.CHT_531)
        return target.openRead().bufferedReader(Charsets.UTF_8).use { ArtifactNoteCodec.decode(it.readText()) }
    }

    @Synchronized fun saveNotes(item: Artifact, notes: ArtifactNotes) {
        writeNotes(itemDirectory(item), notes)
    }

    fun exportName(item: Artifact): String =
        item.title.map { if (it.isISOControl() || it in FORBIDDEN_FILE_CHARS) '_' else it }
            .joinToString("").trim().take(90)
            .ifBlank { "아티팩트" } + ".penlens.zip"

    fun export(item: Artifact, output: OutputStream) {
        ArtifactBundle.write(item, file(item), notes(item), output)
    }

    private fun noteFile(parent: File) = AtomicFile(parent.resolve("penlens-notes.json"))

    private fun writeNotes(parent: File, notes: ArtifactNotes) {
        val content = ArtifactNoteCodec.encode(notes).toByteArray(Charsets.UTF_8)
        if (content.size > ArtifactNoteCodec.MAX_BYTES) throw CodedIOException(ErrorCode.CHT_520)
        val file = noteFile(parent)
        val stream = file.startWrite()
        try {
            stream.write(content)
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }

    fun import(name: String, input: InputStream): Artifact {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val title = name.substringBeforeLast('.', name).take(140).ifBlank { "아티팩트" }
        val type = when (ext) {
            "html", "htm", "svg", "zip", "png", "jpg", "jpeg", "webp", "gif", "avif" -> "web"
            "md", "markdown", "txt", "jsx", "tsx", "js", "css", "json", "ts" -> "text"
            else -> throw CodedIOException(ErrorCode.CHT_532)
        }
        if (ext == "zip") {
            val zip = File.createTempFile("artifact-", ".zip", tmp)
            try {
                zip.outputStream().use { ArtifactFiles.copy(input, it, ArtifactBundle.MAX_ARCHIVE) }
                if (ArtifactBundle.isBundle(zip)) {
                    return add { dir ->
                        val bundle = ArtifactBundle.read(zip, dir)
                        if (bundle.manifest.type != "link") writeNotes(requireNotNull(dir.parentFile), bundle.notes)
                        bundle.manifest
                    }
                }
                if (zip.length() > ArtifactFiles.TOTAL_LIMIT) throw CodedIOException(ErrorCode.CHT_513)
                return add(title, type) { dir -> zip.inputStream().use { ArtifactFiles.extract(it, dir) } }
            } finally {
                zip.delete()
            }
        }
        return add(title, type) { dir ->
            val leaf = if (type == "web") "index.$ext" else "source.txt"
            File(dir, leaf).outputStream().use {
                ArtifactFiles.copy(input, it, if (type == "text") 1024L * 1024 else ArtifactFiles.FILE_LIMIT)
            }
            if (ArtifactFiles.mime(leaf)?.startsWith("image/") == true && ext != "svg") {
                File(dir, "index.html").writeText("""<meta name="viewport" content="width=device-width"><style>body{margin:0}img{display:block;max-width:100%;height:auto;margin:auto}</style><img src="$leaf">""")
                "index.html"
            } else leaf
        }
    }

    fun paste(title: String, source: String, html: Boolean): Artifact {
        val kind = if (html) "web" else "text"
        return add(title.trim().take(140).ifBlank { "붙여넣은 아티팩트" }, kind) { dir ->
            val leaf = if (html) "index.html" else "source.txt"
            File(dir, leaf).outputStream().use { ArtifactFiles.copy(source.byteInputStream(), it, 1024L * 1024) }
            leaf
        }
    }

    private fun add(title: String, type: String, setup: (File) -> String): Artifact =
        add { dir -> ArtifactBundle.Manifest(cleanTitle(title), type, setup(dir)) }

    private fun cleanTitle(raw: String): String = raw.filterNot(Char::isISOControl).trim().take(140)
        .ifBlank { "아티팩트" }

    private fun add(setup: (File) -> ArtifactBundle.Manifest): Artifact {
        val id = UUID.randomUUID().toString()
        val staged = File(root, ".pending-$id")
        val content = File(staged, "content")
        if (!content.mkdirs()) throw CodedIOException(ErrorCode.CHT_533)
        try {
            val meta = setup(content)
            val created = System.currentTimeMillis()
            File(staged, "artifact.json").writeText(JSONObject().put("title", meta.title).put("type", meta.type)
                .put("entry", meta.entry).put("created", created).toString())
            if (!staged.renameTo(File(root, id))) throw CodedIOException(ErrorCode.CHT_534)
            return Artifact(id, meta.title, meta.type, meta.entry, created)
        } finally {
            if (staged.exists()) staged.deleteRecursively()
        }
    }

    companion object {
        private val FORBIDDEN_FILE_CHARS = setOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')
        private val UUID_PATTERN = Regex("[0-9a-f-]{36}")
    }
}
