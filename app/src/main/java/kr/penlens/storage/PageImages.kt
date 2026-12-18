package kr.penlens.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import kr.penlens.domain.PageImage
import kr.penlens.domain.Region
import org.json.JSONArray
import org.json.JSONObject
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal class PageImages internal constructor(private val documents: File) {
    constructor(context: Context) : this(File(context.applicationContext.filesDir, "documents"))

    fun page(bookId: String, page: Int): List<PageImage> = synchronized(LOCK) {
        rows(bookId).filter { it.page == page }.sortedBy { it.createdAt }
    }

    fun all(bookId: String): List<PageImage> = synchronized(LOCK) { rows(bookId).sortedWith(compareBy({ it.page }, { it.createdAt })) }

    fun file(bookId: String, image: PageImage): File = File(dir(bookId), "$PREFIX${image.page}-${image.id}.${image.ext}")

    fun stage(folder: File, image: PageImage, writeBytes: (java.io.OutputStream) -> Unit) {
        File(folder, "$PREFIX${image.page}-${image.id}.${image.ext}").outputStream().use(writeBytes)
        write(folder, image)
    }

    @Throws(IOException::class)
    fun add(bookId: String, page: Int, bounds: Region, picture: Bitmap): PageImage {
        val (ext, data) = encode(picture)
        return synchronized(LOCK) { store(bookId, page, bounds, ext, data) }
    }

    private fun store(bookId: String, page: Int, bounds: Region, ext: String, data: ByteArray): PageImage {
        if (page !in 0 until 5000) throw CodedIOException(ErrorCode.EDT_029)
        val existing = rows(bookId)
        if (existing.count { it.page == page } >= MAX_PAGE_IMAGES) throw CodedIOException(ErrorCode.EDT_038)
        val image = PageImage(UUID.randomUUID().toString(), page, clamp(bounds), System.currentTimeMillis(), ext)
        val folder = dir(bookId).apply { mkdirs() }
        val bytes = File(folder, "$PREFIX$page-${image.id}.$ext")
        val temp = File.createTempFile("image-", ".tmp", folder)
        try {
            temp.outputStream().use { out ->
                out.write(data)
                out.fd.sync()
            }
            NotebookChanges.willPublish(bytes)
            Files.move(temp.toPath(), bytes.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { temp.delete() }
        write(folder, image)
        return image
    }

    @Throws(IOException::class)
    fun stageCopies(bookId: String, from: Int, to: Int, into: File): List<String> = synchronized(LOCK) {
        if (to !in 0 until 5000) throw CodedIOException(ErrorCode.EDT_029)
        rows(bookId).filter { it.page == from }.sortedBy { it.createdAt }.flatMap { image ->
            val copy = image.copy(id = UUID.randomUUID().toString(), page = to)
            into.mkdirs()
            val bytes = File(into, "$PREFIX$to-${copy.id}.${copy.ext}")
            file(bookId, image).inputStream().use { input ->
                bytes.outputStream().use { out -> input.copyTo(out); out.fd.sync() }
            }
            write(into, copy)
            listOf(bytes.name, "$PREFIX$to-${copy.id}.json")
        }
    }

    @Throws(IOException::class)
    fun update(bookId: String, image: PageImage) = synchronized(LOCK) {
        val folder = dir(bookId)
        if (!file(bookId, image).isFile) throw CodedIOException(ErrorCode.EDT_548)
        write(folder, image.copy(bounds = clamp(image.bounds)))
    }

    @Throws(IOException::class)
    fun move(bookId: String, image: PageImage, page: Int, bounds: Region): PageImage = synchronized(LOCK) {
        if (page !in 0 until 5000) throw CodedIOException(ErrorCode.EDT_029)
        if (page == image.page) return image.copy(bounds = clamp(bounds)).also { update(bookId, it) }
        val from = file(bookId, image)
        if (!from.isFile) throw CodedIOException(ErrorCode.EDT_548)
        if (rows(bookId).count { it.page == page } >= MAX_PAGE_IMAGES) throw CodedIOException(ErrorCode.EDT_041)
        val moved = image.copy(page = page, bounds = clamp(bounds))
        val folder = dir(bookId)
        val target = file(bookId, moved)
        val temp = File.createTempFile("image-move-", ".tmp", folder)
        try {
            Files.copy(from.toPath(), temp.toPath(), REPLACE_EXISTING)
            NotebookChanges.willPublish(target)
            Files.move(temp.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { temp.delete() }
        write(folder, moved)
        remove(bookId, image)
        moved
    }

    fun remove(bookId: String, image: PageImage) = synchronized(LOCK) {
        val folder = dir(bookId)
        NotebookChanges.willChange(documents.parentFile!!, bookId, "attach/$PREFIX${image.page}-${image.id}.json", "attach/$PREFIX${image.page}-${image.id}.${image.ext}")
        File(folder, "$PREFIX${image.page}-${image.id}.json").delete()
        File(folder, "$PREFIX${image.page}-${image.id}.${image.ext}").delete()
        NotebookChanges.changed(documents.parentFile!!, bookId, "attach/$PREFIX${image.page}-${image.id}.json", "attach/$PREFIX${image.page}-${image.id}.${image.ext}")
    }

    @Throws(IOException::class)
    fun restore(bookId: String, image: PageImage, bytes: ByteArray) = synchronized(LOCK) {
        val folder = dir(bookId).apply { mkdirs() }
        val target = File(folder, "$PREFIX${image.page}-${image.id}.${image.ext}")
        val temp = File.createTempFile("image-restore-", ".tmp", documents)
        try {
            temp.writeBytes(bytes)
            NotebookChanges.willPublish(target)
            Files.move(temp.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { temp.delete() }
        write(folder, image)
    }

    fun decode(bookId: String, image: PageImage, maxWidth: Int): Bitmap? {
        val f = file(bookId, image)
        if (!f.isFile) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxWidth.coerceAtLeast(64)) sample *= 2
        return BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    private fun write(folder: File, image: PageImage) {
        val row = JSONObject().put("kind", KIND).put("version", 1).put("id", image.id).put("page", image.page)
            .put("createdAt", image.createdAt).put("ext", image.ext)
            .put("bounds", JSONArray().put(image.bounds.left.toDouble()).put(image.bounds.top.toDouble())
                .put(image.bounds.right.toDouble()).put(image.bounds.bottom.toDouble()))
        val target = File(folder, "$PREFIX${image.page}-${image.id}.json")
        val temp = File.createTempFile("image-row-", ".tmp", folder)
        try {
            temp.outputStream().use { it.write(row.toString().toByteArray(Charsets.UTF_8)); it.fd.sync() }
            NotebookChanges.willPublish(target)
            Files.move(temp.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { temp.delete() }
        if (folder.parentFile == documents && folder.name.endsWith("-attachments"))
            NotebookChanges.changed(documents.parentFile!!, folder.name.removeSuffix("-attachments"), "attach/$PREFIX${image.page}-${image.id}.json")
    }

    private fun rows(bookId: String): List<PageImage> {
        val folder = dir(bookId)
        if (!Files.isDirectory(folder.toPath(), NOFOLLOW_LINKS)) return emptyList()
        return folder.listFiles().orEmpty().filter { ROW.matches(it.name) && it.length() in 1..4096 }.mapNotNull { f ->
            runCatching {
                val o = JSONObject(f.readText())
                if (o.optString("kind") != KIND || o.optInt("version") != 1) return@runCatching null
                val b = o.getJSONArray("bounds")
                val ext = o.optString("ext", "jpg").takeIf { it == "jpg" || it == "png" } ?: return@runCatching null
                val image = PageImage(o.getString("id"), o.getInt("page"),
                    Region(b.getDouble(0).toFloat(), b.getDouble(1).toFloat(), b.getDouble(2).toFloat(), b.getDouble(3).toFloat()),
                    o.optLong("createdAt"), ext)
                image.takeIf { f.name == "$PREFIX${it.page}-${it.id}.json" && file(bookId, it).isFile }
            }.getOrNull()
        }
    }

    private fun dir(bookId: String): File {
        if (!BOOK_ID.matches(bookId)) throw CodedIOException(ErrorCode.CHT_017)
        return File(documents, "$bookId-attachments")
    }

    companion object {
        internal fun clamp(r: Region): Region {
            val w = (r.right - r.left).coerceIn(.02f, 4f); val h = (r.bottom - r.top).coerceIn(.02f, 4f)
            val left = r.left.coerceIn(-w + .02f, .98f); val top = r.top.coerceIn(-h + .02f, .98f)
            return Region(left, top, left + w, top + h)
        }

        private const val PREFIX = "penlens-page-image-v1-"
        private const val KIND = "penlens-page-image"
        internal const val MAX_PAGE_IMAGES = 40
        private val LOCK = NotebookChanges.lock
        private val BOOK_ID = Regex("[A-Za-z0-9_-]{1,80}")
        private val ROW = Regex("${PREFIX}(0|[1-9][0-9]{0,3})-[0-9a-f-]{36}[.]json")
        private val ANY = Regex("${PREFIX}(0|[1-9][0-9]{0,3})-[0-9a-f-]{36}[.](json|jpg|png)")
        fun isReservedFilename(name: String) = ANY.matches(name)

        internal fun encode(picture: Bitmap): Pair<String, ByteArray> {
            fun bytes(format: Bitmap.CompressFormat, quality: Int) = java.io.ByteArrayOutputStream().also {
                if (!picture.compress(format, quality, it)) throw CodedIOException(ErrorCode.EDT_058)
            }.toByteArray()
            if (!picture.hasAlpha()) return "jpg" to bytes(Bitmap.CompressFormat.JPEG, 90)
            if (seeThrough(picture)) return "png" to bytes(Bitmap.CompressFormat.PNG, 100)
            runCatching { picture.setHasAlpha(false) }
            val jpg = bytes(Bitmap.CompressFormat.JPEG, 90)
            val png = bytes(Bitmap.CompressFormat.PNG, 100)
            return if (png.size <= jpg.size) "png" to png else "jpg" to jpg
        }

        internal fun seeThrough(picture: Bitmap): Boolean {
            if (!picture.hasAlpha()) return false
            return runCatching {
                val row = IntArray(picture.width)
                (0 until picture.height).any { y ->
                    picture.getPixels(row, 0, picture.width, 0, y, picture.width, 1)
                    row.any { (it ushr 24) != 0xFF }
                }
            }.getOrDefault(true)
        }
    }
}
