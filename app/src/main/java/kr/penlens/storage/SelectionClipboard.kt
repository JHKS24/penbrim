package kr.penlens.storage

import android.content.ClipData
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.PersistableBundle
import android.text.Html
import android.text.style.ImageSpan
import androidx.core.content.FileProvider
import kr.penlens.domain.*
import kr.penlens.render.PagePainter
import kr.penlens.render.TypedBlockPainter
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.util.UUID
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal data class ClipboardSelection(val aspect: Float, val bounds: Region, val ink: List<Stroke>,
    val boxes: List<TypedBlock>, val pictures: List<Picture>) {
    data class Picture(val bounds: Region, val ext: String, val file: File)

    fun placed(aspectTo: Float, at: Point?): ClipboardSelection {
        val ky = aspectTo / aspect
        val w = bounds.right - bounds.left
        val h = (bounds.bottom - bounds.top) * ky
        val scale = minOf(1f, 1f / w, 1f / h)
        val left = ((at?.x?.minus(w * scale / 2)) ?: (bounds.left + .02f)).coerceIn(0f, (1f - w * scale).coerceAtLeast(0f))
        val top = ((at?.y?.minus(h * scale / 2)) ?: (bounds.top * ky + .02f)).coerceIn(0f, (1f - h * scale).coerceAtLeast(0f))
        fun x(v: Float) = (left + (v - bounds.left) * scale).coerceIn(0f, 1f)
        fun y(v: Float) = (top + (v - bounds.top) * scale * ky).coerceIn(0f, 1f)
        fun region(r: Region) = Region(x(r.left), y(r.top), x(r.right), y(r.bottom))
        fun placedBox(box: TypedBlock): TypedBlock {
            if (scale == 1f) return box.copy(bounds = region(box.bounds))
            val runs = mutableListOf<StyleRun>()
            fun resize(start: Int, end: Int, style: TextStyle) {
                if (end > start) runs += StyleRun(start, end, style.copy(size = (style.size * scale).coerceIn(TextStyle.MIN_SIZE, TextStyle.MAX_SIZE)))
            }
            var end = 0
            for (run in box.rich.runs) {
                resize(end, run.start, TextStyle.PLAIN)
                resize(run.start, run.end, run.style)
                end = run.end
            }
            resize(end, box.text.length, TextStyle.PLAIN)
            return box.copy(bounds = region(box.bounds), rich = box.rich.copy(runs = runs))
        }
        return ClipboardSelection(aspectTo, region(bounds),
            ink.map { s -> s.copy(width = s.width * scale, points = s.points.map { p -> p.copy(x = x(p.x), y = y(p.y)) }) },
            boxes.map(::placedBox), pictures.map { it.copy(bounds = region(it.bounds)) })
    }
}

internal class SelectionClipboard(private val context: Context) {
    private val resolver = context.contentResolver
    private val root = File(context.noBackupFilesDir, "clipboard-selections")
    private val previews = File(context.cacheDir, "clipboard-previews")
    private val tokenKey = "${context.packageName}.selection"

