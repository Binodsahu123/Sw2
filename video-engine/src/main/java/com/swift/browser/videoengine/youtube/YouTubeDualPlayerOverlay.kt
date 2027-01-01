package com.swift.browser.videoengine.youtube

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.swift.browser.adblockrustengine.webview.AdBlockWebViewHook
import com.swift.browser.audioengine.WebMediaPlaybackController
import com.swift.browser.videoengine.pip.PictureInPictureManager
import org.json.JSONObject
import java.util.UUID

/**
 * Youto-style Dual-Player Overlay:
 * 1. Primary: Embedded YouTube IFrame Player (`https://www.youtube.com/embed/...`) with
 *    `PlayerSettingsBridge` (`player-settings.js`, `player-overlays.js`, `YoutoFrameSettings`)
 * 2. Automatic Fallback: `PlaybackWebView` (`https://m.youtube.com/watch?v=...`) when embed is disabled/errors
 * 3. Watch Page below player: Comments, Description, Related Videos (`YoutoRelatedLink`), and Playlist Queue
 */
@Composable
fun YouTubeDualPlayerOverlay(
    watchUrl: String,
    isMinimized: Boolean,
    onMinimizedChange: (Boolean) -> Unit,
    onOpenNewVideo: (String) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val videoId = remember(watchUrl) { YouTubeLinks.videoId(watchUrl).orEmpty() }
    val normalizedWatchUrl = remember(watchUrl) { YouTubeLinks.watchAddress(watchUrl).ifBlank { watchUrl } }

    var watchFallback by remember(videoId) { mutableStateOf(false) }
    var isPlaying by remember { mutableStateOf(true) }
    var isBuffering by remember { mutableStateOf(true) }
    var currentSecond by remember { mutableFloatStateOf(0f) }
    var durationSeconds by remember { mutableFloatStateOf(0f) }
    var videoTitle by remember(videoId) { mutableStateOf("YouTube Video") }
    var repeatEnabled by remember { mutableStateOf(false) }
    var captionsEnabled by remember { mutableStateOf(false) }
    var playbackSpeed by remember { mutableFloatStateOf(1f) }
    var currentQuality by remember { mutableStateOf("auto") }
    var availableQualities by remember { mutableStateOf(listOf("auto", "hd1080", "hd720", "large", "medium", "small")) }

    var showQualityMenu by remember { mutableStateOf(false) }
    var showSpeedMenu by remember { mutableStateOf(false) }
    var embedWebViewRef by remember { mutableStateOf<WebView?>(null) }
    var watchWebViewRef by remember { mutableStateOf<WebView?>(null) }
    var settingsSequence by remember { mutableIntStateOf(0) }
    val pipManager = remember(context) { PictureInPictureManager(context) }

    val embedTabId = remember { "yt_embed_${UUID.randomUUID().toString().take(8)}" }
    val watchTabId = remember { "yt_watch_${UUID.randomUUID().toString().take(8)}" }

    fun sendEmbedCommand(js: String) {
        embedWebViewRef?.evaluateJavascript(js, null)
    }

    fun sendSettingsBridgeCommand(op: String, value: String? = null) {
        val wv = embedWebViewRef ?: return
        val seq = ++settingsSequence
        val payload = buildSettingsPayload(requestId = seq, videoId = videoId, op = op, value = value).toString()
        wv.evaluateJavascript("ytPostToEmbed(${JSONObject.quote(payload)});", null)
    }

    fun syncWatchPlayerBlocking(wv: WebView?, blocked: Boolean) {
        val target = wv ?: return
        val muteClause = if (blocked) {
            "document.querySelectorAll('video').forEach(function(v){try{v.muted=true;if(!v.paused)v.pause();}catch(_){}});"
        } else {
            "document.querySelectorAll('video').forEach(function(v){try{v.muted=false;}catch(_){}});"
        }
        target.evaluateJavascript("window.__youtoWatchBlocked = $blocked; $muteClause", null)
    }

    fun triggerNextVideo() {
        val wv = watchWebViewRef ?: return
        val nextJs = YouTubeWebViewFactory.readAsset(context, "next-video.js")
        if (nextJs.isNotBlank()) {
            val script = buildNextVideoScript(nextJs, normalizedWatchUrl, videoId)
            wv.evaluateJavascript(script) { raw ->
                val cleaned = raw?.trim()?.trim('"')?.replace("\\/", "/")
                if (!cleaned.isNullOrBlank() && cleaned != "null" && YouTubeLinks.videoId(cleaned) != null) {
                    onOpenNewVideo(cleaned)
                }
            }
        }
    }

    LaunchedEffect(watchFallback, videoId) {
        if (watchFallback) {
            sendEmbedCommand("ytPause();")
        }
        syncWatchPlayerBlocking(watchWebViewRef, !watchFallback)
    }

    DisposableEffect(Unit) {
        onDispose {
            WebMediaPlaybackController.unregisterWebView(embedTabId)
            WebMediaPlaybackController.unregisterWebView(watchTabId)
            embedWebViewRef?.stopLoading()
            embedWebViewRef?.destroy()
            watchWebViewRef?.stopLoading()
            watchWebViewRef?.destroy()
        }
    }

    if (isMinimized) {
        // Mini-Player Bar above Bottom Nav
        Surface(
            color = Color(0xFF1E293B),
            tonalElevation = 8.dp,
            modifier = modifier
                .fillMaxWidth()
                .height(60.dp)
                .clickable { onMinimizedChange(false) }
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFFEF4444).copy(alpha = 0.2f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, tint = Color(0xFFEF4444))
                }
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = videoTitle,
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (watchFallback) "Watch Mode" else "Embedded Player",
                        color = Color(0xFF94A3B8),
                        fontSize = 11.sp,
                        maxLines = 1
                    )
                }
                IconButton(onClick = {
                    if (watchFallback) {
                        watchWebViewRef?.evaluateJavascript(
                            "var v=document.querySelector('video');if(v){if(v.paused)v.play();else v.pause();}",
                            null
                        )
                        isPlaying = !isPlaying
                    } else {
                        if (isPlaying) sendEmbedCommand("ytPause();") else sendEmbedCommand("ytPlay();")
                    }
                }) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = "Play/Pause",
                        tint = Color.White
                    )
                }
                IconButton(onClick = onClose) {
                    Icon(Icons.Default.Close, contentDescription = "Close", tint = Color(0xFF94A3B8))
                }
            }
        }
        return
    }

    // Expanded Dual-Player Overlay
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xFF0F172A))
    ) {
        // Top Player Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF0B1120))
                .padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { onMinimizedChange(true) }) {
                Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Minimize", tint = Color.White)
            }
            Text(
                text = videoTitle,
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            // Switch between Embed & Watch Fallback manually
            TextButton(onClick = {
                watchFallback = !watchFallback
                if (watchFallback) sendEmbedCommand("ytPause();") else sendEmbedCommand("ytPlay();")
                syncWatchPlayerBlocking(watchWebViewRef, !watchFallback)
            }) {
                Text(
                    text = if (watchFallback) "Embed" else "Watch",
                    color = Color(0xFF38BDF8),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            if (activity != null) {
                IconButton(onClick = { pipManager.enterPictureInPicture(activity, isPlaying) }) {
                    Icon(Icons.Default.PictureInPictureAlt, contentDescription = "PiP", tint = Color.White, modifier = Modifier.size(20.dp))
                }
            }
            IconButton(onClick = onClose) {
                Icon(Icons.Default.Close, contentDescription = "Close", tint = Color.White)
            }
        }

        // Primary Video Surface (16:9) — Hidden when watchFallback is active
        if (!watchFallback && videoId.isNotBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .background(Color.Black)
            ) {
                AndroidView(
                    factory = { ctx ->
                        YouTubeWebViewFactory.YouTubeSpaceWebView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            YouTubeWebViewFactory.applyCommonSettings(this)
                            AdBlockWebViewHook.setupWebView(ctx, this, embedTabId)
                            WebMediaPlaybackController.registerWebView(embedTabId, this)

                            installPlayerSettingsBridge(ctx, this) { json ->
                                json.optString("title").takeIf { it.isNotBlank() }?.let { videoTitle = it }
                                json.optString("actual").takeIf { it.isNotBlank() }?.let { currentQuality = it }
                                val qArr = json.optJSONArray("qualities")
                                if (qArr != null && qArr.length() > 0) {
                                    availableQualities = List(qArr.length()) { i -> qArr.optString(i) }.filter { it.isNotBlank() }
                                }
                                if (json.has("captionsEnabled")) {
                                    captionsEnabled = json.optBoolean("captionsEnabled", false)
                                }
                            }

                            addJavascriptInterface(
                                object {
                                    @JavascriptInterface
                                    fun onReady() {
                                        post {
                                            isBuffering = false
                                            sendSettingsBridgeCommand("read")
                                        }
                                    }

                                    @JavascriptInterface
                                    fun onStateChange(state: Int) {
                                        post {
                                            // YT states: -1 unstarted, 0 ended, 1 playing, 2 paused, 3 buffering, 5 cued
                                            isBuffering = (state == 3)
                                            isPlaying = (state == 1)
                                            if (state == 1) sendSettingsBridgeCommand("read")
                                            if (state == 0) {
                                                if (repeatEnabled) {
                                                    sendEmbedCommand("ytSeekTo(0); ytPlay();")
                                                } else {
                                                    triggerNextVideo()
                                                }
                                            }
                                        }
                                    }

                                    @JavascriptInterface
                                    fun onCurrentSecond(sec: Float) {
                                        post { currentSecond = sec }
                                    }

                                    @JavascriptInterface
                                    fun onVideoDuration(dur: Float) {
                                        post { if (dur > 0f) durationSeconds = dur }
                                    }

                                    @JavascriptInterface
                                    fun onError(code: Int) {
                                        post {
                                            // Error 101 / 150 = owner disabled embed playback -> automatic Watch Fallback!
                                            watchFallback = true
                                            isBuffering = false
                                        }
                                    }
                                },
                                "SwiftEmbedPlayer"
                            )

                            webChromeClient = WebChromeClient()
                            webViewClient = object : WebViewClient() {
                                override fun shouldInterceptRequest(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): WebResourceResponse? {
                                    return AdBlockWebViewHook.interceptRequest(
                                        context = ctx,
                                        request = request,
                                        currentDocUrl = "https://www.youtube.com/embed/$videoId",
                                        tabId = embedTabId,
                                        onAdBlocked = {}
                                    ) ?: super.shouldInterceptRequest(view, request)
                                }
                            }

                            AdBlockWebViewHook.updateTabUrl(embedTabId, "https://www.youtube.com/embed/$videoId")
                            embedWebViewRef = this
                            loadDataWithBaseURL(
                                "https://www.youtube.com",
                                buildIframePlayerHtml(videoId),
                                "text/html",
                                "utf-8",
                                null
                            )
                        }
                    },
                    update = { wv ->
                        wv.evaluateJavascript("if(window.__currentYtId !== ${JSONObject.quote(videoId)}){ ytLoadVideo(${JSONObject.quote(videoId)}); }", null)
                    },
                    modifier = Modifier.fillMaxSize()
                )

                if (isBuffering) {
                    CircularProgressIndicator(
                        color = Color(0xFFEF4444),
                        modifier = Modifier.align(Alignment.Center)
                    )
                }
            }

            // Custom Android Reference Controls Bar
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF131C31))
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            ) {
                if (durationSeconds > 0f) {
                    Slider(
                        value = currentSecond.coerceIn(0f, durationSeconds),
                        onValueChange = { newSec ->
                            currentSecond = newSec
                            sendEmbedCommand("ytSeekTo($newSec);")
                        },
                        valueRange = 0f..durationSeconds,
                        colors = SliderDefaults.colors(
                            thumbColor = Color(0xFFEF4444),
                            activeTrackColor = Color(0xFFEF4444)
                        ),
                        modifier = Modifier.height(24.dp)
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = { sendEmbedCommand("ytSeekBy(-10);") }) {
                        Icon(Icons.Default.Replay10, contentDescription = "-10s", tint = Color.White)
                    }
                    IconButton(
                        onClick = { if (isPlaying) sendEmbedCommand("ytPause();") else sendEmbedCommand("ytPlay();") },
                        modifier = Modifier
                            .size(38.dp)
                            .background(Color(0xFFEF4444), CircleShape)
                    ) {
                        Icon(
                            imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = "Play/Pause",
                            tint = Color.White
                        )
                    }
                    IconButton(onClick = { sendEmbedCommand("ytSeekBy(10);") }) {
                        Icon(Icons.Default.Forward10, contentDescription = "+10s", tint = Color.White)
                    }
                    IconButton(onClick = { triggerNextVideo() }) {
                        Icon(Icons.Default.SkipNext, contentDescription = "Next", tint = Color.White)
                    }
                    IconButton(onClick = {
                        captionsEnabled = !captionsEnabled
                        sendSettingsBridgeCommand("captions", if (captionsEnabled) "on" else "off")
                    }) {
                        Icon(
                            Icons.Default.ClosedCaption,
                            contentDescription = "Captions",
                            tint = if (captionsEnabled) Color(0xFF38BDF8) else Color(0xFF94A3B8)
                        )
                    }
                    Box {
                        TextButton(onClick = { showQualityMenu = true }) {
                            Text(currentQuality.uppercase(), color = Color.White, fontSize = 11.sp)
                        }
                        DropdownMenu(expanded = showQualityMenu, onDismissRequest = { showQualityMenu = false }) {
                            availableQualities.forEach { q ->
                                DropdownMenuItem(
                                    text = { Text(q) },
                                    onClick = {
                                        currentQuality = q
                                        sendSettingsBridgeCommand("quality", q)
                                        showQualityMenu = false
                                    }
                                )
                            }
                        }
                    }
                    Box {
                        TextButton(onClick = { showSpeedMenu = true }) {
                            Text("${playbackSpeed}x", color = Color.White, fontSize = 11.sp)
                        }
                        DropdownMenu(expanded = showSpeedMenu, onDismissRequest = { showSpeedMenu = false }) {
                            listOf(0.5f, 1f, 1.25f, 1.5f, 2f).forEach { spd ->
                                DropdownMenuItem(
                                    text = { Text("${spd}x") },
                                    onClick = {
                                        playbackSpeed = spd
                                        sendEmbedCommand("ytSetRate($spd);")
                                        showSpeedMenu = false
                                    }
                                )
                            }
                        }
                    }
                    IconButton(onClick = { repeatEnabled = !repeatEnabled }) {
                        Icon(
                            Icons.Default.Repeat,
                            contentDescription = "Repeat",
                            tint = if (repeatEnabled) Color(0xFF38BDF8) else Color(0xFF94A3B8)
                        )
                    }
                }
            }
        }

        // Below-the-Player Watch WebView (Comments, Description, Related Videos, OR Full Watch Fallback Player)
        AndroidView(
            factory = { ctx ->
                YouTubeWebViewFactory.YouTubeSpaceWebView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    YouTubeWebViewFactory.applyCommonSettings(this)
                    AdBlockWebViewHook.setupWebView(ctx, this, watchTabId)
                    WebMediaPlaybackController.registerWebView(watchTabId, this)

                    addJavascriptInterface(
                        object {
                            @JavascriptInterface
                            fun watch(url: String?) {
                                if (!url.isNullOrBlank()) {
                                    post { onOpenNewVideo(url) }
                                }
                            }
                        },
                        "YoutoRelatedLink"
                    )

                    webChromeClient = WebChromeClient()
                    webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): WebResourceResponse? {
                            return AdBlockWebViewHook.interceptRequest(
                                context = ctx,
                                request = request,
                                currentDocUrl = view?.url ?: normalizedWatchUrl,
                                tabId = watchTabId,
                                onAdBlocked = {}
                            ) ?: super.shouldInterceptRequest(view, request)
                        }

                        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                            val u = request?.url?.toString().orEmpty()
                            if (request?.isForMainFrame == true && YouTubeLinks.isYouTubePage(u)) {
                                val nextId = YouTubeLinks.videoId(u)
                                if (!nextId.isNullOrBlank() && nextId != videoId && !YouTubeLinks.isShorts(u)) {
                                    onOpenNewVideo(u)
                                    return true
                                }
                            }
                            return false
                        }

                        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                            super.onPageStarted(view, url, favicon)
                            if (view != null && !url.isNullOrBlank()) {
                                AdBlockWebViewHook.updateTabUrl(watchTabId, url)
                                AdBlockWebViewHook.injectCosmeticsAndScriptlets(ctx, view, url, watchTabId)
                                syncWatchPlayerBlocking(view, !watchFallback)
                            }
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            if (view != null && !url.isNullOrBlank()) {
                                AdBlockWebViewHook.injectCosmeticsAndScriptlets(ctx, view, url, watchTabId)
                                syncWatchPlayerBlocking(view, !watchFallback)
                                YouTubeWebViewFactory.injectWatchPlayerEnhancements(view)
                                val feedAdsJs = YouTubeWebViewFactory.readAsset(ctx, "youtube-feed-ads.js")
                                if (feedAdsJs.isNotBlank()) view.evaluateJavascript("($feedAdsJs)(true, []);", null)
                                val panelsJs = YouTubeWebViewFactory.readAsset(ctx, "watch-page-panels.js")
                                if (panelsJs.isNotBlank()) view.evaluateJavascript(panelsJs, null)
                                val queueJs = YouTubeWebViewFactory.readAsset(ctx, "playlist-queue.js")
                                if (queueJs.isNotBlank()) view.evaluateJavascript(buildPlaylistQueueScript(queueJs, url), null)
                                // Intercept related video clicks
                                view.evaluateJavascript(
                                    """
                                    (function(){
                                      if(window.__youtoRelatedHook) return;
                                      window.__youtoRelatedHook = true;
                                      document.addEventListener('click', function(e){
                                        var a = e.target && e.target.closest ? e.target.closest('a[href]') : null;
                                        if(!a) return;
                                        try{
                                          var u = new URL(a.href, location.href);
                                          if(/^\/watch$/.test(u.pathname) && u.searchParams.get('v') && u.searchParams.get('v') !== ${JSONObject.quote(videoId)}){
                                            e.preventDefault(); e.stopImmediatePropagation();
                                            window.YoutoRelatedLink && window.YoutoRelatedLink.watch(u.href);
                                          }
                                        }catch(_){}
                                      }, true);
                                    })();
                                    """.trimIndent(),
                                    null
                                )
                            }
                        }

                        override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                            super.doUpdateVisitedHistory(view, url, isReload)
                            if (view != null && !url.isNullOrBlank()) {
                                syncWatchPlayerBlocking(view, !watchFallback)
                                val queueJs = YouTubeWebViewFactory.readAsset(ctx, "playlist-queue.js")
                                if (queueJs.isNotBlank()) view.evaluateJavascript(buildPlaylistQueueScript(queueJs, url), null)
                            }
                        }
                    }

                    watchWebViewRef = this
                    loadUrl(normalizedWatchUrl)
                }
            },
            update = { wv ->
                if (wv.url != normalizedWatchUrl && YouTubeLinks.videoId(wv.url) != videoId) {
                    wv.loadUrl(normalizedWatchUrl)
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        )
    }
}

