package com.swift.browser.videoengine.youtube

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.swift.browser.adblockrustengine.webview.AdBlockWebViewHook
import com.swift.browser.audioengine.WebMediaPlaybackController
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Configures Browse and Watch `WebView` instances for `:video-engine`'s dedicated YouTube Space:
 * - Hooks Brave `adblock-rust-engine` (`AdBlockWebViewHook`) cleanly without touching main browser tabs
 * - NEVER calls `WebView.getUrl()` inside background `shouldInterceptRequest` threads (fixes instant crash)
 * - Marshals blocked-ad UI callbacks onto Android Main Looper cleanly
 * - Registers WebViews with `WebMediaPlaybackController` for background audio playback
 */
object YouTubeAdBlockWebViewFactory {
    private const val TAG = "YouTubeWebViewFactory"
    private const val FEED_AD_SLOT_SELECTORS =
        "ytm-ad-slot-renderer,ytd-ad-slot-renderer,ad-slot-renderer,yt-ad-slot-renderer,ytm-promoted-video-renderer,ytd-promoted-video-renderer"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val assetCache = ConcurrentHashMap<String, String>()

    fun readAsset(context: Context, assetName: String): String {
        return assetCache.getOrPut(assetName) {
            runCatching {
                context.assets.open("youtube/$assetName").bufferedReader(Charsets.UTF_8).use { it.readText() }
            }.recoverCatching {
                context.assets.open(assetName).bufferedReader(Charsets.UTF_8).use { it.readText() }
            }.getOrDefault("")
        }
    }

    /**
     * WebView subclass keeping media playback active when background playback is enabled
     * and preserving focusability for soft keyboard / search input.
     */
    class YouTubeSpaceWebView(context: Context) : WebView(context) {
        init {
            isFocusable = true
            isFocusableInTouchMode = true
        }

        override fun onWindowVisibilityChanged(visibility: Int) {
            val keepAlive = visibility != View.VISIBLE &&
                runCatching { WebMediaPlaybackController.shouldKeepBackgroundWebViewAlive(context) }.getOrDefault(false)
            if (keepAlive) {
                super.onWindowVisibilityChanged(View.VISIBLE)
                return
            }
            super.onWindowVisibilityChanged(visibility)
        }
    }

