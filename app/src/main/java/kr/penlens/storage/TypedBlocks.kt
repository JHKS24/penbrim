package kr.penlens.storage

import android.content.Context
import kr.penlens.domain.ListKind
import kr.penlens.domain.Paragraph
import kr.penlens.domain.Region
import kr.penlens.domain.RichText
import kr.penlens.domain.StyleRun
import kr.penlens.domain.TextAlign
import kr.penlens.domain.TextRole
import kr.penlens.domain.TextStyle
import kr.penlens.domain.TypedBlock
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID

internal class TypedBlocks internal constructor(private val documents: File) {
    constructor(context: Context) : this(File(context.applicationContext.filesDir, "documents"))

    private data class Row(val page: Int, val id: String, val file: File)

    @Throws(IOException::class)
    fun page(bookId: String, page: Int): List<TypedBlock> = synchronized(LOCK) {
        requirePage(page)
        rows(bookId, page).map(::read).sortedWith(order)
    }

    @Throws(IOException::class)
    fun all(bookId: String): List<TypedBlock> = synchronized(LOCK) {
        rows(bookId, null).map(::read).sortedWith(order)
    }

    fun stage(folder: File, block: TypedBlock) {
        File(folder, filename(block.page, block.id)).writeText(encode(block).toString())
    }

    @Throws(IOException::class)
    fun append(bookId: String, page: Int, bounds: Region, text: String, rich: RichText = RichText.PLAIN,
               role: TextRole = TextRole.BOX): TypedBlock = synchronized(LOCK) {
        requirePage(page)
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        if (!TypedBlock.validText(normalized))
            throw IOException("텍스트는 유효한 글자 ${TypedBlock.MAX_TEXT_POINTS}자까지 저장할 수 있어요.")
        if (!TypedBlock.validBounds(bounds)) throw IOException("텍스트가 들어갈 페이지 범위를 확인해 주세요.")
        val existing = rows(bookId, null)
        if (existing.size >= MAX_NOTE_ROWS) throw IOException("이 노트에는 더 많은 텍스트 블록을 넣을 수 없어요.")
        val samePage = existing.filter { it.page == page }
        if (samePage.size >= MAX_PAGE_ROWS) throw IOException("이 쪽에는 더 많은 텍스트 블록을 넣을 수 없어요.")
        samePage.forEach { read(it) }

        val dir = directory(bookId, create = true)
        val staging = File(documents, ".page-text-staging")
        ensureDirectory(staging)
        val block = TypedBlock(UUID.randomUUID().toString(), page, bounds, normalized, System.currentTimeMillis(),
            rich.normalized(normalized.length), role)
        if (!block.isValid()) throw IOException("텍스트 블록 정보를 저장하지 못했어요.")
        val target = File(dir, filename(block.page, block.id))
        val body = encode(block).toString().toByteArray(Charsets.UTF_8)
        if (body.size > MAX_ROW_BYTES) throw IOException("텍스트 블록이 너무 커요.")
        val temp = File.createTempFile("text-", ".tmp", staging)
        try {
            temp.outputStream().use {
                it.write(body)
                it.fd.sync()
            }
            if (Files.exists(target.toPath(), NOFOLLOW_LINKS)) throw IOException("이미 같은 텍스트 블록이 있어요.")
            NotebookChanges.willPublish(target)
            Files.move(temp.toPath(), target.toPath(), ATOMIC_MOVE)
            DocumentTextRevisions.typed(bookId, page)
            NotebookChanges.changed(documents.parentFile!!, bookId, "attach/${target.name}")
            block
        } finally {
            temp.delete()
        }
    }

