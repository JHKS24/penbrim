package kr.penlens.artifact

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import java.io.File

internal object ArtifactPreview {
    private const val CSP = "default-src 'none'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; font-src 'self' data:; media-src 'self' data: blob:; connect-src 'self'; worker-src 'none'; child-src 'none'; frame-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none'"
    private fun missing() = WebResourceResponse("text/plain", "UTF-8", 404, "Not found",
        mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(ByteArray(0)))

    @SuppressLint("SetJavaScriptEnabled")
    fun make(context: Context, item: Artifact, directory: File, runCode: Boolean,
             onScaleChanged: (WebView) -> Unit = {}, onPageReady: (WebView) -> Unit = {}): WebView {
        val host = "note-${item.id}.penlens.invalid"
        val launch = Uri.Builder().scheme("https").authority(host)
        item.entry.split('/').forEach { launch.appendPath(it) }
        val base = directory.canonicalFile
        return WebView(context).apply {
            settings.javaScriptEnabled = runCode
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.blockNetworkLoads = true
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            settings.setSupportZoom(true)
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.domStorageEnabled = runCode
            settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.setGeolocationEnabled(false)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
            setDownloadListener { _, _, _, _, _ -> }
            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) { request.deny() }
            }
            webViewClient = object : WebViewClient() {
                override fun onScaleChanged(view: WebView, oldScale: Float, newScale: Float) = onScaleChanged(view)

                override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                    (view.parent as? android.view.ViewGroup)?.removeView(view)
                    view.destroy()
                    return true
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    if (Uri.parse(url.orEmpty()).host == host) onPageReady(view)
                }

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val next = request.url
                    val current = Uri.parse(view.url.orEmpty())
                    val localAnchor = next.scheme == "https" && next.host == host && next.port == -1 &&
                        next.userInfo == null && next.path == current.path &&
                        next.query == current.query && next.fragment != null
                    return !localAnchor
                }

                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                    val url = request.url
                    if (request.method != "GET" || url.scheme != "https" || url.host != host ||
                        url.port != -1 || url.userInfo != null) return missing()
                    val pieces = ArtifactFiles.checkedPath(url.path.orEmpty().removePrefix("/")) ?: return missing()
                    val file = File(base, pieces.joinToString("/")).canonicalFile
                    if (!file.path.startsWith(base.path + File.separator) || !file.isFile) return missing()
                    val mime = ArtifactFiles.mime(file.name) ?: return missing()
                    return try {
                        WebResourceResponse(mime, if (mime.startsWith("text/") || mime == "application/json" || mime == "image/svg+xml") "UTF-8" else null,
                            200, "OK", mapOf("Content-Security-Policy" to CSP, "X-Content-Type-Options" to "nosniff",
                                "Cache-Control" to "no-store", "Referrer-Policy" to "no-referrer"), file.inputStream())
                    } catch (_: java.io.IOException) { missing() }
                }
            }
            loadUrl(launch.build().toString())
        }
    }
}
