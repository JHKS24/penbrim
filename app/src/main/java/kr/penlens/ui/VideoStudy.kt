package kr.penlens.ui

import android.annotation.SuppressLint
import android.net.Uri
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kr.penlens.R
import org.json.JSONObject

internal data class YouTubeClip(val id: String, val offset: Int) {
    val url get() = "https://www.youtube.com/watch?v=$id&t=${offset}s"

    companion object {
        fun parse(raw: String): YouTubeClip? {
            val u = runCatching { Uri.parse(raw.trim()) }.getOrNull() ?: return null
            if (u.scheme != "https" || u.userInfo != null || u.port !in listOf(-1,443)) return null
            val host=u.host?.lowercase()
            if (host !in setOf("youtu.be","www.youtube.com","youtube.com","m.youtube.com","www.youtube-nocookie.com")) return null
            val id=when {
                host=="youtu.be" && u.pathSegments.size==1 -> u.lastPathSegment
                u.path=="/watch" -> u.getQueryParameter("v")
                u.pathSegments.size==2 && u.pathSegments[0] in setOf("embed","shorts","live") -> u.pathSegments[1]
                else -> null
            } ?: return null
            if(!id.matches(Regex("[A-Za-z0-9_-]{11}"))) return null
            val rawTime=(u.getQueryParameter("start") ?: u.getQueryParameter("t")).orEmpty().take(20)
            val seconds=rawTime.removeSuffix("s").toLongOrNull() ?: run {
                val m=Regex("(?:(\\d+)h)?(?:(\\d+)m)?(?:(\\d+)s)?").matchEntire(rawTime)
                if(m==null) 0 else (m.groupValues[1].toLongOrNull() ?: 0)*3600L +
                    (m.groupValues[2].toLongOrNull() ?: 0)*60L + (m.groupValues[3].toLongOrNull() ?: 0)
            }
            return YouTubeClip(id,seconds.coerceIn(0,86400).toInt())
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
internal fun createYouTubePlayer(context: android.content.Context, clip: YouTubeClip): WebView {
    val base="https://${context.packageName}/"
    val origin=base.removeSuffix("/")
    val page="""<!doctype html><html><head>
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <meta name="referrer" content="strict-origin-when-cross-origin">
        <style>html,body,#clip{width:100%;height:100%;background:#111;color:#fff;margin:0;border:0;}#clip{display:block}</style>
        </head><body><div id="clip">${context.getString(R.string.video_player_loading)}</div>
        <script>
        let player;let playerError=0;
        function onYouTubeIframeAPIReady() {
          player=new YT.Player('clip',{width:'100%',height:'100%',videoId:${JSONObject.quote(clip.id)},
              playerVars:{hl:${JSONObject.quote(context.resources.configuration.locales[0].language)},playsinline:1,autoplay:0,controls:1,fs:0,start:${clip.offset},origin:${JSONObject.quote(origin)}},
              events:{onError:function(e){playerError=e.data}}});
        }
        function penlensTime(){try{return Math.floor(player.getCurrentTime())}catch(e){return -1}}
        </script><script src="https://www.youtube.com/iframe_api"></script></body></html>"""
    return WebView(context).apply {
        settings.javaScriptEnabled=true
        settings.allowFileAccess=false
        settings.allowContentAccess=false
        settings.mediaPlaybackRequiresUserGesture=true
        settings.mixedContentMode=android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.setSupportMultipleWindows(false)
        webViewClient=object:WebViewClient() {
            override fun shouldOverrideUrlLoading(view:WebView, req:WebResourceRequest):Boolean =
                req.isForMainFrame && req.url.host != context.packageName
            override fun onRenderProcessGone(view:WebView, detail:android.webkit.RenderProcessGoneDetail):Boolean {
                (view.parent as? android.view.ViewGroup)?.removeView(view)
                view.destroy()
                return true
            }
        }
        webChromeClient=object:WebChromeClient() {
            override fun onPermissionRequest(request:android.webkit.PermissionRequest) { request.deny() }
        }
        loadDataWithBaseURL(base,page,"text/html","UTF-8",base)
    }
}