    fun edit(bookId: String, before: TypedBlock, bounds: Region, text: String, rich: RichText = before.rich): TypedBlock = synchronized(LOCK) {
        requirePage(before.page)
        val row = rows(bookId,before.page).firstOrNull { it.id == before.id }
            ?: throw IOException("원래 글상자를 찾지 못했어요.")
        if (read(row) != before) throw IOException("글상자가 변경됐어요. 다시 열어 주세요.")
        val normalized = text.replace("\r\n","\n").replace('\r','\n')
        val updated = before.copy(bounds=bounds, text=normalized, rich=rich.normalized(normalized.length))
        if (!updated.isValid()) throw IOException("글상자의 내용이나 위치를 확인해 주세요.")
        val bytes = encode(updated).toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_ROW_BYTES) throw IOException("텍스트 블록이 너무 커요.")
        val staging = File(documents, ".page-text-staging")
        ensureDirectory(staging)
        if(updated != before) { StoredPageOrder.atomic(row.file,bytes,staging); DocumentTextRevisions.typed(bookId, before.page); NotebookChanges.changed(documents.parentFile!!, bookId, "attach/${row.file.name}") }
        updated
    }

    @Throws(IOException::class)
    fun move(bookId: String, before: TypedBlock, page: Int, bounds: Region): TypedBlock = synchronized(LOCK) {
        requirePage(before.page); requirePage(page)
        if (page == before.page) return edit(bookId, before, bounds, before.text, before.rich)
        val row = rows(bookId, before.page).firstOrNull { it.id == before.id }
            ?: throw IOException("원래 글상자를 찾지 못했어요.")
        if (read(row) != before) throw IOException("글상자가 변경됐어요. 다시 열어 주세요.")
        if (rows(bookId, page).size >= MAX_PAGE_ROWS) throw IOException("그 쪽에는 더 많은 텍스트 블록을 넣을 수 없어요.")
        val moved = before.copy(page = page, bounds = bounds)
        if (!moved.isValid()) throw IOException("글상자의 위치를 확인해 주세요.")
        val bytes = encode(moved).toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_ROW_BYTES) throw IOException("텍스트 블록이 너무 커요.")
        val target = File(directory(bookId, create = true), filename(page, before.id))
        val staging = File(documents, ".page-text-staging")
        ensureDirectory(staging)
        val temp = File.createTempFile("text-", ".tmp", staging)
        try {
            temp.outputStream().use { it.write(bytes); it.fd.sync() }
            if (Files.exists(target.toPath(), NOFOLLOW_LINKS)) throw IOException("이미 같은 텍스트 블록이 있어요.")
            NotebookChanges.willPublish(target)
            Files.move(temp.toPath(), target.toPath(), ATOMIC_MOVE)
        } finally { temp.delete() }
        NotebookChanges.willPublish(row.file)
        row.file.delete()
        DocumentTextRevisions.typed(bookId, before.page); DocumentTextRevisions.typed(bookId, page)
        NotebookChanges.changed(documents.parentFile!!, bookId, "attach/${target.name}", "attach/${row.file.name}")
        moved
    }

    fun remove(bookId: String, before: TypedBlock) = synchronized(LOCK) {
        requirePage(before.page)
        val row = rows(bookId,before.page).firstOrNull { it.id == before.id }
            ?: throw IOException("원래 글상자를 찾지 못했어요.")
        if (read(row) != before) throw IOException("글상자가 변경됐어요. 다시 열어 주세요.")
        NotebookChanges.willPublish(row.file)
        if (!row.file.delete()) throw IOException("글상자를 지우지 못했어요.")
        DocumentTextRevisions.typed(bookId, before.page); NotebookChanges.changed(documents.parentFile!!, bookId, "attach/${row.file.name}")
    }

    private fun rows(id: String, page: Int?): List<Row> {
        val dir = directory(id, create = false)
        if (!Files.exists(dir.toPath(), NOFOLLOW_LINKS)) return emptyList()
        val found = mutableListOf<Row>()
        val counts = mutableMapOf<Int, Int>()
        val glob = if (page == null) "$PREFIX*.json" else "$PREFIX$page-*.json"
        Files.newDirectoryStream(dir.toPath(), glob).use { entries ->
            for (item in entries) {
                val matched = RESERVED.matchEntire(item.fileName.toString()) ?: continue
                val index = matched.groupValues[1].toInt()
                if (page != null && index != page) continue
                val count = (counts[index] ?: 0) + 1
                if (count > MAX_PAGE_ROWS || found.size >= MAX_NOTE_ROWS)
                    throw IOException("텍스트 블록이 허용된 개수를 넘었어요.")
                counts[index] = count
                found.add(Row(index, matched.groupValues[2], item.toFile()))
            }
        }
        return found
    }

    private fun directory(id: String, create: Boolean): File {
        if (!BOOK_ID.matches(id)) throw IOException("노트 주소를 확인하지 못했어요.")
        val dir = File(documents, "$id-attachments")
        if (create) {
            ensureDirectory(documents)
            ensureDirectory(dir)
        } else if (Files.exists(dir.toPath(), NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(documents.toPath()) || !Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS))
                throw IOException("텍스트 블록 폴더를 확인하지 못했어요.")
        }
        return dir
    }

    private fun ensureDirectory(dir: File) {
        if (!Files.exists(dir.toPath(), NOFOLLOW_LINKS) && !dir.mkdirs() && !dir.isDirectory)
            throw IOException("텍스트 블록 폴더를 만들지 못했어요.")
        if (!Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS))
            throw IOException("텍스트 블록 폴더를 확인하지 못했어요.")
    }

    private fun requirePage(page: Int) {
        if (page !in 0..TypedBlock.MAX_PAGE) throw IOException("텍스트 블록의 쪽 번호가 올바르지 않아요.")
    }

    private fun read(row: Row): TypedBlock {
        val path = row.file.toPath()
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || row.file.length() !in 1L..MAX_ROW_BYTES.toLong())
            throw corruption(row)
        try {
            val bytes = row.file.inputStream().use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (out.size() + count > MAX_ROW_BYTES) throw corruption(row)
                    out.write(buffer, 0, count)
                }
                out.toByteArray()
            }
            val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            val json = JSONObject(text)
            val box = json.getJSONArray("bounds")
            val version = strictLong(json.opt("version"))
            val keys = json.keys().asSequence().toSet()
            if (box.length() != 4 || keys != (if (version == 2L) ROW_KEYS_V2 else ROW_KEYS) ||
                json.opt("kind") != KIND || (version != 1L && version != 2L) ||
                json.opt("id") != row.id || strictLong(json.opt("page")) != row.page.toLong())
                throw corruption(row)
            fun coordinate(index: Int): Float {
                val value = (box.opt(index) as? Number)?.toDouble() ?: throw corruption(row)
                if (value !in 0.0..1.0) throw corruption(row)
                return value.toFloat()
            }
            val block = TypedBlock(row.id, row.page,
                Region(coordinate(0), coordinate(1), coordinate(2), coordinate(3)),
                json.opt("text") as? String ?: throw corruption(row),
                strictLong(json.opt("createdAt")) ?: throw corruption(row),
                if (version == 2L) richOf(json.opt("rich") as? JSONObject ?: throw corruption(row)) ?: throw corruption(row)
                else RichText.PLAIN,
                if (version == 2L) when (json.opt("role")) { "body" -> TextRole.BODY; "box" -> TextRole.BOX; else -> throw corruption(row) }
                else TextRole.BOX)
            if (!block.isValid()) throw corruption(row)
            return block
        } catch (_: JSONException) {
            throw corruption(row)
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw corruption(row)
        }
    }

    private fun strictLong(any: Any?): Long? = (any as? Number)?.let {
        it.toLong().takeIf { v -> v.toDouble() == it.toDouble() }
    }

    private fun corruption(row: Row) = IOException("${row.page + 1}쪽에 읽을 수 없는 텍스트 블록이 있어요.")

    private fun encode(block: TypedBlock): JSONObject {
        val plain = block.rich.isPlain && block.role == TextRole.BOX
        val json = JSONObject().put("kind", KIND).put("version", if (plain) 1 else 2)
            .put("id", block.id).put("page", block.page).put("createdAt", block.createdAt)
            .put("bounds", JSONArray().put(block.bounds.left.toDouble()).put(block.bounds.top.toDouble())
                .put(block.bounds.right.toDouble()).put(block.bounds.bottom.toDouble()))
            .put("text", block.text)
        if (plain) return json
        val runs = JSONArray()
        block.rich.runs.forEach { r ->
            val st = r.style
            val flags = (if (st.bold) 1 else 0) or (if (st.italic) 2 else 0) or (if (st.underline) 4 else 0) or (if (st.strike) 8 else 0)
            runs.put(JSONArray().put(r.start).put(r.end).put(flags)
                .put(st.color?.let { it.toLong() and 0xFFFFFFFFL } ?: JSONObject.NULL)
                .put(st.background?.let { it.toLong() and 0xFFFFFFFFL } ?: JSONObject.NULL)
                .put(st.size.toDouble()))
        }
        val paras = JSONArray()
        block.rich.paragraphs.forEach { p ->
            paras.put(JSONArray().put(p.align.ordinal).put(p.list.ordinal).put(if (p.checked) 1 else 0).put(p.indent))
        }
        return json.put("rich", JSONObject().put("runs", runs).put("paras", paras))
            .put("role", if (block.role == TextRole.BODY) "body" else "box")
    }

    private fun richOf(json: JSONObject): RichText? {
        if (json.keys().asSequence().toSet() != setOf("runs", "paras")) return null
        val runs = json.optJSONArray("runs") ?: return null
        val paras = json.optJSONArray("paras") ?: return null
        if (runs.length() > MAX_RUNS || paras.length() > TypedBlock.MAX_TEXT_POINTS + 1) return null
        fun int(a: JSONArray, i: Int): Long? = strictLong(a.opt(i))
        fun color(a: JSONArray, i: Int): Int? = if (a.isNull(i)) null else int(a, i)?.takeIf { it in 0L..0xFFFFFFFFL }?.toInt()
        val outRuns = ArrayList<StyleRun>()
        for (i in 0 until runs.length()) {
            val a = runs.optJSONArray(i) ?: return null
            if (a.length() != 6) return null
            val start = int(a, 0)?.toInt() ?: return null
            val end = int(a, 1)?.toInt() ?: return null
            val flags = int(a, 2)?.toInt()?.takeIf { it in 0..15 } ?: return null
            if (!a.isNull(3) && color(a, 3) == null) return null
            if (!a.isNull(4) && color(a, 4) == null) return null
            val size = (a.opt(5) as? Number)?.toFloat() ?: return null
            outRuns += StyleRun(start, end, TextStyle(flags and 1 != 0, flags and 2 != 0, flags and 4 != 0, flags and 8 != 0,
                color(a, 3), color(a, 4), size))
        }
        val outParas = ArrayList<Paragraph>()
        for (i in 0 until paras.length()) {
            val a = paras.optJSONArray(i) ?: return null
            if (a.length() != 4) return null
            val align = int(a, 0)?.toInt()?.let { TextAlign.entries.getOrNull(it) } ?: return null
            val list = int(a, 1)?.toInt()?.let { ListKind.entries.getOrNull(it) } ?: return null
            val checked = int(a, 2)?.takeIf { it == 0L || it == 1L } ?: return null
            val indent = int(a, 3)?.toInt()?.takeIf { it in 0..Paragraph.MAX_INDENT } ?: return null
            outParas += Paragraph(align, list, checked == 1L, indent)
        }
        return RichText(outRuns, outParas)
    }

    companion object {
        const val MAX_PAGE_ROWS = 64
        const val MAX_NOTE_ROWS = 1_500
        internal const val MAX_ROW_BYTES = 4 * 1024 * 1024
        private const val PREFIX = "penlens-page-text-v1-"
        private const val KIND = "penlens-page-text"
        private val LOCK = DocumentTextRevisions.lock
        private val BOOK_ID = Regex("[A-Za-z0-9_-]{1,80}")
        private val RESERVED = Regex("${PREFIX}(0|[1-9][0-9]{0,2}|[1-4][0-9]{3})-(${TypedBlock.ID_PATTERN})[.]json")
        private val ROW_KEYS = setOf("kind", "version", "id", "page", "createdAt", "bounds", "text")
        private val ROW_KEYS_V2 = ROW_KEYS + setOf("rich", "role")
        private const val MAX_RUNS = TypedBlock.MAX_TEXT_POINTS
        private val order = compareBy<TypedBlock> { it.page }.thenBy { it.bounds.top }.thenBy { it.bounds.left }
            .thenBy { it.createdAt }.thenBy { it.id }

        fun isReservedFilename(name: String): Boolean = RESERVED.matches(name)
        private fun filename(page: Int, id: String) = "$PREFIX$page-$id.json"
    }
}