    fun copy(selection: ClipboardSelection): ClipData {
        val token = UUID.randomUUID().toString()
        val dir = File(root, token)
        if (!dir.mkdirs()) throw CodedIOException(ErrorCode.EDT_565)
        var complete = false
        val preview = File(previews, "$token.png")
        try {
            val textStore = TypedBlocks(dir)
            selection.boxes.forEach { textStore.append(token, 0, it.bounds, it.text, it.rich, it.role) }
            val photos = JSONArray()
            selection.pictures.forEachIndexed { i, picture ->
                picture.file.copyTo(File(dir, "$i.${picture.ext}"))
                photos.put(JSONArray().put(picture.ext).put(rect(picture.bounds)))
            }
            File(dir, "ink").writeBytes(InkCodec.encode(selection.ink))
            File(dir, "layout").writeText(JSONArray().put(selection.aspect.toDouble()).put(rect(selection.bounds)).put(photos).toString())
            val text = selection.boxes.joinToString("\n\n") { it.text }
            val clip = if (selection.ink.isEmpty() && selection.pictures.isEmpty()) {
                ClipData.newPlainText("PenLens", text)
            } else {
                previews.mkdirs()
                val bitmaps = mutableListOf<Pair<Region, Bitmap>>()
                try {
                    selection.pictures.forEach { pic -> bitmaps += pic.bounds to decode(ImageDecoder.createSource(pic.file)) }
                    val b = selection.bounds
                    val width = minOf(2000f, 2000f / (b.right - b.left), 2000f * selection.aspect / (b.bottom - b.top)).toInt().coerceAtLeast(1)
                    val bitmap = PagePainter.image(PagePainter.Page(selection.aspect, null, text = selection.boxes,
                        ink = selection.ink, images = bitmaps, background = Color.TRANSPARENT), b, width)
                    try {
                        preview.outputStream().use { if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) throw CodedIOException(ErrorCode.EDT_566) }
                    } finally { bitmap.recycle() }
                } finally { bitmaps.forEach { it.second.recycle() } }
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.note-files", preview)
                val html = "<img src=\"${android.text.TextUtils.htmlEncode(uri.toString())}\" />"
                val types = if (text.isEmpty()) arrayOf("image/png", "text/html") else arrayOf("image/png", "text/html", "text/plain")
                ClipData("PenLens", types, ClipData.Item(text, html, null, uri))
            }
            clip.description.extras = PersistableBundle().apply { putString(tokenKey, token) }
            complete = true
            return clip
        } finally {
            if (!complete) { dir.deleteRecursively(); preview.delete() }
        }
    }

    fun published(clip: ClipData): File? {
        val token = clip.description.extras?.getString(tokenKey) ?: return null
        val prefs = context.getSharedPreferences("selection-clipboard", Context.MODE_PRIVATE)
        val previous = prefs.getString("last", null)
        prefs.edit().putString("last", token).apply()
        return previous?.takeIf { it != token }?.let { File(root, it) }
    }

    fun discardUnpublished(clip: ClipData) {
        clip.description.extras?.getString(tokenKey)?.let { token ->
            File(root, token).deleteRecursively()
            File(previews, "$token.png").delete()
        }
    }

    private fun rect(r: Region) = JSONArray().put(r.left.toDouble()).put(r.top.toDouble()).put(r.right.toDouble()).put(r.bottom.toDouble())
    private fun region(a: JSONArray) = Region(a.getDouble(0).toFloat(), a.getDouble(1).toFloat(), a.getDouble(2).toFloat(), a.getDouble(3).toFloat())

    fun read(clip: ClipData, aspect: Float, scratch: File): ClipboardSelection {
        val token = clip.description.extras?.getString(tokenKey)
        if (token != null && token.matches(Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))) {
            val dir = File(root, token)
            val layout = File(dir, "layout")
            if (layout.isFile) {
                val meta = JSONArray(layout.readText())
                val photos = meta.getJSONArray(2)
                return ClipboardSelection(meta.getDouble(0).toFloat(), region(meta.getJSONArray(1)), InkCodec.decode(File(dir, "ink")),
                    TypedBlocks(dir).page(token, 0), List(photos.length()) { i ->
                        val row = photos.getJSONArray(i)
                        val ext = row.getString(0)
                        ClipboardSelection.Picture(region(row.getJSONArray(1)), ext, File(dir, "$i.$ext"))
                    })
            }
        }
        val boxes = mutableListOf<TypedBlock>()
        val pictures = mutableListOf<ClipboardSelection.Picture>()
        var bottom = 0f
        var width = 0f
        fun putText(source: CharSequence) {
            val value = source.toString().replace("\r\n", "\n").replace('\r', '\n')
            if (value.isBlank()) return
            val w = .6f
            var start = 0
            var remaining = value.codePointCount(0, value.length)
            while (remaining > 0) {
                val count = minOf(remaining, TypedBlock.MAX_TEXT_POINTS)
                val end = value.offsetByCodePoints(start, count)
                val text = value.substring(start, end)
                if (text.isNotBlank()) {
                    if (!TypedBlock.validText(text)) throw CodedIOException(ErrorCode.EDT_567)
                    val h = (TypedBlockPainter.height(text, RichText.PLAIN, 1000f * w) / 1000f * aspect).coerceAtLeast(.05f)
                    boxes += TypedBlock(UUID.randomUUID().toString(), 0, Region(0f, bottom, w, bottom + h), text, System.currentTimeMillis())
                    bottom += h + .015f; width = maxOf(width, w)
                }
                start = end; remaining -= count
            }
        }
        fun putImage(uri: Uri) {
            if (uri.scheme != "content")
                throw CodedIOException(ErrorCode.EDT_568)
            val bitmap = decode(ImageDecoder.createSource(resolver, uri))
            try {
                val w = minOf(.5f, .5f * bitmap.width / (bitmap.height * aspect))
                val h = w * bitmap.height / bitmap.width * aspect
                val file = File(scratch, "${pictures.size}.png")
                file.outputStream().use { if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) throw CodedIOException(ErrorCode.EDT_058) }
                pictures += ClipboardSelection.Picture(Region(0f, bottom, w, bottom + h), "png", file)
                bottom += h + .015f; width = maxOf(width, w)
            } finally { bitmap.recycle() }
        }
        for (i in 0 until clip.itemCount) {
            val item = clip.getItemAt(i)
            val uri = item.uri
            if (uri?.scheme == "content") {
                try {
                    putImage(uri)
                    continue
                } catch (e: ImageDecoder.DecodeException) {
                    if (item.htmlText.isNullOrEmpty() && item.text.isNullOrBlank()) throw e
                }
            }
            if (item.htmlText != null) {
                val html = Html.fromHtml(item.htmlText, Html.FROM_HTML_MODE_COMPACT)
                var from = 0
                for (span in html.getSpans(0, html.length, ImageSpan::class.java).sortedBy { html.getSpanStart(it) }) {
                    putText(html.subSequence(from, html.getSpanStart(span)))
                    val image = span.source?.let(Uri::parse)
                    putImage(image ?: throw CodedIOException(ErrorCode.EDT_569))
                    from = html.getSpanEnd(span)
                }
                putText(html.subSequence(from, html.length))
            } else if (item.text != null) putText(item.text)
        }
        if (pictures.isEmpty() && boxes.isEmpty()) throw CodedIOException(ErrorCode.EDT_570)
        return ClipboardSelection(aspect, Region(0f, 0f, width, bottom - .015f), emptyList(), boxes, pictures)
    }

    private fun decode(source: ImageDecoder.Source): Bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val k = minOf(1f, 2400f / maxOf(info.size.width, info.size.height))
        if (k < 1f) decoder.setTargetSize((info.size.width * k).toInt().coerceAtLeast(1), (info.size.height * k).toInt().coerceAtLeast(1))
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
}