internal const val EMBED_PARENT_ORIGIN = "https://www.youtube.com"

internal fun buildSettingsPayload(
    requestId: Int,
    videoId: String,
    op: String,
    value: String? = null
): JSONObject = JSONObject().apply {
    put("type", "youto-settings")
    put("request", requestId)
    put("video", videoId)
    put("op", op)
    if (value != null) put("value", value)
}

internal fun buildNextVideoScript(rawJs: String, watchAddress: String, videoId: String): String =
    rawJs
        .replace("__WATCH_ADDRESS__", JSONObject.quote(watchAddress))
        .replace("__CURRENT_VIDEO__", JSONObject.quote(videoId))

internal fun buildPlaylistQueueScript(rawJs: String, pageUrl: String): String =
    rawJs.replace("__QUEUE_ADDRESS__", JSONObject.quote(pageUrl))

@SuppressLint("RequiresFeature")
private fun installPlayerSettingsBridge(
    context: Context,
    webView: WebView,
    onReply: (JSONObject) -> Unit
) {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
    val settingsJs = YouTubeWebViewFactory.readAsset(context, "player-settings.js")
        .replace("__YOUTO_PARENT_ORIGIN__", JSONObject.quote(EMBED_PARENT_ORIGIN))
    val overlaysJs = YouTubeWebViewFactory.readAsset(context, "player-overlays.js")
    val combined = buildString {
        if (settingsJs.isNotBlank()) append(settingsJs).append('\n')
        if (overlaysJs.isNotBlank()) append(overlaysJs)
    }
    if (combined.isBlank()) return

    if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
        runCatching {
            WebViewCompat.addWebMessageListener(
                webView,
                "YoutoFrameSettings",
                setOf(EMBED_PARENT_ORIGIN)
            ) { _, message: WebMessageCompat, _: Uri, _, _: JavaScriptReplyProxy ->
                val raw = message.data ?: return@addWebMessageListener
                runCatching { onReply(JSONObject(raw)) }
            }
        }
    }
    runCatching {
        WebViewCompat.addDocumentStartJavaScript(webView, combined, setOf(EMBED_PARENT_ORIGIN))
    }
}

