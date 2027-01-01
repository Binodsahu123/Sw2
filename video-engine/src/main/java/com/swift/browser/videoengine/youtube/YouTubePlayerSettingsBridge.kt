package com.swift.browser.videoengine.youtube

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ScriptHandler
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.pierfrancescosoffritti.androidyoutubeplayer.core.player.options.IFramePlayerOptions
import com.swift.browser.adblockrustengine.webview.AdBlockWebViewHook
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Port of Youto's `PlayerSettingsBridge` and `PlayerQuality`:
 * - Attaches `WebViewCompat.addDocumentStartJavaScript` (`player-settings.js` + `player-overlays.js`)
 *   and `YoutoFrameSettings` `WebMessageListener` onto `YouTubePlayerView`'s internal `WebView`.
 * - Bridges quality, captions, audio track lists, center visibility, and player metadata without
 *   allowing YouTube embed logos, share buttons, or pause suggestions to clutter the player.
 */
class YouTubePlayerSettingsBridge(
    private val context: Context
) {
    data class AudioTrackOption(val id: String, val name: String)
    data class CaptionTrackOption(val languageCode: String, val languageName: String, val kind: String)

    private val handler = Handler(Looper.getMainLooper())
    private val sequence = AtomicInteger(0)
    private val pendingCallbacks = ConcurrentHashMap<Int, (JSONObject) -> Unit>()
    private val pendingVideos = ConcurrentHashMap<Int, String>()

    @Volatile
    private var attachedWebView: WebView? = null

    @Volatile
    private var scriptHandler: ScriptHandler? = null

    @Volatile
    private var messageListenerInstalled = false

    @Volatile
    private var centerVisibilityListener: ((String, Boolean) -> Unit)? = null

    fun setCenterVisibilityListener(listener: ((String, Boolean) -> Unit)?) {
        centerVisibilityListener = listener
    }

    fun attachedWebView(): WebView? = attachedWebView

    @SuppressLint("RequiresFeature")
    fun install(rootPlayerView: View, embedTabId: String): Boolean {
        val webView = findWebView(rootPlayerView) ?: return false
        attachedWebView = webView
        webView.settings.domStorageEnabled = true

        // Hook Brave adblock-rust document-start guard & scriptlets without replacing YouTubePlayerView's clients.
        runCatching {
            AdBlockWebViewHook.setupWebView(context, webView, embedTabId)
        }.onFailure {
            Log.w(TAG, "AdBlock setup on YouTubePlayerView WebView skipped: ${it.message}")
        }

        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            Log.w(TAG, "DOCUMENT_START_SCRIPT unsupported on this WebView")
            return false
        }

        val combinedScript = buildCombinedBridgeScript(context)
        if (combinedScript.isBlank()) return false

        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            runCatching {
                if (messageListenerInstalled) {
                    runCatching { WebViewCompat.removeWebMessageListener(webView, BRIDGE_NAME) }
                }
                WebViewCompat.addWebMessageListener(
                    webView,
                    BRIDGE_NAME,
                    setOf(IFRAME_EMBED_ORIGIN)
                ) { _: WebView, message: WebMessageCompat, _: Uri, isMainFrame: Boolean, _: JavaScriptReplyProxy ->
                    if (isMainFrame) return@addWebMessageListener
                    val raw = message.data ?: return@addWebMessageListener
                    runCatching {
                        val json = JSONObject(raw)
                        if (json.optString("type") == "qa-center") {
                            val vid = json.optString("video")
                            val vis = json.optBoolean("visible", false)
                            handler.post { centerVisibilityListener?.invoke(vid, vis) }
                            return@addWebMessageListener
                        }
                        val reqId = json.optInt("request", -1)
                        val expectedVideo = pendingVideos.remove(reqId)
                        if (reqId >= 0 && expectedVideo != null && json.optString("video") == expectedVideo) {
                            val cb = pendingCallbacks.remove(reqId)
                            if (cb != null) {
                                handler.post { cb(json) }
                            }
                        }
                    }
                }
                messageListenerInstalled = true
            }.onFailure {
                Log.w(TAG, "YoutoFrameSettings listener unavailable: ${it.message}")
            }
        }

        runCatching {
            scriptHandler?.remove()
            scriptHandler = WebViewCompat.addDocumentStartJavaScript(
                webView,
                combinedScript,
                setOf(IFRAME_EMBED_ORIGIN)
            )
            return true
        }.onFailure {
            Log.w(TAG, "addDocumentStartJavaScript failed: ${it.message}")
        }
        return false
    }

    fun request(
        op: String,
        videoId: String,
        value: String = "",
        onResult: (JSONObject) -> Unit = {}
    ) {
        val webView = attachedWebView
        if (webView == null || !messageListenerInstalled || videoId.isBlank()) {
            onResult(errorJson("Player settings unavailable right now."))
            return
        }
        val reqId = sequence.incrementAndGet()
        pendingCallbacks[reqId] = onResult
        pendingVideos[reqId] = videoId

        val payload = buildSettingsPayload(
            requestId = reqId,
            videoId = videoId,
            op = op,
            value = value.ifEmpty { null }
        ).toString()

        val js = "(function(){if(typeof player==='object'&&player&&player.getIframe){" +
            "var f=player.getIframe();if(f&&f.contentWindow)f.contentWindow.postMessage(" +
            "${JSONObject.quote(payload)},${JSONObject.quote(IFRAME_EMBED_ORIGIN)});}})()"

        handler.post {
            runCatching { webView.evaluateJavascript(js, null) }
        }

        handler.postDelayed({
            val cb = pendingCallbacks.remove(reqId)
            pendingVideos.remove(reqId)
            if (cb != null) {
                cb(errorJson("Player is still loading. Try again shortly."))
            }
        }, REQUEST_TIMEOUT_MS)
    }

    fun release() {
        handler.removeCallbacksAndMessages(null)
        pendingCallbacks.clear()
        pendingVideos.clear()
        runCatching { scriptHandler?.remove() }
        scriptHandler = null
        val wv = attachedWebView
        if (wv != null && messageListenerInstalled) {
            runCatching { WebViewCompat.removeWebMessageListener(wv, BRIDGE_NAME) }
        }
        messageListenerInstalled = false
        attachedWebView = null
        centerVisibilityListener = null
    }

    companion object {
        private const val TAG = "YouTubeSettingsBridge"
        private const val BRIDGE_NAME = "YoutoFrameSettings"
        const val IFRAME_EMBED_ORIGIN = "https://www.youtube.com"
        private const val REQUEST_TIMEOUT_MS = 5_000L

        fun parentOrigin(context: Context): String = "https://${context.packageName}"

        fun buildIFrameOptions(context: Context): IFramePlayerOptions =
            IFramePlayerOptions.Builder(context)
                .controls(0)
                .fullscreen(1)
                .rel(0)
                .ivLoadPolicy(3)
                .origin(parentOrigin(context))
                .build()

        internal fun buildCombinedBridgeScript(context: Context): String {
            val settingsJs = YouTubeAdBlockWebViewFactory.readAsset(context, "player-settings.js")
                .replace("__YOUTO_PARENT_ORIGIN__", JSONObject.quote(parentOrigin(context)))
            val overlaysJs = YouTubeAdBlockWebViewFactory.readAsset(context, "player-overlays.js")
            return buildString {
                if (settingsJs.isNotBlank()) append(settingsJs).append('\n')
                if (overlaysJs.isNotBlank()) append(overlaysJs)
            }
        }

        private fun findWebView(view: View?): WebView? {
            if (view is WebView) return view
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    val found = findWebView(view.getChildAt(i))
                    if (found != null) return found
                }
            }
            return null
        }

        private fun errorJson(msg: String): JSONObject =
            JSONObject().apply {
                put("success", false)
                put("error", msg)
            }
    }
}

object PlayerQualityMapper {
    private val labels = linkedMapOf(
        "hd2160" to "2160p",
        "hd1440" to "1440p",
        "hd1080" to "1080p",
        "hd720" to "720p",
        "large" to "480p",
        "medium" to "360p",
        "small" to "240p",
        "tiny" to "144p",
        "auto" to "Auto"
    )

    fun label(code: String?): String = labels[code] ?: "Auto"

    fun available(raw: List<String>): List<String> {
        val out = ArrayList<String>()
        for (q in raw) {
            if (labels.containsKey(q) && !out.contains(q)) {
                out.add(q)
            }
        }
        if (!out.contains("auto")) {
            out.add("auto")
        }
        return out
    }
}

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
