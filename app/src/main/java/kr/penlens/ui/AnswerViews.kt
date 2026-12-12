package kr.penlens.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kr.penlens.R
import org.json.JSONObject
import kotlin.math.roundToInt

internal class AnswerViews(
    private val context: Context,
    private val onQuote: (String) -> Unit = {},
    private val onResize: () -> Unit = {},
    private val light: Boolean = false,
) {
    private val main = Handler(Looper.getMainLooper())
    private val heights = HashMap<WebView, Int>()
    private val pages = LinkedHashMap<String, WebView>(16, .75f, true)
    private val colours = HashMap<WebView, String>()

    fun attach(parent: LinearLayout, key: String, answer: String,
               left: Int = 0, top: Int = 0, right: Int = 0, bottom: Int = 0) {
        val theme = theme()
        val page = pages[key]?.takeIf { colours[it] == theme } ?: create(answer, theme).also { fresh ->
            pages.put(key, fresh)?.let { old -> heights[old]?.let { heights[fresh] = it }; drop(old) }
        }
        (page.parent as? ViewGroup)?.removeView(page)
        parent.addView(page, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, heights[page] ?: dp(48)).apply {
            setMargins(dp(left), dp(top), dp(right), dp(bottom))
        })
        if (!trimming) { trimming = true; main.post { trimming = false; trim() } }
    }

    private var trimming = false

    private fun trim() {
        if (pages.size <= KEEP) return
        for ((key, page) in pages.entries.filter { it.value.parent == null }) {
            if (pages.size <= KEEP) break
            pages.remove(key)
            drop(page)
        }
    }

    fun release() {
        pages.values.toList().forEach(::drop)
        pages.clear()
    }

    private fun drop(page: WebView) {
        heights.remove(page)
        colours.remove(page)
        (page.parent as? ViewGroup)?.removeView(page)
        page.stopLoading()
        page.destroy()
    }

    private inner class Bridge(private val page: WebView) {
        @JavascriptInterface fun height(css: Int) {
            main.post {
                if (pages.values.none { it === page }) return@post
                val px = (css.coerceIn(1, 200_000) * context.resources.displayMetrics.density).roundToInt() + dp(2)
                if (heights[page] == px) return@post
                heights[page] = px
                page.layoutParams?.let { it.height = px; page.layoutParams = it }
                onResize()
            }
        }

        @JavascriptInterface fun copyCode(text: String) {
            main.post {
                val clip = ClipData.newPlainText(context.getString(R.string.answer_clip_code), text)
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
            }
        }

        @JavascriptInterface fun loadImage(id: Int, address: String) {
            kotlin.concurrent.thread(name = "answer-image") {
                val source = runCatching {
                    val url = URL(address)
                    require(url.protocol == "https" && url.userInfo == null)
                    val request = url.openConnection() as HttpsURLConnection
                    try {
                        request.connectTimeout = 12_000; request.readTimeout = 30_000
                        val bytes = request.inputStream.use { it.readNBytes(IMAGE_LIMIT + 1) }
                        require(bytes.size <= IMAGE_LIMIT)
                        val mime = request.contentType?.substringBefore(';')?.takeIf { it.matches(Regex("image/[a-zA-Z0-9.+-]+")) } ?: "image/png"
                        "data:$mime;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
                    } finally { request.disconnect() }
                }.getOrNull()
                main.post {
                    if (pages.containsValue(page)) page.evaluateJavascript("window.answerImageLoaded($id," +
                        (source?.let(JSONObject::quote) ?: "null") + ")", null)
                }
            }
        }

        @JavascriptInterface fun copyImage(png: String) {
            val clip = runCatching {
                require(png.isNotEmpty())
                val folder = File(context.cacheDir, "clipboard-previews").apply { mkdirs() }
                val dayAgo = System.currentTimeMillis() - 86_400_000L
                folder.listFiles { f -> f.name.startsWith("answer-") && f.name.endsWith(".png") && f.lastModified() < dayAgo }
                    .orEmpty().forEach { it.delete() }
                val file = File.createTempFile("answer-", ".png", folder)
                file.writeBytes(Base64.decode(png, Base64.DEFAULT))
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.note-files", file)
                ClipData.newUri(context.contentResolver, context.getString(R.string.answer_clip_image), uri)
            }.getOrNull()
            main.post {
                if (clip != null) context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                else Toast.makeText(context, R.string.answer_copy_image_error, Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface fun zoom(id: Int, source: String) {
            if (source.startsWith("data:image/")) main.post {
                enlarge(source) { page.evaluateJavascript("window.copyAnswerPicture($id)", null) }
            }
        }
    }

    private inner class AnswerPage : WebView(context) {
        override fun startActionMode(callback: ActionMode.Callback?, type: Int): ActionMode? =
            super.startActionMode(callback?.let { withQuote(this, it) }, type)
        override fun startActionMode(callback: ActionMode.Callback?): ActionMode? =
            super.startActionMode(callback?.let { withQuote(this, it) })
    }

    private fun withQuote(page: WebView, base: ActionMode.Callback): ActionMode.Callback = object : ActionMode.Callback2() {
        private fun add(menu: Menu): Boolean {
            if (menu.findItem(QUOTE) != null) return false
            menu.add(Menu.NONE, QUOTE, 0, context.getString(R.string.quote_action))
            return true
        }
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            val made = base.onCreateActionMode(mode, menu)
            if (made) add(menu)
            return made
        }
        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = base.onPrepareActionMode(mode, menu) or add(menu)
        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            if (item.itemId != QUOTE) return base.onActionItemClicked(mode, item)
            page.evaluateJavascript("window.penlensSelection ? window.penlensSelection() : String(window.getSelection())") { json ->
                val picked = runCatching { org.json.JSONArray("[$json]").getString(0) }.getOrNull().orEmpty()
                mode.finish()
                if (pages.containsValue(page)) page.evaluateJavascript("window.penlensClearSelection && window.penlensClearSelection()", null)
                if (picked.isNotBlank()) onQuote(picked)
            }
            return true
        }
        override fun onDestroyActionMode(mode: ActionMode) = base.onDestroyActionMode(mode)
        override fun onGetContentRect(mode: ActionMode, view: View, outRect: android.graphics.Rect) {
            if (base is ActionMode.Callback2) base.onGetContentRect(mode, view, outRect) else super.onGetContentRect(mode, view, outRect)
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun create(answer: String, theme: String): WebView = AnswerPage().apply {
        colours[this] = theme
        setBackgroundColor(Color.TRANSPARENT)
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        with(settings) {
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            blockNetworkLoads = true
            domStorageEnabled = false
            setSupportZoom(false)
            builtInZoomControls = false
        }
        addJavascriptInterface(Bridge(this), "PenLens")
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (request.isForMainFrame) openLink(request.url)
                return true
            }

            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                main.post {
                    pages.entries.firstOrNull { it.value === view }?.let { pages.remove(it.key) }
                    drop(view)
                    onResize()
                }
                return true
            }
        }
        loadDataWithBaseURL(BASE, page(answer, theme), "text/html", "utf-8", null)
    }

    private fun theme(): String {
        fun hex(color: Int) = String.format("#%06X", color and 0xFFFFFF)
        if (light) return "<style>:root{--ink:#1F2330;--muted:#51596A;--accent:#364D9B;--neutral:#F4F5F8;--border:#C9CDD6}" +
            "pre,.table,.katex-display{color-scheme:light}</style>"
        return "<style>:root{--ink:${hex(Palette.ink)};--muted:${hex(Palette.muted)};--accent:${hex(Palette.accent)};" +
            "--neutral:${hex(Palette.neutral)};--border:${hex(Palette.border)}}</style>"
    }

    private fun page(answer: String, theme: String): String {
        val data = JSONObject.quote(answer).replace("</", "<\\/")
            .replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        return template(context).replace("<!--THEME-->", theme)
            .replace("<!--DATA-->", "<script>window.ANSWER=$data;</script>")
    }

    private fun openLink(uri: Uri) {
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "http" && scheme != "mailto") return
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (_: Exception) {
            Toast.makeText(context, R.string.answer_link_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun enlarge(source: String, copy: () -> Unit) =
        enlargePicture(context, source, context.getString(R.string.answer_picture_title), context.getString(R.string.answer_copy_image), copy)

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()

    companion object {
        private const val BASE = "file:///android_asset/answer/"
        private const val KEEP = 24
        private const val QUOTE = 0x5155
        private const val IMAGE_LIMIT = 16 * 1024 * 1024
        @Volatile private var cached: String? = null
        private fun template(context: Context): String = cached ?: context.assets.open("answer/answer.html")
            .bufferedReader().use { it.readText() }.also { cached = it }

    }
}

internal fun enlargePicture(context: Context, source: String, title: String, action: String, act: () -> Unit) {
    val main = Handler(Looper.getMainLooper())
    val data = android.text.TextUtils.htmlEncode(source)
    val alt = android.text.TextUtils.htmlEncode(context.getString(R.string.answer_picture_alt))
    val html = "<!doctype html><html><head><meta name=\"viewport\" content=\"width=device-width, initial-scale=1, maximum-scale=8\">" +
        "<style>html,body{margin:0;background:#fff}img{width:100%;height:auto;display:block}</style></head>" +
        "<body><img alt=\"$alt\" src=\"$data\"></body></html>"
    val view = WebView(context).apply {
        setBackgroundColor(Color.WHITE)
        with(settings) {
            javaScriptEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            blockNetworkLoads = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
        }
        loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
    }
    val frame = FrameLayout(context).apply {
        addView(view, ViewGroup.LayoutParams.MATCH_PARENT, (context.resources.displayMetrics.heightPixels * .6f).roundToInt())
    }
    PenDialog.Builder(context).setTitle(title).setWidth(PenDialog.ROOMY).setView(frame)
        .setPositiveButton(action) { _, _ -> act() }
        .setNegativeButton(context.getString(R.string.c_close), null).create().apply {
            val dialog = this
            var gone = false
            view.webViewClient = object : WebViewClient() {
                override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                    gone = true
                    frame.removeView(view); view.destroy()
                    main.post { if (dialog.isShowing) dialog.dismiss() }
                    return true
                }
            }
            setOnDismissListener { if (!gone) view.destroy() }
            show()
        }
}