private fun buildIframePlayerHtml(initialVideoId: String): String {
    val safeId = JSONObject.quote(initialVideoId)
    val safeOrigin = JSONObject.quote(EMBED_PARENT_ORIGIN)
    return """
        <!doctype html>
        <html>
        <head>
          <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
          <style>
            html,body,#player{margin:0;padding:0;width:100%;height:100%;background:#000;overflow:hidden;}
          </style>
        </head>
        <body>
          <div id="player"></div>
          <script>
            window.__currentYtId = $safeId;
            var player = null;
            var timer = null;
            function onYouTubeIframeAPIReady() {
              player = new YT.Player('player', {
                width: '100%',
                height: '100%',
                videoId: window.__currentYtId,
                playerVars: {
                  autoplay: 1,
                  playsinline: 1,
                  rel: 0,
                  modestbranding: 1,
                  enablejsapi: 1,
                  origin: $safeOrigin
                },
                events: {
                  onReady: function(e) {
                    if (window.SwiftEmbedPlayer) window.SwiftEmbedPlayer.onReady();
                    var d = e.target.getDuration ? e.target.getDuration() : 0;
                    if (d > 0 && window.SwiftEmbedPlayer) window.SwiftEmbedPlayer.onVideoDuration(d);
                    if (timer) clearInterval(timer);
                    timer = setInterval(function(){
                      try {
                        if (player && player.getCurrentTime && window.SwiftEmbedPlayer) {
                          window.SwiftEmbedPlayer.onCurrentSecond(player.getCurrentTime());
                          var dur = player.getDuration();
                          if (dur > 0) window.SwiftEmbedPlayer.onVideoDuration(dur);
                        }
                      } catch(_) {}
                    }, 500);
                  },
                  onStateChange: function(e) {
                    if (window.SwiftEmbedPlayer) window.SwiftEmbedPlayer.onStateChange(e.data);
                  },
                  onError: function(e) {
                    if (window.SwiftEmbedPlayer) window.SwiftEmbedPlayer.onError(e.data);
                  }
                }
              });
            }
            function ytPostToEmbed(msgJson){
              try{
                var frame = (player && player.getIframe) ? player.getIframe() : document.querySelector('iframe');
                if (frame && frame.contentWindow) {
                  frame.contentWindow.postMessage(msgJson, $safeOrigin);
                }
              }catch(_){}
            }
            function ytPlay(){ try{ player && player.playVideo(); }catch(_){} }
            function ytPause(){ try{ player && player.pauseVideo(); }catch(_){} }
            function ytSeekTo(s){ try{ player && player.seekTo(s, true); }catch(_){} }
            function ytSeekBy(delta){ try{ if(player) player.seekTo((player.getCurrentTime()||0)+delta, true); }catch(_){} }
            function ytSetRate(r){ try{ player && player.setPlaybackRate(r); }catch(_){} }
            function ytLoadVideo(id){
              window.__currentYtId = id;
              try{ if(player && player.loadVideoById) player.loadVideoById(id); }catch(_){}
            }
          </script>
          <script src="https://www.youtube.com/iframe_api"></script>
        </body>
        </html>
    """.trimIndent()
}
