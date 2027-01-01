package com.swift.browser.videoengine.youtube

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.pierfrancescosoffritti.androidyoutubeplayer.core.player.YouTubePlayer
import com.pierfrancescosoffritti.androidyoutubeplayer.core.player.listeners.YouTubePlayerCallback
import com.pierfrancescosoffritti.androidyoutubeplayer.core.player.views.YouTubePlayerView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 1:1 Kotlin port of Youto's Browse + Dual-Player + Live Mini-Player + Fullscreen
 * UI stage (`MainActivity` YouTube chrome + `VideoOverlay.java`).
 *
 * Keeps SwiftBrowser's backend connected (`YouTubeAdBlockWebViewFactory`,
 * `YouTubeDualPlayerController`, `YouTubePlayerView` v13.0.0, `YouTubePlayerSettingsBridge`,
 * `WatchRecovery`, `StartupRecovery`, `PictureInPictureManager`, `WebMediaPlaybackController`,
 * `CookieEngineApi`, `DesktopEngineProvider`).
 */
class YoutoSpaceRootView(
    context: Context,
    private val activity: Activity?,
    private var lifecycleOwner: LifecycleOwner?,
    private var onExitSpace: () -> Unit,
    private var onControllerChanged: (YouTubeDualPlayerController?) -> Unit
) : FrameLayout(context) {

    companion object {
        private const val PREFS_NAME = "youto_settings"
        private const val KEY_SOUND = "player_sound"
        private const val KEY_FILL = "player_fill"
        private const val KEY_AUTO_NEXT = "auto_next"
        private const val KEY_BOOKMARKS = "saved_video_urls"

        private val HIDE_SITE_TABS_JS = """
            (()=>{
              if(!/^(?:[a-z0-9-]+\.)*youtube\.com$/.test(location.hostname)) return;
              var existing = document.getElementById('youto-native-tabs');
              if(existing) return;
              const css = document.createElement('style');
              css.id = 'youto-native-tabs';
              css.textContent = 'ytm-pivot-bar-renderer,ytm-mobile-bottom-bar-renderer,yt-pivot-bar-renderer,.pivot-bar-renderer,ytm-pivot-bar-item-renderer,ytm-pivot-bar-view-model,yt-pivot-bar-view-model,ytm-mobile-bottom-bar-renderer-container,.pivot-bar-container{display:none!important}ytm-browse{padding-bottom:56px!important}';
              (document.head || document.documentElement).appendChild(css);
            })();
        """.trimIndent()

        internal fun shouldShowMiniCard(
            hasController: Boolean,
            isMinimized: Boolean,
            isFullscreen: Boolean,
            inPip: Boolean,
            currentBrowseUrl: String
        ): Boolean = hasController && isMinimized && !isFullscreen && !inPip && !YouTubeLinks.isShorts(currentBrowseUrl)

        internal fun computeBrowseBottomMarginDp(hasVisibleMiniCard: Boolean): Int =
            if (hasVisibleMiniCard) 124 else 56

        private fun buildWatchStyleJs(dark: Boolean, watchFallback: Boolean, minimized: Boolean): String {
            val paletteCss = if (dark) {
                "html{color-scheme:dark;--yt-spec-base-background:#0f0f0f;--yt-spec-text-primary:#f1f1f1;--yt-spec-text-secondary:#aaa}body,ytm-app,.page-container{background:#0f0f0f!important;color:#f1f1f1!important}"
            } else {
                "html{color-scheme:light;--yt-spec-base-background:#fff;--yt-spec-text-primary:#111;--yt-spec-text-secondary:#666}body,ytm-app,.page-container{background:#fff!important;color:#111!important}"
            }
            val baseHide = "ytm-mobile-topbar-renderer,.mobile-topbar-header,ytm-playlist-panel-renderer,ytd-playlist-panel-renderer,ytm-pivot-bar-renderer,ytm-mobile-bottom-bar-renderer,.pivot-bar-renderer,ytm-mobile-bottom-bar-renderer-container,.pivot-bar-container{display:none!important}ytm-app,ytm-watch{padding-top:0!important}"
            val playerHide = if (!watchFallback) {
                baseHide + "ytm-watch .watch-below-the-player .related-chips-slot-wrapper.slot-open:has(ytm-slim-video-metadata-section-renderer){transform:none!important;}ytm-player,#player-container-id,#player,#player-placeholder,.player-placeholder,.player-container{display:none!important}"
            } else {
                baseHide + "#player-container-id,ytm-player{top:0!important}" + if (minimized) "html,body{overflow:hidden!important}" else ""
            }
            val quotedCss = org.json.JSONObject.quote(paletteCss + playerHide)
            val blockedVal = !watchFallback
            return """
                (function(){
                  if(!document.documentElement)return;
                  function apply(){
                    var s=document.getElementById('youto-mode');
                    if(!s){s=document.createElement('style');s.id='youto-mode';(document.head||document.documentElement).appendChild(s);}
                    if(s.textContent!==$quotedCss)s.textContent=$quotedCss;
                    window.__youtoWatchBlocked=$blockedVal;
                    if($blockedVal){document.querySelectorAll('video,audio').forEach(function(v){try{v.muted=true;v.pause();}catch(_){}});}
                    document.querySelectorAll('button,a,c3-material-button,ytm-button-renderer').forEach(function(e){if(/^\s*open app\s*$/i.test(e.textContent||''))e.style.display='none';});
                  }
                  apply();
                  if(!window.__youtoWatchObserver){
                    window.__youtoWatchObserver=true;
                    var q=false;
                    new MutationObserver(function(){
                      if(q)return;q=true;
                      setTimeout(function(){q=false;apply();},120);
                    }).observe(document.documentElement,{childList:true,subtree:true});
                  }
                })();
            """.trimIndent()
        }
    }

    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val handler = Handler(Looper.getMainLooper())
    private var theme = YoutoTheme(context)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var soundEnabled: Boolean = prefs.getBoolean(KEY_SOUND, true)
    private var fillScreen: Boolean = prefs.getBoolean(KEY_FILL, false)
    private var autoNext: Boolean = prefs.getBoolean(KEY_AUTO_NEXT, true)

    private var controller: YouTubeDualPlayerController? = null
    private var isMinimized: Boolean = false
    private var wasFullscreen: Boolean = false
    private var inPipMode: Boolean = false
    private var suppressMiniForShorts: Boolean = false
    private var wasPlayingBeforeShorts: Boolean = false
    private var currentBrowseUrl: String = YouTubeLinks.HOME_URL
    private var lastSyncedVideoId: String = ""
    private var lastAutoAdvancedVideoId: String = ""
    private var pipReceiverRegistered: Boolean = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private var activeDialog: Dialog? = null
    private val fullscreenWindow: YoutoFullscreenWindow? = activity?.let { YoutoFullscreenWindow(it) }

    // --- Layer 0: Browse View ---
    private val browseContainer = FrameLayout(context)
    private val browseTouchHost: FrameLayout
    val browseWebView: YouTubeAdBlockWebViewFactory.YouTubeSpaceWebView
    private var browseClient: YouTubeAdBlockWebViewFactory.AdBlockedYouTubeWebViewClient? = null
    private var browseErrorOverlay: YoutoErrorOverlay
    private val browseNavBar: YoutoBottomNavBar

    // --- Layer 1: Expanded Dual-Player Layer ---
    private val watchLayer = FrameLayout(context)
    private val expanded = LinearLayout(context)
    private val header = LinearLayout(context)
    private val compactSurface: DragSurface
    private var embedPlayerView: YouTubePlayerView? = null
    private val controls: YoutoReferenceControlsView
    private val watchSurface = FrameLayout(context)
    private val watchTouchHost: WatchScrollHost
    private var watchWebView: YouTubeAdBlockWebViewFactory.YouTubeSpaceWebView? = null
    private var watchClient: YouTubeAdBlockWebViewFactory.AdBlockedYouTubeWebViewClient? = null
    private var watchErrorOverlay: YoutoErrorOverlay
    private val restrictionStrip = LinearLayout(context)
    private val restrictionText = TextView(context)
    private val restrictionRetryBtn = TextView(context)
    private val watchNav: YoutoBottomNavBar

    private val pipHostHandler = object : YouTubeSpacePipBridge.PipHostHandler {
        override fun canAutoEnterPip(): Boolean {
            val ctrl = controller ?: return false
            return ctrl.isPlaying && !isMinimized
        }

        override fun enterPipFromLeaveHint(activity: Activity): Boolean {
            val ctrl = controller ?: return false
            val entered = ctrl.enterPip(activity, buildPipSourceRect())
            if (entered) {
                inPipMode = true
                syncSurfaceMode()
            }
            return entered
        }

        override fun onPipModeChanged(inPip: Boolean, activity: Activity?) {
            inPipMode = inPip
            if (!inPip) {
                controller?.onPipExited()
            } else {
                controller?.updatePipParams(activity, buildPipSourceRect())
            }
            syncSurfaceMode()
        }
    }

    private val pipActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                "ACTION_MEDIA_PLAY_PAUSE" -> {
                    val ctrl = controller ?: return
                    ctrl.togglePlayPause()
                    if (inPipMode) {
                        ctrl.updatePipParams(activity, buildPipSourceRect())
                    }
                    syncControllerState()
                }
                "ACTION_MEDIA_NEXT" -> {
                    controller?.triggerNext()
                }
            }
        }
    }

    // Watch shortcut strip scroll collapse state (48dp -> 0dp matching WatchPageLayout)
    private var shortcutOffsetPx = 0f
    private var shortcutAnim: ValueAnimator? = null

    // --- Layer 2: Floating 68dp Mini-Player Card ---
    private val miniCard = FrameLayout(context)
    private val miniThumbSlot = FrameLayout(context)
    private val miniFallbackThumb = FrameLayout(context)
    private val miniTitle = TextView(context)
    private val miniToggle = FrameLayout(context)
    private var miniPlayingState: Boolean? = null
    private val miniClose = FrameLayout(context)

    // --- Layer 3: Fullscreen Viewport ---
    private val fullscreenViewport = YoutoFullscreenViewport(context)

    init {
        setBackgroundColor(theme.bg)

        browseNavBar = YoutoBottomNavBar(context, 0) { url ->
            navigateBrowseSection(url)
        }.apply {
            onHomeSwipe {
                handleHomeSwipeOut()
            }
        }

        browseWebView = YouTubeAdBlockWebViewFactory.YouTubeSpaceWebView(context).apply {
            setBackgroundColor(theme.bg)
        }
        browseTouchHost = object : FrameLayout(context) {
            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                browseNavBar.observe(ev)
                return super.dispatchTouchEvent(ev)
            }
        }
        browseTouchHost.addView(
            browseWebView,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
                bottomMargin = dp(computeBrowseBottomMarginDp(hasVisibleMiniCard = false))
            }
        )
        browseErrorOverlay = YoutoErrorOverlay {
            browseClient?.retryLoad(browseWebView, resetCounters = true)
        }
        browseContainer.addView(browseTouchHost, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        browseContainer.addView(
            browseErrorOverlay,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
                bottomMargin = dp(computeBrowseBottomMarginDp(hasVisibleMiniCard = false))
            }
        )
        browseContainer.addView(browseNavBar, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56), Gravity.BOTTOM))
        addView(browseContainer, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        browseClient = YouTubeAdBlockWebViewFactory.configureBrowseWebView(
            context = context,
            webView = browseWebView,
            tabId = "yt_space_browse",
            onUrlChanged = { url ->
                handleBrowseUrlUpdated(url)
            },
            onWatchVideoRequested = { watchUrl ->
                openVideo(watchUrl)
            },
            onLoadErrorStateChanged = { errState ->
                browseErrorOverlay.render(errState)
            }
        )
        browseWebView.webChromeClient = object : android.webkit.WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress >= 15) {
                    injectSiteTabsSuppression()
                }
            }
        }
        browseClient?.updateTrackedUrl(YouTubeLinks.HOME_URL)
        browseWebView.loadUrl(YouTubeLinks.HOME_URL)

        // Expanded Dual-Player hierarchy (VideoOverlay.java parity)
        expanded.orientation = LinearLayout.VERTICAL
        expanded.setBackgroundColor(theme.bg)
        watchLayer.addView(expanded, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        header.visibility = View.GONE
        expanded.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))

        compactSurface = DragSurface(context).apply {
            setBackgroundColor(-16777216)
        }
        expanded.addView(compactSurface, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, playerHeight()))

        controls = YoutoReferenceControlsView(
            context,
            object : YoutoReferenceControlsView.Actions {
                override fun toggle() { controller?.togglePlayPause() }
                override fun seek(seconds: Float) { controller?.seekTo(seconds) }
                override fun previous() { controller?.previous() }
                override fun next() { controller?.triggerNext() }
                override fun floating() {
                    val ctrl = controller ?: return
                    if (ctrl.enterPip(activity, buildPipSourceRect())) {
                        inPipMode = true
                        syncSurfaceMode()
                    }
                }
                override fun listening() {
                    val ctrl = controller ?: return
                    val backgrounded = ctrl.activateBackgroundAudioMode(activity)
                    val msg = if (backgrounded) "Background audio running" else "Background audio enabled"
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                }
                override fun repeat() { controller?.toggleRepeat() }
                override fun bookmark() { toggleBookmark() }
                override fun timer() { openSleepTimerSheet() }
                override fun minimize() { minimizePlayer(true) }
                override fun fullscreen() { controller?.toggleFullscreen() }
                override fun settings() { openSettingsSheet() }
                override fun quality() { openQualitySheet() }
                override fun speed() { openSpeedSheet() }
                override fun captions() { openCaptionsSheet() }
            }
        )
        expanded.addView(controls, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))

        watchNav = YoutoBottomNavBar(context, -1) { url ->
            minimizePlayer(true)
            navigateBrowseSection(url)
        }.apply {
            onHomeSwipe {
                minimizePlayer(true)
            }
        }

        watchTouchHost = WatchScrollHost(context)
        watchSurface.setBackgroundColor(theme.bg)
        val watchHostLp = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
            bottomMargin = dp(56)
        }
        watchSurface.addView(watchTouchHost, watchHostLp)
        watchErrorOverlay = YoutoErrorOverlay {
            watchClient?.retryLoad(watchWebView, resetCounters = true)
        }
        watchSurface.addView(watchErrorOverlay, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Subtle Youto-themed restriction strip (shown only when restrictionNotice != null)
        restrictionStrip.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(theme.card)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            visibility = View.GONE
        }
        restrictionText.apply {
            setTextColor(theme.muted)
            textSize = 12f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        restrictionRetryBtn.apply {
            text = "Embed"
            setTextColor(theme.fg)
            textSize = 12f
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                setColor(theme.bg)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), theme.border)
            }
            setOnClickListener { controller?.switchBackToEmbed() }
        }
        restrictionStrip.addView(restrictionText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        restrictionStrip.addView(restrictionRetryBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        watchSurface.addView(restrictionStrip, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        expanded.addView(watchSurface, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        watchLayer.addView(watchNav, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56), Gravity.BOTTOM))
        watchLayer.visibility = View.GONE
        addView(watchLayer, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Mini-player floating 68dp card (VideoOverlay.java:1227-1308 parity)
        miniCard.apply {
            background = GradientDrawable().apply {
                setColor(-16777216)
                cornerRadius = dp(12).toFloat()
            }
            clipToOutline = true
            elevation = dp(12).toFloat()
            visibility = View.GONE
        }
        miniThumbSlot.setBackgroundColor(-16777216)
        miniFallbackThumb.apply {
            setBackgroundColor(theme.card)
            addView(YoutoLineIcon(context, "play", -1, false), LayoutParams(dp(24), dp(24), Gravity.CENTER))
            setOnClickListener { expandPlayer() }
            visibility = View.GONE
        }
        miniThumbSlot.addView(miniFallbackThumb, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        miniCard.addView(miniThumbSlot, LayoutParams(dp(120), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START or Gravity.CENTER_VERTICAL))

        miniTitle.apply {
            setTextColor(-1)
            textSize = 12f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, dp(6), 0)
            setOnClickListener { expandPlayer() }
        }
        val titleLp = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
            leftMargin = dp(120)
            rightMargin = dp(96)
        }
        miniCard.addView(miniTitle, titleLp)

        miniToggle.apply {
            isFocusable = true
            background = RippleDrawable(ColorStateList.valueOf(620756991), null, null)
            setOnClickListener { controller?.togglePlayPause() }
        }
        val toggleLp = LayoutParams(dp(48), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END).apply {
            rightMargin = dp(48)
        }
        miniCard.addView(miniToggle, toggleLp)

        miniClose.apply {
            background = GradientDrawable().apply {
                setColor(-871296751)
                cornerRadius = dp(22).toFloat()
            }
            addView(YoutoLineIcon(context, "close", -1, false), LayoutParams(dp(20), dp(20), Gravity.CENTER))
            contentDescription = "Close mini-player"
            isFocusable = true
            setOnClickListener { closePlayer() }
        }
        val closeLp = LayoutParams(dp(44), dp(44), Gravity.END or Gravity.CENTER_VERTICAL).apply {
            setMargins(0, 0, dp(2), 0)
        }
        miniCard.addView(miniClose, closeLp)

        val miniLp = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(68), Gravity.BOTTOM).apply {
            bottomMargin = dp(56)
        }
        addView(miniCard, miniLp)

        // Fullscreen Viewport (FullscreenViewport.java parity)
        fullscreenViewport.apply {
            visibility = View.GONE
            onFillChanged = { filled ->
                fillScreen = filled
                prefs.edit().putBoolean(KEY_FILL, filled).apply()
            }
        }
        addView(fullscreenViewport, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        compactSurface.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (!isMinimized && !controllerWatchFallback()) {
                // keep overlay sized smoothly
            }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && controller != null && !isMinimized && !controller!!.watchFallback && !controller!!.isFullscreen) {
            val lp = compactSurface.layoutParams as? LinearLayout.LayoutParams
            val targetH = playerHeight()
            if (lp != null && lp.height != targetH) {
                lp.height = targetH
                compactSurface.layoutParams = lp
            }
        }
    }

    private fun controllerWatchFallback(): Boolean = controller?.watchFallback == true

    private fun playerHeight(): Int {
        val w = if (width > 0) width else resources.displayMetrics.widthPixels
        val h = if (height > 0) height else resources.displayMetrics.heightPixels
        return YoutoViewportMath.restingHeight(w, max(1, h - dp(56)), dp(220))
    }

    private fun injectSiteTabsSuppression() {
        browseWebView.evaluateJavascript(HIDE_SITE_TABS_JS, null)
    }

    private fun applyWatchPageStyling() {
        val ctrl = controller ?: return
        val wv = watchWebView ?: return
        wv.evaluateJavascript(buildWatchStyleJs(theme.dark, ctrl.watchFallback, isMinimized), null)
    }

    fun activeController(): YouTubeDualPlayerController? = controller

    fun rebindHost(
        newLifecycleOwner: LifecycleOwner?,
        newOnExitSpace: () -> Unit,
        newOnControllerChanged: (YouTubeDualPlayerController?) -> Unit
    ) {
        if (this.lifecycleOwner !== newLifecycleOwner) {
            embedPlayerView?.let { pv ->
                runCatching { this.lifecycleOwner?.lifecycle?.removeObserver(pv) }
                runCatching { newLifecycleOwner?.lifecycle?.addObserver(pv) }
            }
            this.lifecycleOwner = newLifecycleOwner
        }
        this.onExitSpace = newOnExitSpace
        this.onControllerChanged = newOnControllerChanged
        runCatching { browseWebView.onResume() }
        if (browseErrorOverlay.visibility != View.VISIBLE && browseWebView.visibility != View.VISIBLE) {
            browseWebView.visibility = View.VISIBLE
        }
        newOnControllerChanged(controller)
        syncSurfaceMode()
        syncControllerState()
    }

    fun onDetachedFromSpaceScreen() {
        activeDialog?.dismiss()
        activeDialog = null
        YouTubeSpacePipBridge.unregisterHandler(pipHostHandler)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        YouTubeSpacePipBridge.registerHandler(pipHostHandler)
        registerPipReceiverIfNeeded()
        registerNetworkRecoveryCallback()
    }

    override fun onDetachedFromWindow() {
        YouTubeSpacePipBridge.unregisterHandler(pipHostHandler)
        unregisterPipReceiver()
        unregisterNetworkRecoveryCallback()
        super.onDetachedFromWindow()
    }

    private fun registerPipReceiverIfNeeded() {
        if (pipReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction("ACTION_MEDIA_PLAY_PAUSE")
            addAction("ACTION_MEDIA_NEXT")
        }
        runCatching {
            ContextCompat.registerReceiver(context, pipActionReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            pipReceiverRegistered = true
        }
    }

    private fun unregisterPipReceiver() {
        if (!pipReceiverRegistered) return
        pipReceiverRegistered = false
        runCatching { context.unregisterReceiver(pipActionReceiver) }
    }

    private fun registerNetworkRecoveryCallback() {
        if (networkCallback != null || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                handler.post {
                    if (browseErrorOverlay.visibility == View.VISIBLE) {
                        browseClient?.retryLoad(browseWebView, resetCounters = true)
                    }
                    if (watchErrorOverlay.visibility == View.VISIBLE) {
                        watchClient?.retryLoad(watchWebView, resetCounters = true)
                    }
                }
            }
        }
        networkCallback = cb
        runCatching { cm.registerDefaultNetworkCallback(cb) }.onFailure {
            networkCallback = null
        }
    }

    private fun unregisterNetworkRecoveryCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    private fun buildPipSourceRect(): Rect? {
        val targetView = if (controller?.watchFallback == true) watchSurface else compactSurface
        if (!targetView.isShown) return null
        val rect = Rect()
        return if (targetView.getGlobalVisibleRect(rect) && !rect.isEmpty) rect else null
    }

    internal fun handleBrowseUrlUpdated(url: String) {
        currentBrowseUrl = url
        val sec = YouTubeLinks.sectionOf(url)
        val idx = when {
            YouTubeLinks.isShorts(url) -> 1
            sec == "home" -> 0
            sec == "shorts" -> 1
            sec == "subscriptions" -> 2
            sec == "you" -> 3
            else -> -1
        }
        browseNavBar.select(idx)
        injectSiteTabsSuppression()

        val inShorts = YouTubeLinks.isShorts(url)
        if (inShorts && !suppressMiniForShorts) {
            suppressMiniForShorts = true
            val ctrl = controller
            if (ctrl != null && isMinimized) {
                if (ctrl.isPlaying) {
                    wasPlayingBeforeShorts = true
                    ctrl.pausePlayback(byUser = false)
                } else {
                    wasPlayingBeforeShorts = false
                }
            }
            syncSurfaceMode()
        } else if (!inShorts && suppressMiniForShorts) {
            suppressMiniForShorts = false
            val ctrl = controller
            if (ctrl != null && isMinimized) {
                browseWebView.evaluateJavascript(YouTubeAdBlockWebViewFactory.shortPreparePauseScript(), null)
                if (wasPlayingBeforeShorts && !ctrl.isPlaying) {
                    wasPlayingBeforeShorts = false
                    ctrl.resumePlayback()
                } else {
                    wasPlayingBeforeShorts = false
                }
            }
            syncSurfaceMode()
        }
    }

    fun navigateBrowseSection(targetUrl: String) {
        val prevShorts = YouTubeLinks.isShorts(currentBrowseUrl)
        val section = YouTubeLinks.sectionOf(targetUrl)
        if (prevShorts && section != "shorts") {
            browseWebView.evaluateJavascript(YouTubeAdBlockWebViewFactory.shortPreparePauseScript(), null)
        }
        val script = YouTubeLinks.pivotScript(section)
        browseWebView.evaluateJavascript(script) { result ->
            if (result != "true") {
                browseClient?.updateTrackedUrl(targetUrl)
                browseWebView.loadUrl(targetUrl)
            } else {
                handleBrowseUrlUpdated(targetUrl)
            }
            if (section == "shorts") {
                handler.postDelayed({
                    browseWebView.evaluateJavascript(YouTubeAdBlockWebViewFactory.shortResumeScript(), null)
                }, 250L)
            }
        }
    }

    private fun handleHomeSwipeOut() {
        if (controller != null && !isMinimized) {
            minimizePlayer(true)
            return
        }
        closePlayer()
        onExitSpace()
    }

    fun handleBackPressed(): Boolean {
        val ctrl = controller
        if (ctrl?.isFullscreen == true) {
            ctrl.toggleFullscreen()
            return true
        }
        if (ctrl != null && !isMinimized) {
            minimizePlayer(true)
            return true
        }
        if (browseWebView.canGoBack()) {
            browseWebView.goBack()
            return true
        }
        closePlayer()
        return false
    }

    fun openVideo(watchUrl: String) {
        if (YouTubeLinks.isShorts(currentBrowseUrl)) {
            browseWebView.evaluateJavascript(YouTubeAdBlockWebViewFactory.shortPreparePauseScript(), null)
        }
        val existing = controller
        if (existing != null) {
            controls.startTrack()
            existing.openVideo(watchUrl, pushHistory = true)
            expandPlayer()
            return
        }

        val fresh = YouTubeDualPlayerController(
            context = context,
            initialWatchUrl = watchUrl,
            onCloseOverlay = { closePlayer() }
        )
        controller = fresh
        isMinimized = false
        inPipMode = false
        suppressMiniForShorts = false
        wasPlayingBeforeShorts = false
        lastSyncedVideoId = ""
        lastAutoAdvancedVideoId = ""
        watchErrorOverlay.render(null)

        val playerView = YouTubePlayerView(context).apply {
            enableAutomaticInitialization = false
        }
        lifecycleOwner?.lifecycle?.addObserver(playerView)
        embedPlayerView = playerView
        compactSurface.removeAllViews()
        compactSurface.addView(playerView, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        reparent(controls.transportOverlay(), compactSurface, -1, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        fresh.initializeEmbedPlayer(playerView)
        applySoundSetting(playerView, null)

        val watchWv = YouTubeAdBlockWebViewFactory.YouTubeSpaceWebView(context).apply {
            setBackgroundColor(theme.bg)
        }
        val client = YouTubeAdBlockWebViewFactory.configureWatchWebView(
            context = context,
            webView = watchWv,
            tabId = fresh.watchTabId,
            initialWatchUrl = fresh.watchUrl,
            currentVideoIdProvider = { fresh.videoId },
            isWatchBlockedProvider = { !fresh.watchFallback },
            onRelatedVideoRequested = { url -> openVideo(url) },
            onWatchUrlChanged = { url ->
                fresh.onWatchUrlUpdated(url)
                applyWatchPageStyling()
            },
            onPanelOpenChanged = { open -> fresh.onWatchPanelChanged(open) },
            onPageReady = {
                fresh.onWatchPageReady()
                applyWatchPageStyling()
            },
            onQueueChanged = { fresh.prefetchNextCandidate() },
            onLoadErrorStateChanged = { errState ->
                watchErrorOverlay.render(errState)
            }
        )
        watchClient = client
        watchWv.webChromeClient = object : android.webkit.WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress >= 15) {
                    applyWatchPageStyling()
                }
            }
        }
        fresh.attachWatchWebView(watchWv, client)
        watchWv.loadUrl(fresh.watchUrl)
        watchWebView = watchWv
        watchTouchHost.removeAllViews()
        watchTouchHost.addView(watchWv, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        controls.startTrack()
        shortcutOffsetPx = 0f
        renderShortcuts()
        expandPlayer()
        syncControllerState()
        onControllerChanged(fresh)
    }

    fun expandPlayer() {
        val ctrl = controller ?: return
        isMinimized = false
        suppressMiniForShorts = false
        wasPlayingBeforeShorts = false
        syncSurfaceMode()
        syncControllerState()
        if (ctrl.isPlaying) {
            browseWebView.evaluateJavascript(YouTubeAdBlockWebViewFactory.shortPreparePauseScript(), null)
        }
    }

    fun minimizePlayer(userTriggered: Boolean) {
        val ctrl = controller ?: return
        if (isMinimized) return
        if (ctrl.isFullscreen) {
            ctrl.toggleFullscreen()
        }
        isMinimized = true
        suppressMiniForShorts = YouTubeLinks.isShorts(currentBrowseUrl)
        wasPlayingBeforeShorts = false
        restoreDraggedWatchLayer(animated = false)
        syncSurfaceMode()
        syncControllerState()
        if (userTriggered && YouTubeLinks.isShorts(currentBrowseUrl) && !ctrl.isPlaying) {
            browseWebView.evaluateJavascript(YouTubeAdBlockWebViewFactory.shortResumeScript(), null)
        }
    }

    fun closePlayer() {
        activeDialog?.dismiss()
        activeDialog = null
        fullscreenWindow?.exit()
        fullscreenViewport.clearVideo()
        fullscreenViewport.visibility = View.GONE
        wasFullscreen = false
        inPipMode = false
        suppressMiniForShorts = false
        wasPlayingBeforeShorts = false

        val oldCtrl = controller
        controller = null
        isMinimized = false
        lastSyncedVideoId = ""
        lastAutoAdvancedVideoId = ""

        controls.release()
        controls.setOverlayEnabled(false)
        watchErrorOverlay.render(null)
        browseContainer.visibility = View.VISIBLE
        watchLayer.visibility = View.GONE
        miniCard.visibility = View.GONE
        browseNavBar.visibility = View.VISIBLE
        updateBrowseWebMargin(hasMini = false)

        embedPlayerView?.let { pv ->
            lifecycleOwner?.lifecycle?.removeObserver(pv)
            pv.release()
        }
        embedPlayerView = null
        compactSurface.removeAllViews()

        watchClient?.cancelPendingRetry()
        watchClient = null
        watchWebView?.let { wv ->
            wv.stopLoading()
            wv.destroy()
        }
        watchWebView = null
        watchTouchHost.removeAllViews()

        oldCtrl?.release()
        onControllerChanged(null)

        if (YouTubeLinks.isShorts(currentBrowseUrl)) {
            browseWebView.evaluateJavascript(YouTubeAdBlockWebViewFactory.shortResumeScript(), null)
        }
    }

    fun destroyAll() {
        handler.removeCallbacksAndMessages(null)
        shortcutAnim?.cancel()
        YouTubeSpacePipBridge.unregisterHandler(pipHostHandler)
        unregisterPipReceiver()
        unregisterNetworkRecoveryCallback()
        browseClient?.cancelPendingRetry()
        closePlayer()
        browseWebView.stopLoading()
        browseWebView.destroy()
    }

    private fun syncSurfaceMode() {
        val ctrl = controller
        if (ctrl == null) {
            browseContainer.visibility = View.VISIBLE
            watchLayer.visibility = View.GONE
            miniCard.visibility = View.GONE
            browseNavBar.visibility = View.VISIBLE
            updateBrowseWebMargin(hasMini = false)
            return
        }
        if (inPipMode) {
            if (wasFullscreen) {
                wasFullscreen = false
                fullscreenViewport.clearVideo()
                fullscreenViewport.visibility = View.GONE
                fullscreenWindow?.exit()
            }
            browseContainer.visibility = View.GONE
            miniCard.visibility = View.GONE
            header.visibility = View.GONE
            controls.visibility = View.GONE
            controls.setOverlayEnabled(false)
            controls.transportOverlay().visibility = View.GONE
            watchNav.visibility = View.GONE
            restrictionStrip.visibility = View.GONE
            watchLayer.visibility = View.VISIBLE
            expanded.visibility = View.VISIBLE
            if (!ctrl.watchFallback) {
                reparent(
                    compactSurface,
                    expanded,
                    1,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                )
                compactSurface.visibility = View.VISIBLE
                watchSurface.visibility = View.GONE
            } else {
                compactSurface.visibility = View.GONE
                watchSurface.visibility = View.VISIBLE
                (watchSurface.layoutParams as? LinearLayout.LayoutParams)?.let {
                    it.height = ViewGroup.LayoutParams.MATCH_PARENT
                    it.weight = 0f
                    watchSurface.layoutParams = it
                }
                applyWatchPageStyling()
            }
            return
        }

        // Restore non-PiP chrome sizing
        browseContainer.visibility = View.VISIBLE
        watchSurface.visibility = View.VISIBLE
        (watchSurface.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            if (lp.height != 0 || lp.weight != 1f) {
                lp.height = 0
                lp.weight = 1f
                watchSurface.layoutParams = lp
            }
        }
        watchNav.visibility = View.VISIBLE
        controls.visibility = View.VISIBLE

        val fullscreenNow = ctrl.isFullscreen
        if (fullscreenNow) {
            wasFullscreen = true
            fullscreenWindow?.enter()
            controls.setFullscreenControls(true)
            fullscreenViewport.setFillMode(fillScreen)
            miniCard.visibility = View.GONE
            watchLayer.visibility = View.GONE
            browseNavBar.visibility = View.GONE
            val customView = ctrl.fullscreenWebCustomView
            if (customView != null) {
                fullscreenViewport.showVideo(customView)
                controls.setOverlayEnabled(false)
            } else if (!ctrl.watchFallback) {
                reparent(controls.transportOverlay(), compactSurface, -1, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                fullscreenViewport.showVideo(compactSurface)
                compactSurface.visibility = View.VISIBLE
                controls.setOverlayEnabled(true)
                controls.transportOverlay().visibility = View.VISIBLE
            }
            fullscreenViewport.visibility = View.VISIBLE
            fullscreenViewport.bringToFront()
            return
        }

        if (wasFullscreen) {
            wasFullscreen = false
            fullscreenViewport.clearVideo()
            fullscreenViewport.visibility = View.GONE
            fullscreenWindow?.exit()
        }

        if (isMinimized) {
            val showMini = shouldShowMiniCard(
                hasController = true,
                isMinimized = true,
                isFullscreen = fullscreenNow,
                inPip = inPipMode,
                currentBrowseUrl = currentBrowseUrl
            )
            controls.setFullscreenControls(false)
            controls.setOverlayEnabled(false)
            controls.transportOverlay().visibility = View.GONE
            watchLayer.visibility = View.GONE
            browseNavBar.visibility = View.VISIBLE
            updateBrowseWebMargin(hasMini = showMini)

            if (!showMini) {
                miniCard.visibility = View.GONE
                return
            }

            if (!ctrl.watchFallback) {
                miniFallbackThumb.visibility = View.GONE
                reparent(compactSurface, miniThumbSlot, 0, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                compactSurface.visibility = View.VISIBLE
            } else {
                compactSurface.visibility = View.GONE
                miniFallbackThumb.visibility = View.VISIBLE
            }
            miniCard.visibility = View.VISIBLE
            miniCard.bringToFront()
            return
        }

        // Expanded mode
        miniCard.visibility = View.GONE
        browseNavBar.visibility = View.GONE
        updateBrowseWebMargin(hasMini = false)
        watchLayer.visibility = View.VISIBLE
        watchLayer.bringToFront()
        expanded.visibility = View.VISIBLE
        controls.setFullscreenControls(false)

        if (!ctrl.watchFallback) {
            reparent(compactSurface, expanded, 1, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, playerHeight()))
            reparent(controls.transportOverlay(), compactSurface, -1, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            compactSurface.visibility = View.VISIBLE
            controls.setOverlayEnabled(true)
            controls.transportOverlay().visibility = View.VISIBLE
        } else {
            compactSurface.visibility = View.GONE
            reparent(controls.transportOverlay(), watchSurface, -1, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, playerHeight(), Gravity.TOP))
            controls.setOverlayEnabled(false)
            controls.transportOverlay().visibility = View.GONE
        }
        renderShortcuts()
        applyWatchPageStyling()
    }

    private fun updateBrowseWebMargin(hasMini: Boolean) {
        val targetBottom = dp(computeBrowseBottomMarginDp(hasMini))
        val lp = browseWebView.layoutParams as? LayoutParams
        if (lp != null && lp.bottomMargin != targetBottom) {
            lp.bottomMargin = targetBottom
            browseWebView.layoutParams = lp
        }
        val errLp = browseErrorOverlay.layoutParams as? LayoutParams
        if (errLp != null && errLp.bottomMargin != targetBottom) {
            errLp.bottomMargin = targetBottom
            browseErrorOverlay.layoutParams = errLp
        }
    }

    internal fun browseBottomMarginPx(): Int =
        (browseWebView.layoutParams as? LayoutParams)?.bottomMargin ?: 0

    internal fun isMiniCardVisible(): Boolean = miniCard.visibility == View.VISIBLE

    internal fun isBrowseErrorVisible(): Boolean = browseErrorOverlay.visibility == View.VISIBLE

    fun syncControllerState() {
        val ctrl = controller ?: return

        if (ctrl.videoId != lastSyncedVideoId) {
            lastSyncedVideoId = ctrl.videoId
            lastAutoAdvancedVideoId = ""
            controls.startTrack()
            applySoundSetting(embedPlayerView, watchWebView)
        }

        // Detect mode changes (fullscreen <-> expanded <-> watchFallback)
        if (ctrl.isFullscreen != wasFullscreen) {
            syncSurfaceMode()
        } else if (!ctrl.isFullscreen && !isMinimized) {
            val embedCurrentlyInExpanded = compactSurface.parent == expanded
            if ((!ctrl.watchFallback && (!embedCurrentlyInExpanded || compactSurface.visibility != View.VISIBLE)) ||
                (ctrl.watchFallback && compactSurface.visibility == View.VISIBLE)
            ) {
                syncSurfaceMode()
            }
        }

        controls.setLoading(ctrl.isBuffering && !ctrl.watchFallback)
        val qLabel = PlayerQualityMapper.label(ctrl.currentQuality).let {
            if (it == "Auto") "Auto (360p)" else it
        }
        controls.setTopSettingLabels(qLabel, formatSpeed(ctrl.playbackSpeed))

        val isEnded = !ctrl.repeatEnabled &&
            !ctrl.isPlaying &&
            !ctrl.isBuffering &&
            ctrl.durationSeconds > 1.5f &&
            ctrl.currentSecond >= ctrl.durationSeconds - 0.8f
        controls.setEndScreenInteraction(isEnded)

        controls.update(
            isPlayingNow = ctrl.isPlaying,
            posSeconds = ctrl.currentSecond,
            durSeconds = ctrl.durationSeconds,
            canPrevious = ctrl.canGoPrevious,
            canNext = ctrl.suggestedNextUrl.isNotBlank(),
            bookmarked = isBookmarked(ctrl.watchUrl)
        )

        if (isEnded && autoNext && ctrl.suggestedNextUrl.isNotBlank() && lastAutoAdvancedVideoId != ctrl.videoId) {
            lastAutoAdvancedVideoId = ctrl.videoId
            ctrl.triggerNext()
        }

        val notice = ctrl.restrictionNotice
        if (!notice.isNullOrBlank()) {
            restrictionText.text = notice
            restrictionStrip.visibility = View.VISIBLE
            restrictionRetryBtn.visibility = if (ctrl.watchFallback) View.VISIBLE else View.GONE
        } else {
            restrictionStrip.visibility = View.GONE
        }

        if (ctrl.videoTitle != miniTitle.text.toString()) {
            miniTitle.text = ctrl.videoTitle
        }
        if (miniPlayingState != ctrl.isPlaying) {
            miniPlayingState = ctrl.isPlaying
            miniToggle.removeAllViews()
            miniToggle.addView(
                YoutoLineIcon(context, if (ctrl.isPlaying) "pause" else "play", -1, false),
                LayoutParams(dp(24), dp(24), Gravity.CENTER)
            )
            miniToggle.contentDescription = if (ctrl.isPlaying) "Pause video" else "Play video"
        }
    }

    private fun isBookmarked(url: String): Boolean {
        val set = prefs.getStringSet(KEY_BOOKMARKS, emptySet()) ?: emptySet()
        return set.contains(YouTubeLinks.watchAddress(url))
    }

    private fun toggleBookmark() {
        val ctrl = controller ?: return
        val key = YouTubeLinks.watchAddress(ctrl.watchUrl)
        val next = (prefs.getStringSet(KEY_BOOKMARKS, emptySet()) ?: emptySet()).toMutableSet()
        val added = if (next.contains(key)) {
            next.remove(key)
            false
        } else {
            next.add(key)
            true
        }
        prefs.edit().putStringSet(KEY_BOOKMARKS, next).apply()
        syncControllerState()
        Toast.makeText(context, if (added) "Saved bookmark" else "Removed bookmark", Toast.LENGTH_SHORT).show()
    }

    private fun toggleSound() {
        soundEnabled = !soundEnabled
        prefs.edit().putBoolean(KEY_SOUND, soundEnabled).apply()
        applySoundSetting(embedPlayerView, watchWebView)
    }

    private fun applySoundSetting(pv: YouTubePlayerView?, wv: WebView?) {
        pv?.getYouTubePlayerWhenReady(object : YouTubePlayerCallback {
            override fun onYouTubePlayer(youTubePlayer: YouTubePlayer) {
                if (soundEnabled) youTubePlayer.unMute() else youTubePlayer.mute()
            }
        })
        wv?.evaluateJavascript(
            "(function(){var v=document.querySelector('video');if(v)v.muted=${!soundEnabled};})();",
            null
        )
    }

    private fun openSettingsSheet() {
        val ctrl = controller ?: return
        val act = activity ?: return
        activeDialog?.dismiss()
        val availH = ((if (height > 0) height else resources.displayMetrics.heightPixels)) -
            (if (ctrl.isFullscreen) dp(48) else playerHeight() + dp(130))

        val qLabel = PlayerQualityMapper.label(ctrl.currentQuality).let {
            if (it == "Auto") "Auto (360p)" else it
        }
        val rows = listOf(
            YoutoBottomSheets.SettingsRowItem("fullscreen", "Screen \u00b7 ${if (fillScreen) "Fill" else "Fit"}") {
                fillScreen = !fillScreen
                prefs.edit().putBoolean(KEY_FILL, fillScreen).apply()
                fullscreenViewport.setFillMode(fillScreen)
            },
            YoutoBottomSheets.SettingsRowItem("pip", "Picture-in-picture") {
                if (ctrl.enterPip(act, buildPipSourceRect())) {
                    inPipMode = true
                    syncSurfaceMode()
                }
            },
            YoutoBottomSheets.SettingsRowItem("headphones", "Background play \u00b7 ${if (ctrl.backgroundListeningEnabled) "On" else "Off"}") {
                ctrl.toggleBackgroundListening()
                openSettingsSheet()
            },
            YoutoBottomSheets.SettingsRowItem("headphones", "Audio track") {
                openAudioTracksSheet()
            },
            YoutoBottomSheets.SettingsRowItem("captions", "Captions \u00b7 ${if (ctrl.captionsEnabled) "On" else "Off"}") {
                openCaptionsSheet()
            },
            YoutoBottomSheets.SettingsRowItem("repeat", "Repeat \u00b7 ${if (ctrl.repeatEnabled) "On" else "Off"}") {
                ctrl.toggleRepeat()
                openSettingsSheet()
            },
            YoutoBottomSheets.SettingsRowItem("history", "Timer") {
                openSleepTimerSheet()
            },
            YoutoBottomSheets.SettingsRowItem("sound", "Sound \u00b7 ${if (soundEnabled) "On" else "Off"}") {
                toggleSound()
                openSettingsSheet()
            },
            YoutoBottomSheets.SettingsRowItem("open", "Browser") {
                runCatching {
                    act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(ctrl.watchUrl)))
                }
            },
            YoutoBottomSheets.SettingsRowItem("settings", "Video quality \u00b7 $qLabel") {
                openQualitySheet()
            },
            YoutoBottomSheets.SettingsRowItem("play", "Speed \u00b7 ${formatSpeed(ctrl.playbackSpeed)}") {
                openSpeedSheet()
            },
            YoutoBottomSheets.SettingsRowItem("next", "Autoplay \u00b7 ${if (autoNext) "On" else "Off"}") {
                autoNext = !autoNext
                prefs.edit().putBoolean(KEY_AUTO_NEXT, autoNext).apply()
                openSettingsSheet()
            }
        )
        activeDialog = YoutoBottomSheets.showSettingsSheet(act, availH, rows)
    }

    private fun openQualitySheet() {
        val ctrl = controller ?: return
        val act = activity ?: return
        ctrl.refreshEmbedMetadata()
        val codes = PlayerQualityMapper.available(ctrl.availableQualities)
        val labels = codes.map { PlayerQualityMapper.label(it) }
        val selIdx = codes.indexOf(ctrl.currentQuality).let { if (it >= 0) it else 0 }
        activeDialog?.dismiss()
        activeDialog = YoutoBottomSheets.showOptionSheet(act, "Video quality", labels, selIdx, searchable = false) { idx ->
            codes.getOrNull(idx)?.let { chosen ->
                ctrl.setQuality(chosen)
            }
        }
    }

    private fun openSpeedSheet() {
        val ctrl = controller ?: return
        val act = activity ?: return
        val labels = listOf("0.5x", "0.75x", "1x", "1.25x", "1.5x", "1.75x", "2x")
        val values = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)
        val selIdx = values.indexOfFirst { abs(it - ctrl.playbackSpeed) < 0.05f }.let { if (it >= 0) it else 2 }
        activeDialog?.dismiss()
        activeDialog = YoutoBottomSheets.showOptionSheet(act, "Playback speed", labels, selIdx, searchable = false) { idx ->
            ctrl.setPlaybackRateValue(values[idx])
        }
    }

    private fun openCaptionsSheet() {
        val ctrl = controller ?: return
        val act = activity ?: return
        ctrl.loadCaptionTracks {
            if (ctrl.captionTracks.isEmpty()) {
                Toast.makeText(act, "No captions are available for this video.", Toast.LENGTH_SHORT).show()
                return@loadCaptionTracks
            }
            val labels = listOf("Off") + ctrl.captionTracks.map { t ->
                t.languageName + if (t.kind == "asr") " (auto-generated)" else ""
            }
            val values = listOf("off") + ctrl.captionTracks.map { t -> "language:${t.languageCode}|${t.kind}" }
            val selIdx = if (!ctrl.captionsEnabled) 0 else -1
            activeDialog?.dismiss()
            activeDialog = YoutoBottomSheets.showOptionSheet(act, "Captions", labels, selIdx, searchable = true) { idx ->
                ctrl.setCaptions(values[idx])
            }
        }
    }

    private fun openAudioTracksSheet() {
        val ctrl = controller ?: return
        val act = activity ?: return
        ctrl.loadAudioTracks {
            if (ctrl.audioTracks.isEmpty()) {
                Toast.makeText(act, "No alternate audio available for this video.", Toast.LENGTH_SHORT).show()
                return@loadAudioTracks
            }
            val labels = ctrl.audioTracks.map { it.name }
            val selIdx = ctrl.audioTracks.indexOfFirst { it.id == ctrl.activeAudioTrackId }
            activeDialog?.dismiss()
            activeDialog = YoutoBottomSheets.showOptionSheet(act, "Audio track", labels, selIdx, searchable = true) { idx ->
                ctrl.selectAudioTrack(ctrl.audioTracks[idx].id)
            }
        }
    }

    private fun openSleepTimerSheet() {
        val ctrl = controller ?: return
        val act = activity ?: return
        activeDialog?.dismiss()
        activeDialog = YoutoBottomSheets.showSleepTimerSheet(
            activity = act,
            hasActiveTimer = ctrl.sleepRemainingSeconds > 0,
            onStartMinutes = { mins -> ctrl.startSleepTimer(mins) },
            onCancelTimer = { ctrl.cancelSleepTimer() }
        )
    }

    // --- Drag-to-Minimize Surface (VideoOverlay.DragSurface 1:1 parity) ---
    private inner class DragSurface(context: Context) : FrameLayout(context) {
        private var collapsed = false
        private var swipeCandidate = false
        private var gestureX = 0f
        private var gestureY = 0f

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            val ctrl = controller
            if (ctrl != null && !isMinimized && !ctrl.isFullscreen && !ctrl.watchFallback) {
                val action = ev.actionMasked
                if (action == MotionEvent.ACTION_DOWN) {
                    collapsed = false
                    gestureX = ev.rawX
                    gestureY = ev.rawY
                    swipeCandidate = ev.y < height - dp(50)
                } else if (action == MotionEvent.ACTION_MOVE && swipeCandidate && ev.pointerCount == 1) {
                    val dx = ev.rawX - gestureX
                    val dy = ev.rawY - gestureY
                    if (!collapsed && dy > dp(12) && dy > abs(dx) * 1.5f) {
                        collapsed = true
                        val cancel = MotionEvent.obtain(ev)
                        cancel.action = MotionEvent.ACTION_CANCEL
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                    }
                    if (collapsed) {
                        dragWatchLayer(dy)
                        return true
                    }
                    if (abs(dx) > dp(20) || dy < -dp(20)) {
                        swipeCandidate = false
                    }
                } else if (collapsed && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_POINTER_DOWN)) {
                    val dy = ev.rawY - gestureY
                    collapsed = false
                    swipeCandidate = false
                    if (action == MotionEvent.ACTION_UP && dy > dp(80)) {
                        minimizePlayer(true)
                    } else {
                        restoreDraggedWatchLayer(animated = true)
                    }
                    return true
                }
                if (collapsed) return true
            }
            return super.dispatchTouchEvent(ev)
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            return if (isMinimized) true else super.onInterceptTouchEvent(ev)
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (!isMinimized) return super.onTouchEvent(ev)
            if (ev.actionMasked == MotionEvent.ACTION_UP) {
                expandPlayer()
            }
            return true
        }
    }

    private fun dragWatchLayer(dy: Float) {
        watchLayer.animate().cancel()
        watchSurface.animate().cancel()
        val rootH = if (height > 0) height else resources.displayMetrics.heightPixels
        val progress = min(1f, max(0f, dy) / max(dp(240).toFloat(), rootH * 0.65f))
        watchLayer.pivotX = watchLayer.width / 2f
        watchLayer.pivotY = 0f
        watchLayer.translationY = max(0f, dy)
        val scale = 1f - 0.25f * progress
        watchLayer.scaleX = scale
        watchLayer.scaleY = scale
        watchSurface.alpha = 1f - progress
        controls.setOverlayEnabled(false)
    }

    private fun restoreDraggedWatchLayer(animated: Boolean) {
        watchLayer.animate().cancel()
        watchSurface.animate().cancel()
        if (animated) {
            watchLayer.animate()
                .translationY(0f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(220L)
                .setInterpolator(DecelerateInterpolator())
                .start()
            watchSurface.animate().alpha(1f).setDuration(220L).start()
        } else {
            watchLayer.translationY = 0f
            watchLayer.scaleX = 1f
            watchLayer.scaleY = 1f
            watchSurface.alpha = 1f
        }
        val ctrl = controller
        controls.setOverlayEnabled(ctrl != null && !ctrl.watchFallback && !isMinimized)
    }

    // --- Watch Scroll Coordinator (48dp shortcut strip collapse + watchNav capsule) ---
    private inner class WatchScrollHost(context: Context) : FrameLayout(context) {
        private var tracking = false
        private var lastY = 0f
        private var lastX = 0f

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (watchNav.isShown) {
                watchNav.observe(ev)
            }
            val action = ev.actionMasked
            if (action == MotionEvent.ACTION_DOWN) {
                shortcutAnim?.cancel()
                tracking = true
                lastX = ev.rawX
                lastY = ev.rawY
            } else if (action == MotionEvent.ACTION_MOVE && tracking && ev.pointerCount == 1) {
                val dy = ev.rawY - lastY
                val dx = ev.rawX - lastX
                lastX = ev.rawX
                lastY = ev.rawY
                if (abs(dy) > touchSlop * 0.25f && abs(dy) > abs(dx)) {
                    val maxOffset = dp(48).toFloat()
                    shortcutOffsetPx = max(0f, min(maxOffset, shortcutOffsetPx - dy))
                    renderShortcuts()
                }
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (tracking) {
                    tracking = false
                    settleShortcuts()
                }
            }
            return super.dispatchTouchEvent(ev)
        }
    }

    private fun renderShortcuts() {
        val barH = dp(48)
        val off = shortcutOffsetPx.roundToInt().coerceIn(0, barH)
        val lp = controls.layoutParams
        if (lp != null && lp.height != barH - off) {
            lp.height = barH - off
            controls.layoutParams = lp
        }
        controls.shortcutRowView().translationY = -off.toFloat()
        controls.alpha = 1f - (off.toFloat() / barH.toFloat())
    }

    private fun settleShortcuts() {
        val barH = dp(48).toFloat()
        val target = if (shortcutOffsetPx > barH * 0.5f) barH else 0f
        if (abs(target - shortcutOffsetPx) < 1f) {
            shortcutOffsetPx = target
            renderShortcuts()
            return
        }
        shortcutAnim?.cancel()
        shortcutAnim = ValueAnimator.ofFloat(shortcutOffsetPx, target).apply {
            duration = 160L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                shortcutOffsetPx = it.animatedValue as Float
                renderShortcuts()
            }
            start()
        }
    }

    private fun reparent(child: View, newParent: ViewGroup, index: Int, lp: ViewGroup.LayoutParams) {
        val curParent = child.parent as? ViewGroup
        if (curParent == newParent) {
            if (child.layoutParams?.width != lp.width || child.layoutParams?.height != lp.height) {
                child.layoutParams = lp
            }
            return
        }
        curParent?.removeView(child)
        val safeIdx = if (index < 0 || index > newParent.childCount) newParent.childCount else index
        newParent.addView(child, safeIdx, lp)
    }

    private fun formatSpeed(speed: Float): String {
        return if (speed == 1f) "1x" else "${speed.toString().trimEnd('0').trimEnd('.')}x"
    }

    private fun dp(value: Int): Int = YoutoTheme.dp(context, value)

    /** Dark Youto-styled retry & loading overlay hiding raw Chromium error screens. */
    private inner class YoutoErrorOverlay(
        onRetryClick: () -> Unit
    ) : FrameLayout(context) {
        private val column = LinearLayout(context)
        private val progress = ProgressBar(context)
        private val titleText = TextView(context)
        private val detailText = TextView(context)
        private val retryBtn = TextView(context)

        init {
            setBackgroundColor(theme.bg)
            visibility = View.GONE
            isClickable = true
            isFocusable = true

            column.orientation = LinearLayout.VERTICAL
            column.gravity = Gravity.CENTER
            column.setPadding(dp(28), dp(24), dp(28), dp(24))

            progress.isIndeterminate = true
            val spinnerLp = LinearLayout.LayoutParams(dp(28), dp(28)).apply {
                bottomMargin = dp(12)
            }
            column.addView(progress, spinnerLp)

            titleText.apply {
                setTextColor(theme.fg)
                textSize = 15f
                gravity = Gravity.CENTER
                maxLines = 2
            }
            column.addView(titleText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            detailText.apply {
                setTextColor(theme.muted)
                textSize = 12f
                gravity = Gravity.CENTER
                maxLines = 2
                setPadding(0, dp(6), 0, dp(16))
            }
            column.addView(detailText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            retryBtn.apply {
                text = "Retry"
                setTextColor(if (theme.dark) -1 else -16777216)
                textSize = 13f
                setPadding(dp(22), dp(10), dp(22), dp(10))
                background = GradientDrawable().apply {
                    setColor(theme.card)
                    cornerRadius = dp(20).toFloat()
                    setStroke(dp(1), theme.border)
                }
                setOnClickListener { onRetryClick() }
            }
            column.addView(retryBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            addView(column, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }

        fun render(state: YouTubeLoadErrorState?) {
            if (state == null) {
                visibility = View.GONE
                return
            }
            visibility = View.VISIBLE
            bringToFront()
            if (state.isRetrying) {
                progress.visibility = View.VISIBLE
                titleText.text = "Connecting..."
                detailText.visibility = View.GONE
                retryBtn.visibility = View.GONE
            } else {
                progress.visibility = View.GONE
                titleText.text = state.reason.ifBlank { "Couldn't open this page" }
                detailText.text = if (state.isOffline) "Turn on Wi-Fi or mobile data" else "Check your network or try again"
                detailText.visibility = View.VISIBLE
                retryBtn.visibility = View.VISIBLE
            }
        }
    }
}