    /** Shared initialization for Browse & Watch YouTube WebViews with Brave AdBlock + Audio hooks. */
    @SuppressLint("SetJavaScriptEnabled")
    fun prepareWebView(
        context: Context,
        webView: WebView,
        tabId: String
    ) {
        applyCommonSettings(webView)
        runCatching {
            AdBlockWebViewHook.setupWebView(context, webView, tabId)
        }.onFailure {
            Log.w(TAG, "AdBlockWebViewHook.setupWebView failed for $tabId", it)
        }
        runCatching {
            WebMediaPlaybackController.registerWebView(tabId, webView)
        }.onFailure {
            Log.w(TAG, "WebMediaPlaybackController.registerWebView failed for $tabId", it)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun applyCommonSettings(webView: WebView) {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            useWideViewPort = true
            loadWithOverviewMode = true
            allowFileAccess = false
            allowContentAccess = false
        }
        runCatching {
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        }
    }

    /**
     * Thread-safe `WebViewClient` shared by both Browse & Watch WebViews.
     * Stores [trackedDocUrl] in an [AtomicReference] updated solely from main-thread page lifecycle
     * callbacks so `shouldInterceptRequest` NEVER calls `view?.url` on Chromium's background IO thread.
     */
    abstract class AdBlockedYouTubeWebViewClient(
        protected val context: Context,
        protected val tabId: String,
        initialUrl: String,
        private val onBlockedAd: () -> Unit = {}
    ) : WebViewClient() {
        private val trackedDocUrl = AtomicReference(initialUrl)

        fun updateTrackedUrl(url: String?) {
            if (!url.isNullOrBlank() &&
                (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true))
            ) {
                trackedDocUrl.set(url)
                runCatching { AdBlockWebViewHook.updateTabUrl(tabId, url) }
            }
        }

        fun currentTrackedUrl(): String = trackedDocUrl.get()

        override fun shouldInterceptRequest(
            view: WebView?,
            request: WebResourceRequest?
        ): WebResourceResponse? {
            val intercepted = runCatching {
                AdBlockWebViewHook.interceptRequest(
                    context = context,
                    request = request,
                    currentDocUrl = trackedDocUrl.get(),
                    tabId = tabId,
                    onAdBlocked = {
                        mainHandler.post { onBlockedAd() }
                    }
                )
            }.getOrElse { t ->
                Log.w(TAG, "shouldInterceptRequest error in $tabId: ${t.message}")
                null
            }
            return intercepted ?: super.shouldInterceptRequest(view, request)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun configureBrowseWebView(
        context: Context,
        webView: WebView,
        tabId: String,
        onUrlChanged: (String) -> Unit,
        onWatchVideoRequested: (String) -> Unit,
        onBlockedAd: () -> Unit = {}
    ): AdBlockedYouTubeWebViewClient {
        prepareWebView(context, webView, tabId)

        webView.addJavascriptInterface(
            object {
                @JavascriptInterface
                fun watch(url: String?) {
                    if (!url.isNullOrBlank()) {
                        mainHandler.post { onWatchVideoRequested(url) }
                    }
                }
            },
            "YoutoWatchLink"
        )

        webView.webChromeClient = WebChromeClient()
        val client = object : AdBlockedYouTubeWebViewClient(
            context = context,
            tabId = tabId,
            initialUrl = YouTubeLinks.HOME_URL,
            onBlockedAd = onBlockedAd
        ) {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString().orEmpty()
                if (request?.isForMainFrame == true && YouTubeLinks.useEmbedded(url)) {
                    onWatchVideoRequested(url)
                    return true
                }
                if (request?.isForMainFrame == true && url.startsWith("http")) {
                    updateTrackedUrl(url)
                }
                return false
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (view != null && !url.isNullOrBlank()) {
                    updateTrackedUrl(url)
                    runCatching { AdBlockWebViewHook.injectCosmeticsAndScriptlets(context, view, url, tabId) }
                    onUrlChanged(url)
                }
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                super.onPageCommitVisible(view, url)
                if (view != null && !url.isNullOrBlank()) {
                    updateTrackedUrl(url)
                    runCatching { AdBlockWebViewHook.injectCosmeticsAndScriptlets(context, view, url, tabId) }
                    injectYouTubeBrowseScripts(context, view, url)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (view != null && !url.isNullOrBlank()) {
                    updateTrackedUrl(url)
                    runCatching { AdBlockWebViewHook.injectCosmeticsAndScriptlets(context, view, url, tabId) }
                    injectYouTubeBrowseScripts(context, view, url)
                    onUrlChanged(url)
                }
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (view != null && !url.isNullOrBlank()) {
                    updateTrackedUrl(url)
                    runCatching { AdBlockWebViewHook.injectCosmeticsAndScriptlets(context, view, url, tabId) }
                    injectYouTubeBrowseScripts(context, view, url)
                    onUrlChanged(url)
                }
            }
        }
        webView.webViewClient = client
        return client
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun configureWatchWebView(
        context: Context,
        webView: WebView,
        tabId: String,
        initialWatchUrl: String,
        currentVideoIdProvider: () -> String,
        isWatchBlockedProvider: () -> Boolean,
        onRelatedVideoRequested: (String) -> Unit,
        onWatchUrlChanged: (String) -> Unit,
        onPanelOpenChanged: (Boolean) -> Unit,
        onPageReady: () -> Unit,
        onQueueChanged: () -> Unit
    ): AdBlockedYouTubeWebViewClient {
        prepareWebView(context, webView, tabId)

        webView.addJavascriptInterface(
            object {
                @JavascriptInterface
                fun watch(url: String?) {
                    if (!url.isNullOrBlank()) {
                        mainHandler.post { onRelatedVideoRequested(url) }
                    }
                }
            },
            "YoutoRelatedLink"
        )
        webView.addJavascriptInterface(
            object {
                @JavascriptInterface
                fun changed() {
                    // Callback hook required by watch-page-panels.js when Watch layout changes
                }

                @JavascriptInterface
                fun panelChanged(open: Boolean) {
                    mainHandler.post { onPanelOpenChanged(open) }
                }
            },
            "YoutoWatchLayout"
        )
        webView.addJavascriptInterface(
            object {
                @JavascriptInterface
                fun changed() {
                    mainHandler.post { onQueueChanged() }
                }
            },
            "YoutoQueueEvents"
        )

        webView.webChromeClient = WebChromeClient()
        val client = object : AdBlockedYouTubeWebViewClient(
            context = context,
            tabId = tabId,
            initialUrl = initialWatchUrl
        ) {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val u = request?.url?.toString().orEmpty()
                val activeId = currentVideoIdProvider()
                if (request?.isForMainFrame == true && YouTubeLinks.isYouTubePage(u)) {
                    val nextId = YouTubeLinks.videoId(u)
                    if (!nextId.isNullOrBlank() && nextId != activeId && !YouTubeLinks.isShorts(u)) {
                        onRelatedVideoRequested(u)
                        return true
                    }
                }
                if (request?.isForMainFrame == true && u.startsWith("http")) {
                    updateTrackedUrl(u)
                }
                return false
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (view != null && !url.isNullOrBlank()) {
                    updateTrackedUrl(url)
                    runCatching { AdBlockWebViewHook.injectCosmeticsAndScriptlets(context, view, url, tabId) }
                    syncWatchPlayerBlocking(view, isWatchBlockedProvider())
                    onWatchUrlChanged(url)
                }
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                super.onPageCommitVisible(view, url)
                if (view != null && !url.isNullOrBlank()) {
                    updateTrackedUrl(url)
                    runCatching { AdBlockWebViewHook.injectCosmeticsAndScriptlets(context, view, url, tabId) }
                    injectWatchScripts(context, view, url, currentVideoIdProvider(), isWatchBlockedProvider())
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (view != null && !url.isNullOrBlank()) {
                    updateTrackedUrl(url)
                    runCatching { AdBlockWebViewHook.injectCosmeticsAndScriptlets(context, view, url, tabId) }
                    injectWatchScripts(context, view, url, currentVideoIdProvider(), isWatchBlockedProvider())
                    onWatchUrlChanged(url)
                    onPageReady()
                }
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (view != null && !url.isNullOrBlank()) {
                    updateTrackedUrl(url)
                    runCatching { AdBlockWebViewHook.injectCosmeticsAndScriptlets(context, view, url, tabId) }
                    injectWatchScripts(context, view, url, currentVideoIdProvider(), isWatchBlockedProvider())
                    onWatchUrlChanged(url)
                }
            }
        }
        webView.webViewClient = client
        return client
    }

    fun syncWatchPlayerBlocking(webView: WebView?, blocked: Boolean) {
        val target = webView ?: return
        val muteClause = if (blocked) {
            "document.querySelectorAll('video').forEach(function(v){try{v.muted=true;if(!v.paused)v.pause();}catch(_){}});"
        } else {
            "document.querySelectorAll('video').forEach(function(v){try{v.muted=false;}catch(_){}});"
        }
        target.evaluateJavascript("window.__youtoWatchBlocked = $blocked; $muteClause", null)
    }

    fun injectYouTubeBrowseScripts(context: Context, webView: WebView, url: String) {
        if (!YouTubeLinks.isYouTubePage(url)) return

        val watchLinkHook = """
            (function(){
              if(window.__youtoWatchLink) return;
              window.__youtoWatchLink = true;
              document.addEventListener('click', function(e){
                var a = e.target && e.target.closest ? e.target.closest('a[href]') : null;
                if(!a) return;
                var u;
                try { u = new URL(a.href, location.href); } catch(_) { return; }
                if(u.protocol !== 'https:' || !(u.hostname === 'youtube.com' || u.hostname.endsWith('.youtube.com'))) return;
                if(!/^\/watch$/.test(u.pathname)) return;
                var vid = u.searchParams.get('v');
                if(!vid || !/^[-_a-zA-Z0-9]{11}$/.test(vid)) return;
                if(location.pathname.indexOf('/shorts') === 0) return;
                e.preventDefault();
                e.stopImmediatePropagation();
                if(location.pathname === '/playlist' && !u.searchParams.has('list')){
                  var list = new URL(location.href).searchParams.get('list');
                  if(list) u.searchParams.set('list', list);
                }
                if(window.YoutoWatchLink && window.YoutoWatchLink.watch) {
                  window.YoutoWatchLink.watch(u.href);
                }
              }, true);
            })();
        """.trimIndent()
        webView.evaluateJavascript(watchLinkHook, null)

        val pivotsJs = readAsset(context, "youtube-pivots.js")
        if (pivotsJs.isNotBlank()) webView.evaluateJavascript(pivotsJs, null)

        val feedAdsJs = readAsset(context, "youtube-feed-ads.js")
        if (feedAdsJs.isNotBlank()) {
            webView.evaluateJavascript("($feedAdsJs)(true, ${JSONObject.quote(FEED_AD_SLOT_SELECTORS)});", null)
        }

        if (YouTubeLinks.isShorts(url)) {
            val shortsShieldJs = readAsset(context, "shorts-shield.js")
            if (shortsShieldJs.isNotBlank()) {
                webView.evaluateJavascript("($shortsShieldJs)(true);", null)
            }
            val shortsAdsJs = readAsset(context, "shorts-ads.js")
            if (shortsAdsJs.isNotBlank()) {
                webView.evaluateJavascript(shortsAdsJs, null)
            }
        }
    }

    private fun injectWatchScripts(
        context: Context,
        webView: WebView,
        url: String,
        activeVideoId: String,
        watchBlocked: Boolean
    ) {
        syncWatchPlayerBlocking(webView, watchBlocked)
        injectWatchPlayerEnhancements(webView)

        val feedAdsJs = readAsset(context, "youtube-feed-ads.js")
        if (feedAdsJs.isNotBlank()) {
            webView.evaluateJavascript("($feedAdsJs)(true, ${JSONObject.quote(FEED_AD_SLOT_SELECTORS)});", null)
        }
        val panelsJs = readAsset(context, "watch-page-panels.js")
        if (panelsJs.isNotBlank()) webView.evaluateJavascript(panelsJs, null)

        val queueJs = readAsset(context, "playlist-queue.js")
        if (queueJs.isNotBlank()) {
            webView.evaluateJavascript(buildPlaylistQueueScript(queueJs, url), null)
        }

        val relatedHook = """
            (function(){
              window.__youtoActiveVideoId = ${JSONObject.quote(activeVideoId)};
              if(window.__youtoRelatedHook) return;
              window.__youtoRelatedHook = true;
              document.addEventListener('click', function(e){
                var a = e.target && e.target.closest ? e.target.closest('a[href]') : null;
                if(!a) return;
                try{
                  var u = new URL(a.href, location.href);
                  var nextId = u.searchParams.get('v');
                  if(/^\/watch$/.test(u.pathname) && nextId && nextId !== window.__youtoActiveVideoId){
                    e.preventDefault(); e.stopImmediatePropagation();
                    window.YoutoRelatedLink && window.YoutoRelatedLink.watch(u.href);
                  }
                }catch(_){}
              }, true);
            })();
        """.trimIndent()
        webView.evaluateJavascript(relatedHook, null)
    }

    /** Port of Youto's `WatchPlayerEnhancements.install(WebView)`: adds 10s Rewind/Forward buttons. */
    fun injectWatchPlayerEnhancements(webView: WebView) {
        val js = """
            (function(){
              function add(){
                var row=document.querySelector('.player-controls-middle');
                if(!row||row.querySelector('#youto-rewind')) return;
                var core=row.querySelector('.player-controls-middle-core-buttons')||row;
                core.style.cssText+=';display:flex!important;align-items:center;justify-content:center;gap:12px;width:auto;';
                Array.from(core.children).forEach(function(c){
                  c.style.cssText+=';flex:0 0 48px;width:48px;margin:0;display:flex;align-items:center;justify-content:center;';
                });
                function button(id,seconds){
                  var b=document.createElement('button');
                  b.id=id;
                  b.type='button';
                  b.setAttribute('aria-label',seconds<0?'Rewind 10 seconds':'Forward 10 seconds');
                  b.style.cssText='position:relative;flex:0 0 44px;width:44px;height:44px;padding:0;border:0;border-radius:50%;color:white;background:rgba(0,0,0,.35);';
                  var ns='http://www.w3.org/2000/svg';
                  function svgNode(tag,attrs){
                    var n=document.createElementNS(ns,tag);
                    Object.keys(attrs).forEach(function(k){ n.setAttribute(k,attrs[k]); });
                    return n;
                  }
                  var svg=svgNode('svg',{viewBox:'0 0 24 24',width:'30',height:'30',fill:'none',stroke:'currentColor','stroke-width':'1.6'});
                  var group=svgNode('g',seconds>0?{transform:'translate(24 0) scale(-1 1)'}:{});
                  group.appendChild(svgNode('path',{d:'M4 9a9 9 0 1 1-1 7M3 3v7h7'}));
                  svg.appendChild(group);
                  var text=svgNode('text',{x:'12',y:'16','text-anchor':'middle','font-size':'8','font-family':'sans-serif',fill:'currentColor',stroke:'none'});
                  text.textContent='10';
                  svg.appendChild(text);
                  b.appendChild(svg);
                  b.addEventListener('click',function(e){
                    e.preventDefault();
                    e.stopPropagation();
                    var v=document.querySelector('video');
                    if(v&&isFinite(v.duration)) v.currentTime=Math.max(0,Math.min(v.duration,v.currentTime+seconds));
                  });
                  if(seconds<0) core.insertBefore(b,core.firstChild);
                  else core.appendChild(b);
                }
                button('youto-rewind',-10);
                button('youto-forward',10);
              }
              add();
              if(!window.__youtoTransportObserver){
                window.__youtoTransportObserver=true;
                var queued=false;
                new MutationObserver(function(){
                  if(queued) return;
                  queued=true;
                  setTimeout(function(){ queued=false; add(); },100);
                }).observe(document.documentElement,{childList:true,subtree:true});
              }
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    /** Matches Youto `MainActivity.java:1406`: safely saves & pauses active Shorts before hiding/overlay. */
    fun shortPreparePauseScript(): String = """
        (()=>{
          const resume=(()=>{
            delete window.__youtoShortResume;
            delete window.__youtoResumeAttempt;
            const path=location.pathname;
            if(!['https://m.youtube.com','https://www.youtube.com','https://youtube.com'].includes(location.origin)||!/^\/shorts(?:\/[\w-]{11})?\/?$/.test(path))return false;
            const visible=e=>{
              const r=e.getBoundingClientRect();
              if(r.left>innerWidth/2||r.right<innerWidth/2||r.top>innerHeight/2||r.bottom<innerHeight/2||r.width<120||r.height<160)return false;
              if(e.checkVisibility)return e.checkVisibility({checkOpacity:true,checkVisibilityCSS:true});
              const s=getComputedStyle(e);return s.visibility==='visible'&&+s.opacity>0;
            };
            let v=null;
            for(const item of document.getElementsByTagName('video'))if(visible(item)){v=item;break;}
            if(!v||v.paused||v.ended||v.error||!v.currentSrc||window.__youtoPlaybackBlocked)return false;
            window.__youtoShortResume={v,path,src:v.currentSrc};
            return true;
          })();
          window.__youtoShortStatus=resume?'saved':'paused';
          document.querySelectorAll('video,audio').forEach(m=>{if(!m.paused)m.pause();});
          return resume;
        })()
    """.trimIndent()

    /** Matches Youto `MainActivity.java:2535`: safely resumes previously active Short when overlay closes. */
    fun shortResumeScript(): String = """
        (()=>{
          const saved=window.__youtoShortResume;
          window.__youtoShortResume=null;
          if(!saved||document.hidden||window.__youtoPlaybackBlocked)return false;
          if(location.pathname!==saved.path)return false;
          const v=saved.v;
          if(!v||!v.isConnected||v.ended||v.error)return false;
          if(saved.src&&saved.src!==(v.currentSrc||v.src))return false;
          try{var p=v.play();if(p&&p.catch)p.catch(()=>{});return true;}catch(_){return false;}
        })()
    """.trimIndent()
}

internal fun buildNextVideoScript(rawJs: String, watchAddress: String, videoId: String): String =
    rawJs
        .replace("__WATCH_ADDRESS__", JSONObject.quote(watchAddress))
        .replace("__CURRENT_VIDEO__", JSONObject.quote(videoId))

internal fun buildPlaylistQueueScript(rawJs: String, pageUrl: String): String =
    rawJs.replace("__QUEUE_ADDRESS__", JSONObject.quote(pageUrl))
