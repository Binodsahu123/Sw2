package com.swift.browser.videoengine.youtube

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.swift.browser.adblockrustengine.webview.AdBlockWebViewHook
import com.swift.browser.audioengine.WebMediaPlaybackController
import java.util.concurrent.ConcurrentHashMap

/**
 * Configures WebViews for the dedicated Video Player YouTube Space with:
 * - Brave `adblock-rust-engine` (`AdBlockWebViewHook`) network, cosmetic & scriptlet filtering
 * - `WebMediaPlaybackController` background playback registration
 * - Youto JS assets (`youtube-feed-ads.js`, `shorts-ads.js`, `shorts-shield.js`, `youtube-pivots.js`, 10s skip controls)
 */
object YouTubeWebViewFactory {
    private val assetCache = ConcurrentHashMap<String, String>()

    fun readAsset(context: Context, assetName: String): String {
        return assetCache.getOrPut(assetName) {
            runCatching {
                context.assets.open("youtube/$assetName").bufferedReader(Charsets.UTF_8).use { it.readText() }
            }.getOrDefault("")
        }
    }

    /**
     * WebView subclass that keeps media alive when background playback is active.
     */
    class YouTubeSpaceWebView(context: Context) : WebView(context) {
        override fun onWindowVisibilityChanged(visibility: Int) {
            if (visibility != View.VISIBLE && WebMediaPlaybackController.shouldKeepBackgroundWebViewAlive(context)) {
                super.onWindowVisibilityChanged(View.VISIBLE)
                return
            }
            super.onWindowVisibilityChanged(visibility)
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
    ) {
        applyCommonSettings(webView)
        AdBlockWebViewHook.setupWebView(context, webView, tabId)
        WebMediaPlaybackController.registerWebView(tabId, webView)

        webView.addJavascriptInterface(
            object {
                @android.webkit.JavascriptInterface
                fun watch(url: String?) {
                    if (!url.isNullOrBlank()) {
                        webView.post { onWatchVideoRequested(url) }
                    }
                }
            },
            "YoutoWatchLink"
        )

        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                return AdBlockWebViewHook.interceptRequest(
                    context = context,
                    request = request,
                    currentDocUrl = view?.url ?: YouTubeLinks.HOME_URL,
                    tabId = tabId,
                    onAdBlocked = onBlockedAd
                ) ?: super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString().orEmpty()
                if (request?.isForMainFrame == true && !YouTubeLinks.isShorts(url)) {
                    val vid = YouTubeLinks.videoId(url)
                    if (!vid.isNullOrBlank() && YouTubeLinks.isYouTubePage(url)) {
                        onWatchVideoRequested(url)
                        return true
                    }
                }
                return false
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (view != null && !url.isNullOrBlank()) {
                    AdBlockWebViewHook.updateTabUrl(tabId, url)
                    AdBlockWebViewHook.injectCosmeticsAndScriptlets(context, view, url, tabId)
                    onUrlChanged(url)
                }
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                super.onPageCommitVisible(view, url)
                if (view != null && !url.isNullOrBlank()) {
                    AdBlockWebViewHook.injectCosmeticsAndScriptlets(context, view, url, tabId)
                    injectYouTubeBrowseScripts(context, view, url)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (view != null && !url.isNullOrBlank()) {
                    AdBlockWebViewHook.injectCosmeticsAndScriptlets(context, view, url, tabId)
                    injectYouTubeBrowseScripts(context, view, url)
                    onUrlChanged(url)
                }
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (view != null && !url.isNullOrBlank()) {
                    AdBlockWebViewHook.injectCosmeticsAndScriptlets(context, view, url, tabId)
                    injectYouTubeBrowseScripts(context, view, url)
                    onUrlChanged(url)
                }
            }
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
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
    }

    fun injectYouTubeBrowseScripts(context: Context, webView: WebView, url: String) {
        if (!YouTubeLinks.isYouTubePage(url)) return

        // 1. Intercept /watch?v= clicks to open the Dual-Player Overlay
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

        // 2. Smooth pivot transitions
        val pivotsJs = readAsset(context, "youtube-pivots.js")
        if (pivotsJs.isNotBlank()) webView.evaluateJavascript(pivotsJs, null)

        // 3. Feed ads CSS hiding
        val feedAdsJs = readAsset(context, "youtube-feed-ads.js")
        if (feedAdsJs.isNotBlank()) {
            webView.evaluateJavascript("($feedAdsJs)(true, []);", null)
        }

        // 4. Shorts UI shield (without duplicate fetch/XHR hooks; Brave handles reel_watch_sequence)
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

    /**
     * Port of Youto's WatchPlayerEnhancements.install(WebView): adds 10s Rewind/Forward buttons.
     */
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
}
