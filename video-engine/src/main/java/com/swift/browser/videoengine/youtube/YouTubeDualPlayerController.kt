package com.swift.browser.videoengine.youtube

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.pierfrancescosoffritti.androidyoutubeplayer.core.player.PlayerConstants
import com.pierfrancescosoffritti.androidyoutubeplayer.core.player.YouTubePlayer
import com.pierfrancescosoffritti.androidyoutubeplayer.core.player.listeners.AbstractYouTubePlayerListener
import com.pierfrancescosoffritti.androidyoutubeplayer.core.player.listeners.FullscreenListener
import com.pierfrancescosoffritti.androidyoutubeplayer.core.player.views.YouTubePlayerView
import com.swift.browser.adblockrustengine.webview.AdBlockWebViewHook
import com.swift.browser.audioengine.WebMediaPlaybackController
import com.swift.browser.cookieengine.CookieEngineApi
import com.swift.browser.videoengine.R
import com.swift.browser.videoengine.pip.PictureInPictureManager
import kotlinx.coroutines.delay
import org.json.JSONObject
import org.json.JSONTokener
import java.util.Locale
import java.util.UUID
import kotlin.math.min

/**
 * Port of Youto's `WatchRecovery`: detects silent stalls on Watch PlaybackWebView
 * so the controller can trigger a single clean reload without getting stuck.
 */
class WatchRecovery {
    private var video: String? = null
    private var actionVersion: Int = 0
    private var previousSecond: Float = -1f
    private var advanced: Boolean = false

    fun begin(videoId: String, action: Int) {
        video = videoId
        actionVersion = action
        previousSecond = -1f
        advanced = false
    }

    fun observe(videoId: String, isPlaying: Boolean, second: Float) {
        if (videoId == video && !advanced && isPlaying && second.isFinite()) {
            val prev = previousSecond
            if (prev >= 0f && second > prev + 0.08f && (second - prev) < 3.0f) {
                advanced = true
            } else if (prev < 0f || second < prev || (second - prev) >= 3.0f) {
                previousSecond = second
            }
        }
    }

    fun take(videoId: String, action: Int, shouldRetry: Boolean): Boolean {
        if (videoId == video && action == actionVersion) {
            video = null
            return shouldRetry && !advanced
        }
        return false
    }
}

/** Port of Youto's `StartupRecovery`: staged watchdog deciding play/reload/fallback. */
object StartupRecovery {
    enum class Step { WAIT, PLAY, RELOAD, OFFER_RETRY }

    fun resumeAt(second: Float, duration: Float, ended: Boolean): Float {
        if (ended || !second.isFinite() || second <= 0f) return 0f
        if (!duration.isFinite() || duration <= 0f || second < duration - min(2.0f, duration / 10.0f)) {
            return second
        }
        return 0f
    }

    fun step(
        elapsedSeconds: Int,
        ready: Boolean,
        buffering: Boolean,
        hasDuration: Boolean,
        waitingToPlay: Boolean,
        sameAction: Boolean
    ): Step {
        if (!waitingToPlay || !sameAction || !ready) return Step.WAIT
        if (elapsedSeconds >= 30) return Step.OFFER_RETRY
        if (buffering) return Step.WAIT
        if (elapsedSeconds >= 14 && !hasDuration) return Step.RELOAD
        return Step.PLAY
    }
}

/**
 * Dual-player state machine and Compose controller matching Youto's `VideoOverlay.java`:
 * - Primary: Real `YouTubePlayerView` (`/embed/<videoId>` + `YouTubePlayerSettingsBridge`)
 * - Automatic Fallback: Watch `PlaybackWebView` (`https://m.youtube.com/watch?v=...`)
 * - ReferencePlayerControls-style controls: Play/Pause, Seekbar, 10s Rewind/Forward,
 *   Previous/Next, Quality, Speed, Captions, Audio Track, Repeat, Sleep Timer,
 *   Background Listening, Fullscreen, PiP, and Mini-Player.
 */
@Stable
class YouTubeDualPlayerController(
    private val context: Context,
    initialWatchUrl: String,
    private val onCloseOverlay: () -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private val watchRecovery = WatchRecovery()
    private val pipManager = PictureInPictureManager(context)
    private var settingsBridge: YouTubePlayerSettingsBridge? = null
    private var watchWebViewClient: YouTubeAdBlockWebViewFactory.AdBlockedYouTubeWebViewClient? = null
    private var actionVersion = 0
    private var watchdogToken = 0
    private var retryActionVersion = -1
    private var playbackStarted = false
    private var customFullscreenExit: (() -> Unit)? = null

    val embedTabId: String = "yt_embed_${UUID.randomUUID().toString().take(8)}"
    val watchTabId: String = "yt_watch_${UUID.randomUUID().toString().take(8)}"

    var watchUrl by mutableStateOf(YouTubeLinks.watchAddress(initialWatchUrl).ifBlank { initialWatchUrl })
        private set
    var videoId by mutableStateOf(YouTubeLinks.videoId(initialWatchUrl).orEmpty())
        private set
    var videoTitle by mutableStateOf("YouTube Video")
        private set
    var watchFallback by mutableStateOf(false)
        private set
    var isPlaying by mutableStateOf(true)
        private set
    var isBuffering by mutableStateOf(true)
        private set
    var currentSecond by mutableFloatStateOf(0f)
        private set
    var durationSeconds by mutableFloatStateOf(0f)
        private set
    var repeatEnabled by mutableStateOf(false)
        private set
    var captionsEnabled by mutableStateOf(false)
        private set
    var backgroundListeningEnabled by mutableStateOf(true)
        private set
    var playbackSpeed by mutableFloatStateOf(1f)
        private set
    var currentQuality by mutableStateOf("auto")
        private set
    var availableQualities by mutableStateOf(listOf("auto", "hd1080", "hd720", "large", "medium", "small"))
        private set
    var audioTracks by mutableStateOf<List<YouTubePlayerSettingsBridge.AudioTrackOption>>(emptyList())
        private set
    var activeAudioTrackId by mutableStateOf("")
        private set
    var captionTracks by mutableStateOf<List<YouTubePlayerSettingsBridge.CaptionTrackOption>>(emptyList())
        private set
    var sleepRemainingSeconds by mutableIntStateOf(0)
        private set
    var isFullscreen by mutableStateOf(false)
        private set
    var fullscreenWebCustomView by mutableStateOf<View?>(null)
        private set
    var restrictionNotice by mutableStateOf<String?>(null)
        private set
    var isControlsVisible by mutableStateOf(true)
    var isWatchPanelOpen by mutableStateOf(false)
        private set
    var canGoPrevious by mutableStateOf(false)
        private set
    var suggestedNextUrl by mutableStateOf("")
        private set

    private val previousHistory = ArrayDeque<String>()
    private var sleepDeadlineElapsedMs: Long = 0L

    internal var embedPlayerView: YouTubePlayerView? = null
    internal var embedPlayer: YouTubePlayer? = null
    internal var embedInnerWebView: WebView? = null
    internal var watchWebView: WebView? = null
    private var embedReady = false
    private var embedInitialized = false
    private var lastServiceDispatchedPlaying: Boolean? = null
    private var lastServiceDispatchedTabId: String? = null

    fun openVideo(nextUrl: String, pushHistory: Boolean = true) {
        val normalized = YouTubeLinks.watchAddress(nextUrl).ifBlank { nextUrl }
        val nextId = YouTubeLinks.videoId(normalized).orEmpty()
        if (nextId.isBlank()) return

        if (pushHistory && watchUrl.isNotBlank() && videoId.isNotBlank() && videoId != nextId) {
            if (previousHistory.size >= 30) previousHistory.removeFirst()
            previousHistory.addLast(watchUrl)
        }
        canGoPrevious = previousHistory.isNotEmpty()
        actionVersion++
        watchdogToken++
        playbackStarted = false
        retryActionVersion = -1
        restrictionNotice = null
        watchUrl = normalized
        videoId = nextId
        videoTitle = "YouTube Video"
        currentSecond = 0f
        durationSeconds = 0f
        suggestedNextUrl = ""
        isPlaying = true
        isBuffering = true
        watchFallback = false
        audioTracks = emptyList()
        captionTracks = emptyList()

        runCatching { AdBlockWebViewHook.updateTabUrl(embedTabId, "https://www.youtube.com/embed/$nextId") }
        watchWebViewClient?.updateTrackedUrl(normalized)

        val player = embedPlayer
        if (embedReady && player != null) {
            player.loadVideo(nextId, 0f)
            scheduleStartupWatchdog(nextId, actionVersion)
        }
        val watchWv = watchWebView
        if (watchWv != null) {
            YouTubeAdBlockWebViewFactory.syncWatchPlayerBlocking(watchWv, blocked = true)
            watchWv.loadUrl(normalized)
        }
        syncBackgroundMediaState(playing = true)
    }

    fun initializeEmbedPlayer(view: YouTubePlayerView) {
        if (embedInitialized && embedPlayerView === view) return
        embedPlayerView = view
        embedInitialized = true
        embedReady = false

        runCatching { view.enableBackgroundPlayback(backgroundListeningEnabled) }

        val bridge = YouTubePlayerSettingsBridge(context).also {
            settingsBridge?.release()
            settingsBridge = it
        }
        bridge.install(view, embedTabId)
        val innerWv = bridge.attachedWebView()
        embedInnerWebView = innerWv
        if (innerWv != null) {
            runCatching { CookieEngineApi.getInstance(context).setupNormalCookies(innerWv) }
            runCatching { WebMediaPlaybackController.registerWebView(embedTabId, innerWv) }
        }
        runCatching {
            WebMediaPlaybackController.registerCommandDelegate(embedTabId, buildCommandDelegate(embedTabId))
        }

        view.addFullscreenListener(object : FullscreenListener {
            override fun onEnterFullscreen(fullscreenView: View, exitFullscreen: () -> Unit) {
                customFullscreenExit = exitFullscreen
                fullscreenWebCustomView = fullscreenView
                isFullscreen = true
            }

            override fun onExitFullscreen() {
                fullscreenWebCustomView = null
                customFullscreenExit = null
                isFullscreen = false
            }
        })

        view.initialize(
            youTubePlayerListener = object : AbstractYouTubePlayerListener() {
                override fun onReady(youTubePlayer: YouTubePlayer) {
                    embedPlayer = youTubePlayer
                    embedReady = true
                    if (videoId.isNotBlank()) {
                        val startAt = StartupRecovery.resumeAt(currentSecond, durationSeconds, false)
                        if (isPlaying) {
                            youTubePlayer.loadVideo(videoId, startAt)
                        } else {
                            youTubePlayer.cueVideo(videoId, startAt)
                        }
                        if (playbackSpeed != 1f) {
                            youTubePlayer.setPlaybackRate(playbackRateFromFloat(playbackSpeed))
                        }
                        if (repeatEnabled) youTubePlayer.setLoop(true)
                        scheduleStartupWatchdog(videoId, actionVersion)
                        refreshEmbedMetadata()
                    }
                }

                override fun onStateChange(youTubePlayer: YouTubePlayer, state: PlayerConstants.PlayerState) {
                    if (watchFallback) return
                    when (state) {
                        PlayerConstants.PlayerState.PLAYING -> {
                            playbackStarted = true
                            watchdogToken++
                            isBuffering = false
                            isPlaying = true
                            restrictionNotice = null
                            syncBackgroundMediaState(playing = true)
                            refreshEmbedMetadata()
                        }
                        PlayerConstants.PlayerState.BUFFERING -> {
                            isBuffering = true
                        }
                        PlayerConstants.PlayerState.PAUSED -> {
                            isBuffering = false
                            isPlaying = false
                            syncBackgroundMediaState(playing = false, pausedByUser = true)
                        }
                        PlayerConstants.PlayerState.ENDED -> {
                            isBuffering = false
                            isPlaying = false
                            if (repeatEnabled) {
                                youTubePlayer.seekTo(0f)
                                youTubePlayer.play()
                            } else {
                                triggerNext()
                            }
                        }
                        else -> Unit
                    }
                }

                override fun onCurrentSecond(youTubePlayer: YouTubePlayer, second: Float) {
                    if (!watchFallback) {
                        if (second > currentSecond + 0.08f) playbackStarted = true
                        currentSecond = second
                        WebMediaPlaybackController.updatePlaybackPosition(
                            tabId = embedTabId,
                            posMs = (second * 1000f).toLong().coerceAtLeast(0L),
                            durMs = (durationSeconds * 1000f).toLong().coerceAtLeast(0L)
                        )
                    }
                }

                override fun onVideoDuration(youTubePlayer: YouTubePlayer, duration: Float) {
                    if (duration > 0f) durationSeconds = duration
                }

                override fun onError(youTubePlayer: YouTubePlayer, error: PlayerConstants.PlayerError) {
                    isBuffering = false
                    handleEmbedFailure(error.name, videoId, actionVersion)
                }
            },
            handleNetworkEvents = false,
            playerOptions = YouTubePlayerSettingsBridge.buildIFrameOptions(context)
        )
    }

    fun attachWatchWebView(webView: WebView, client: YouTubeAdBlockWebViewFactory.AdBlockedYouTubeWebViewClient) {
        watchWebView = webView
        watchWebViewClient = client
        runCatching {
            WebMediaPlaybackController.registerCommandDelegate(watchTabId, buildCommandDelegate(watchTabId))
        }
    }

    private fun scheduleStartupWatchdog(targetVideoId: String, expectedAction: Int) {
        val token = ++watchdogToken
        val delays = intArrayOf(6, 14, 30)
        delays.forEach { sec ->
            handler.postDelayed({
                if (token != watchdogToken || expectedAction != actionVersion || targetVideoId != videoId || watchFallback) {
                    return@postDelayed
                }
                val step = StartupRecovery.step(
                    elapsedSeconds = sec,
                    ready = embedReady && embedPlayer != null,
                    buffering = isBuffering,
                    hasDuration = durationSeconds > 0f,
                    waitingToPlay = isPlaying && !playbackStarted,
                    sameAction = expectedAction == actionVersion && targetVideoId == videoId
                )
                when (step) {
                    StartupRecovery.Step.WAIT -> Unit
                    StartupRecovery.Step.PLAY -> embedPlayer?.play()
                    StartupRecovery.Step.RELOAD -> {
                        if (retryActionVersion != expectedAction) {
                            retryActionVersion = expectedAction
                            embedPlayer?.loadVideo(targetVideoId, currentSecond)
                        }
                    }
                    StartupRecovery.Step.OFFER_RETRY -> {
                        handleEmbedFailure("timeout", targetVideoId, expectedAction)
                    }
                }
            }, sec * 1000L)
        }
    }

    fun handleEmbedFailure(errorCode: String, expectedVideoId: String = videoId, expectedAction: Int = actionVersion) {
        if (watchFallback || expectedVideoId != videoId || expectedAction != actionVersion) return
        if (errorCode == "VIDEO_NOT_PLAYABLE_IN_EMBEDDED_PLAYER") {
            restrictionNotice = "Embed disabled by owner — switched to Watch Player"
            switchToWatchFallback(autoSwitch = true)
            return
        }
        if ((errorCode == "UNKNOWN" || errorCode == "HTML_5_PLAYER" || errorCode == "timeout") &&
            retryActionVersion != actionVersion
        ) {
            retryActionVersion = actionVersion
            embedPlayer?.loadVideo(videoId, currentSecond)
            return
        }
        restrictionNotice = "Switched to Watch Player ($errorCode)"
        switchToWatchFallback(autoSwitch = true)
    }

    fun switchToWatchFallback(autoSwitch: Boolean = false) {
        watchFallback = true
        isBuffering = false
        embedPlayer?.pause()
        val wv = watchWebView ?: return
        YouTubeAdBlockWebViewFactory.syncWatchPlayerBlocking(wv, blocked = false)
        val vid = videoId
        val targetAction = ++actionVersion
        val resumeSec = currentSecond
        watchRecovery.begin(vid, targetAction)

        wv.evaluateJavascript(
            "(function(){var v=document.querySelector('video');if(!v)return;v.muted=false;if($resumeSec>1&&Math.abs(v.currentTime-$resumeSec)>2){try{v.currentTime=$resumeSec;}catch(_){}}v.playbackRate=$playbackSpeed;var p=v.play();if(p&&p.catch)p.catch(function(){});})();",
            null
        )

        handler.postDelayed({
            if (watchFallback && targetAction == actionVersion && vid == videoId && isPlaying) {
                wv.evaluateJavascript(
                    "(function(){var v=document.querySelector('video');return !v||(!v.ended&&!v.seeking&&(v.paused||v.readyState===0||!!v.error));})()"
                ) { raw ->
                    if (watchRecovery.take(vid, targetAction, raw == "true")) {
                        wv.loadUrl(watchUrl)
                    }
                }
            }
        }, 10_000L)

        if (!autoSwitch) restrictionNotice = null
        syncBackgroundMediaState(playing = true)
    }

    fun switchBackToEmbed() {
        watchFallback = false
        restrictionNotice = null
        YouTubeAdBlockWebViewFactory.syncWatchPlayerBlocking(watchWebView, blocked = true)
        val player = embedPlayer
        if (embedReady && player != null && videoId.isNotBlank()) {
            player.loadVideo(videoId, currentSecond)
            isPlaying = true
            scheduleStartupWatchdog(videoId, actionVersion)
        }
        syncBackgroundMediaState(playing = true)
    }

    fun togglePlayPause() {
        if (isPlaying) {
            pausePlayback(byUser = true)
        } else {
            resumePlayback()
        }
    }

    fun pausePlayback(byUser: Boolean = true) {
        if (watchFallback) {
            watchWebView?.evaluateJavascript(
                "(function(){var v=document.querySelector('video');if(v&&!v.paused)v.pause();})();",
                null
            )
        } else {
            embedPlayer?.pause()
        }
        isPlaying = false
        syncBackgroundMediaState(playing = false, pausedByUser = byUser)
    }

    fun resumePlayback() {
        if (watchFallback) {
            watchWebView?.evaluateJavascript(
                "(function(){var v=document.querySelector('video');if(!v)return;v.muted=false;var p=v.play();if(p&&p.catch)p.catch(function(){});})();",
                null
            )
        } else {
            embedPlayer?.play()
        }
        isPlaying = true
        syncBackgroundMediaState(playing = true, pausedByUser = false)
    }

    private fun buildCommandDelegate(ownerTabId: String): WebMediaPlaybackController.PlaybackCommandDelegate {
        return object : WebMediaPlaybackController.PlaybackCommandDelegate {
            override fun onPlaybackCommand(tabId: String, command: String, valueMs: Long): Boolean {
                if (tabId != ownerTabId) return false
                when (command) {
                    "PLAY" -> {
                        resumePlayback()
                        return true
                    }
                    "PAUSE", "PAUSE_SWITCH" -> {
                        pausePlayback(byUser = true)
                        return true
                    }
                    "PAUSE_FOCUS" -> {
                        pausePlayback(byUser = false)
                        return true
                    }
                    "STOP" -> {
                        pausePlayback(byUser = true)
                        return true
                    }
                    "SEEK" -> {
                        seekTo(valueMs.toFloat() / 1000f)
                        syncBackgroundMediaState(playing = isPlaying, pausedByUser = !isPlaying)
                        return true
                    }
                    "SEEK_DELTA" -> {
                        seekBy(valueMs.toFloat() / 1000f)
                        syncBackgroundMediaState(playing = isPlaying, pausedByUser = !isPlaying)
                        return true
                    }
                    "NEXT" -> {
                        if (suggestedNextUrl.isNotBlank()) {
                            triggerNext()
                        } else {
                            seekBy(10f)
                        }
                        return true
                    }
                    "PREVIOUS" -> {
                        if (canGoPrevious) {
                            previous()
                        } else {
                            seekBy(-10f)
                        }
                        return true
                    }
                    else -> return false
                }
            }
        }
    }

    fun seekTo(seconds: Float) {
        val clamped = seconds.coerceAtLeast(0f)
        currentSecond = clamped
        if (watchFallback) {
            watchWebView?.evaluateJavascript(
                "var v=document.querySelector('video');if(v&&isFinite(v.duration))v.currentTime=Math.max(0,Math.min(v.duration,$clamped));",
                null
            )
        } else {
            embedPlayer?.seekTo(clamped)
        }
    }

    fun seekBy(deltaSeconds: Float) {
        val maxDur = if (durationSeconds > 0f) durationSeconds else Float.MAX_VALUE
        seekTo((currentSecond + deltaSeconds).coerceIn(0f, maxDur))
    }

    fun previous() {
        val prevUrl = if (previousHistory.isNotEmpty()) previousHistory.removeLast() else return
        canGoPrevious = previousHistory.isNotEmpty()
        openVideo(prevUrl, pushHistory = false)
    }

    fun triggerNext() {
        val cachedNext = suggestedNextUrl
        if (cachedNext.isNotBlank() && YouTubeLinks.videoId(cachedNext) != null) {
            openVideo(cachedNext, pushHistory = true)
            return
        }
        val wv = watchWebView ?: return
        val nextJs = YouTubeAdBlockWebViewFactory.readAsset(context, "next-video.js")
        if (nextJs.isBlank()) return
        wv.evaluateJavascript(buildNextVideoScript(nextJs, watchUrl, videoId)) { raw ->
            val cleaned = raw?.trim()?.trim('"')?.replace("\\/", "/")
            if (!cleaned.isNullOrBlank() && cleaned != "null" && YouTubeLinks.videoId(cleaned) != null) {
                suggestedNextUrl = cleaned
                openVideo(cleaned, pushHistory = true)
            }
        }
    }

    fun prefetchNextCandidate() {
        val wv = watchWebView ?: return
        val nextJs = YouTubeAdBlockWebViewFactory.readAsset(context, "next-video.js")
        if (nextJs.isBlank()) return
        wv.evaluateJavascript(buildNextVideoScript(nextJs, watchUrl, videoId)) { raw ->
            val cleaned = raw?.trim()?.trim('"')?.replace("\\/", "/")
            if (!cleaned.isNullOrBlank() && cleaned != "null" && YouTubeLinks.videoId(cleaned) != null) {
                suggestedNextUrl = cleaned
            }
        }
    }

    fun pollWatchPlaybackIfActive() {
        if (!watchFallback) return
        val wv = watchWebView ?: return
        wv.evaluateJavascript(
            "(function(){var v=document.querySelector('video');if(!v)return null;return JSON.stringify({p:!v.paused,t:Number(v.currentTime||0),d:Number(v.duration||0),ended:!!v.ended,title:(document.title||'').replace(/\\s*-\\s*YouTube$/i,'')});})()"
        ) { raw ->
            if (raw.isNullOrBlank() || raw == "null") return@evaluateJavascript
            runCatching {
                val parsed = JSONTokener(raw).nextValue()
                val obj = when (parsed) {
                    is JSONObject -> parsed
                    is String -> JSONObject(parsed)
                    else -> null
                } ?: return@evaluateJavascript
                val dur = obj.optDouble("d", 0.0).toFloat()
                if (dur > 0f && dur.isFinite()) durationSeconds = dur
                val playingNow = obj.optBoolean("p", false)
                val sec = obj.optDouble("t", 0.0).toFloat()
                val ended = obj.optBoolean("ended", false)
                val title = obj.optString("title").trim()
                if (title.isNotBlank()) videoTitle = title
                if (sec.isFinite()) {
                    currentSecond = sec
                    watchRecovery.observe(videoId, playingNow, sec)
                    WebMediaPlaybackController.updatePlaybackPosition(
                        tabId = watchTabId,
                        posMs = (sec * 1000f).toLong().coerceAtLeast(0L),
                        durMs = (dur * 1000f).toLong().coerceAtLeast(0L)
                    )
                }
                isPlaying = playingNow
                if (ended) {
                    if (repeatEnabled) {
                        seekTo(0f)
                        togglePlayPause()
                    } else {
                        triggerNext()
                    }
                }
            }
        }
    }

    fun refreshEmbedMetadata() {
        settingsBridge?.request("read", videoId) { json -> applySettingsReply(json) }
    }

    fun setQuality(quality: String) {
        currentQuality = quality
        settingsBridge?.request("quality", videoId, quality) { json -> applySettingsReply(json) }
    }

    fun setPlaybackRateValue(speed: Float) {
        playbackSpeed = speed
        if (watchFallback) {
            watchWebView?.evaluateJavascript(
                "document.querySelectorAll('video').forEach(function(v){v.playbackRate=$speed;});",
                null
            )
        } else {
            embedPlayer?.setPlaybackRate(playbackRateFromFloat(speed))
        }
    }

    fun toggleRepeat() {
        repeatEnabled = !repeatEnabled
        embedPlayer?.setLoop(repeatEnabled)
    }

    fun loadCaptionTracks(onLoaded: () -> Unit = {}) {
        settingsBridge?.request("captions-list", videoId) { json ->
            val arr = json.optJSONArray("captionTracks")
            if (arr != null) {
                val parsed = ArrayList<YouTubePlayerSettingsBridge.CaptionTrackOption>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val code = obj.optString("languageCode")
                    if (code.isNotBlank()) {
                        parsed.add(
                            YouTubePlayerSettingsBridge.CaptionTrackOption(
                                languageCode = code,
                                languageName = obj.optString("languageName", code),
                                kind = obj.optString("kind", "")
                            )
                        )
                    }
                }
                captionTracks = parsed
            }
            onLoaded()
        }
    }

    fun setCaptions(value: String) {
        settingsBridge?.request("captions", videoId, value) { json ->
            applySettingsReply(json)
            if (value == "off") captionsEnabled = false
            else if (json.optBoolean("success", false)) captionsEnabled = true
        }
    }

    fun loadAudioTracks(onLoaded: () -> Unit = {}) {
        settingsBridge?.request("audio-list", videoId) { json ->
            val arr = json.optJSONArray("audioTracks")
            if (arr != null) {
                val parsed = ArrayList<YouTubePlayerSettingsBridge.AudioTrackOption>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id")
                    if (id.isNotBlank()) {
                        parsed.add(
                            YouTubePlayerSettingsBridge.AudioTrackOption(
                                id = id,
                                name = obj.optString("name", id)
                            )
                        )
                    }
                }
                audioTracks = parsed
                activeAudioTrackId = json.optString("activeAudio", activeAudioTrackId)
            }
            onLoaded()
        }
    }

    fun selectAudioTrack(trackId: String) {
        activeAudioTrackId = trackId
        settingsBridge?.request("audio-set", videoId, trackId) { json -> applySettingsReply(json) }
    }

    fun toggleBackgroundListening() {
        backgroundListeningEnabled = !backgroundListeningEnabled
        runCatching { embedPlayerView?.enableBackgroundPlayback(backgroundListeningEnabled) }
        syncBackgroundMediaState(playing = isPlaying, pausedByUser = !isPlaying)
    }

    fun activateBackgroundAudioMode(activity: Activity?): Boolean {
        backgroundListeningEnabled = true
        runCatching { embedPlayerView?.enableBackgroundPlayback(true) }
        if (!isPlaying) {
            resumePlayback()
        } else {
            syncBackgroundMediaState(playing = true, pausedByUser = false)
        }
        YouTubeSpacePipBridge.markSuppressNextAutoPipForBackgroundAudio()
        return runCatching {
            activity?.moveTaskToBack(true) ?: false
        }.getOrDefault(false)
    }

    fun startSleepTimer(minutes: Int) {
        if (minutes <= 0) return
        sleepDeadlineElapsedMs = SystemClock.elapsedRealtime() + minutes * 60_000L
        sleepRemainingSeconds = minutes * 60
    }

    fun cancelSleepTimer() {
        sleepDeadlineElapsedMs = 0L
        sleepRemainingSeconds = 0
    }

    fun tickSleepTimer() {
        val deadline = sleepDeadlineElapsedMs
        if (deadline <= 0L) return
        val remMs = deadline - SystemClock.elapsedRealtime()
        if (remMs <= 0L) {
            sleepDeadlineElapsedMs = 0L
            sleepRemainingSeconds = 0
            if (isPlaying) togglePlayPause()
        } else {
            sleepRemainingSeconds = ((remMs + 999L) / 1000L).toInt()
        }
    }

    fun toggleFullscreen() {
        if (isFullscreen) {
            customFullscreenExit?.invoke()
            fullscreenWebCustomView = null
            customFullscreenExit = null
            isFullscreen = false
        } else {
            isFullscreen = true
        }
    }

    fun enterPip(activity: Activity?, sourceRectHint: Rect? = null): Boolean =
        pipManager.enterPictureInPicture(activity, isPlaying, sourceRectHint)

    fun updatePipParams(activity: Activity?, sourceRectHint: Rect? = null) {
        pipManager.setPipState(true)
        pipManager.updatePipParams(activity, isPlaying, sourceRectHint)
    }

    fun onPipExited() {
        pipManager.setPipState(false)
    }

    fun onWatchPanelChanged(open: Boolean) {
        isWatchPanelOpen = open
    }

    fun onWatchUrlUpdated(url: String) {
        if (YouTubeLinks.videoId(url) == videoId && url != watchUrl) {
            watchUrl = url
        }
    }

    fun onWatchPageReady() {
        prefetchNextCandidate()
    }

    fun syncBackgroundMediaState(playing: Boolean, pausedByUser: Boolean? = null) {
        val activeTab = if (watchFallback) watchTabId else embedTabId
        val activeWv = if (watchFallback) watchWebView else embedInnerWebView
        val effectivePlaying = playing && backgroundListeningEnabled
        val posMs = (currentSecond * 1000f).toLong().coerceAtLeast(0L)
        val durMs = (durationSeconds * 1000f).toLong().coerceAtLeast(0L)
        val artUrl = if (videoId.isNotBlank()) "https://i.ytimg.com/vi/$videoId/hqdefault.jpg" else ""

        if (!backgroundListeningEnabled && !playing) {
            lastServiceDispatchedPlaying = false
            WebMediaPlaybackController.broadcastEnded(context, activeTab)
            return
        }

        runCatching {
            WebMediaPlaybackController.updateMediaState(
                tabId = activeTab,
                webView = activeWv,
                title = videoTitle,
                playing = effectivePlaying,
                url = watchUrl,
                posMs = posMs,
                durMs = durMs,
                artworkUrl = artUrl,
                isPrivate = false,
                pausedByUserHint = pausedByUser
            )
        }
        dispatchPlaybackServiceUpdate(
            tabId = activeTab,
            playing = effectivePlaying,
            posMs = posMs,
            durMs = durMs,
            artworkUrl = artUrl,
            pausedByUser = pausedByUser ?: !effectivePlaying
        )
    }

    private fun dispatchPlaybackServiceUpdate(
        tabId: String,
        playing: Boolean,
        posMs: Long,
        durMs: Long,
        artworkUrl: String,
        pausedByUser: Boolean
    ) {
        if (!playing && lastServiceDispatchedPlaying != true) return
        val shouldStartForeground = playing &&
            (lastServiceDispatchedPlaying != true || lastServiceDispatchedTabId != tabId)
        lastServiceDispatchedPlaying = playing
        lastServiceDispatchedTabId = tabId

        val updateIntent = Intent("com.swift.browser.WEB_MEDIA_UPDATE").apply {
            setPackage(context.packageName)
            putExtra("MEDIA_SOURCE", "WEB_MEDIA")
            putExtra("TAB_ID", tabId)
            putExtra("TITLE", videoTitle.ifBlank { "YouTube Video" })
            putExtra("PLAYING", playing)
            putExtra("URL", watchUrl)
            putExtra("IS_PRIVATE", false)
            putExtra("POSITION_MS", posMs)
            putExtra("DURATION_MS", durMs)
            putExtra("ARTWORK_URL", artworkUrl)
            putExtra("USER_PAUSED", pausedByUser)
        }
        runCatching { context.sendBroadcast(updateIntent) }
        if (shouldStartForeground) {
            runCatching {
                val serviceIntent = Intent(updateIntent).apply {
                    setClassName(context.packageName, "com.swift.browser.audioengine.service.AudioPlaybackService")
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ContextCompat.startForegroundService(context, serviceIntent)
                } else {
                    context.startService(serviceIntent)
                }
            }
        }
    }

    fun close() {
        release()
        onCloseOverlay()
    }

    fun release() {
        handler.removeCallbacksAndMessages(null)
        lastServiceDispatchedPlaying = false
        lastServiceDispatchedTabId = null
        runCatching {
            WebMediaPlaybackController.broadcastEnded(context, embedTabId)
            WebMediaPlaybackController.broadcastEnded(context, watchTabId)
        }
        settingsBridge?.release()
        settingsBridge = null
        runCatching { WebMediaPlaybackController.unregisterCommandDelegate(embedTabId) }
        runCatching { WebMediaPlaybackController.unregisterCommandDelegate(watchTabId) }
        runCatching { WebMediaPlaybackController.unregisterWebView(embedTabId) }
        runCatching { WebMediaPlaybackController.unregisterWebView(watchTabId) }
        embedInnerWebView = null
        runCatching { embedPlayerView?.release() }
        embedPlayerView = null
        embedPlayer = null
        watchWebView?.let { wv ->
            runCatching {
                wv.stopLoading()
                wv.destroy()
            }
        }
        watchWebView = null
    }

    private fun applySettingsReply(json: JSONObject) {
        json.optString("title").takeIf { it.isNotBlank() }?.let { videoTitle = it }
        json.optString("actual").takeIf { it.isNotBlank() }?.let { currentQuality = it }
        val qArr = json.optJSONArray("qualities")
        if (qArr != null && qArr.length() > 0) {
            val rawList = List(qArr.length()) { i -> qArr.optString(i) }.filter { it.isNotBlank() }
            availableQualities = PlayerQualityMapper.available(rawList)
        }
        if (json.has("captionsEnabled")) {
            captionsEnabled = json.optBoolean("captionsEnabled", captionsEnabled)
        }
    }

    companion object {
        internal fun playbackRateFromFloat(speed: Float): PlayerConstants.PlaybackRate = when {
            speed <= 0.35f -> PlayerConstants.PlaybackRate.RATE_0_25
            speed <= 0.6f -> PlayerConstants.PlaybackRate.RATE_0_5
            speed <= 0.85f -> PlayerConstants.PlaybackRate.RATE_0_75
            speed <= 1.1f -> PlayerConstants.PlaybackRate.RATE_1
            speed <= 1.35f -> PlayerConstants.PlaybackRate.RATE_1_25
            speed <= 1.6f -> PlayerConstants.PlaybackRate.RATE_1_5
            speed <= 1.85f -> PlayerConstants.PlaybackRate.RATE_1_75
            else -> PlayerConstants.PlaybackRate.RATE_2
        }
    }
}

/**
 * Composable UI wrapper rendering the Youto-style Dual-Player Overlay:
 * - Real `YouTubePlayerView` (`androidyoutubeplayer`) + `ReferencePlayerControls`-style controls
 * - Watch Page WebView (`m.youtube.com/watch`) for comments, description, related videos & fallback
 * - Sleep Timer sheet, Quality/Speed/Captions/Audio sheets, Fullscreen modal & Mini-player bar.
 */
@Composable
fun YouTubeDualPlayerOverlay(
    controller: YouTubeDualPlayerController,
    isMinimized: Boolean,
    onMinimizedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val lifecycleOwner = LocalLifecycleOwner.current

    var showQualitySheet by remember { mutableStateOf(false) }
    var showSpeedSheet by remember { mutableStateOf(false) }
    var showSleepTimerSheet by remember { mutableStateOf(false) }
    var showMoreOptionsSheet by remember { mutableStateOf(false) }
    var showCaptionsSheet by remember { mutableStateOf(false) }
    var showAudioSheet by remember { mutableStateOf(false) }

    LaunchedEffect(controller) {
        while (true) {
            delay(1_000L)
            controller.tickSleepTimer()
            controller.pollWatchPlaybackIfActive()
        }
    }

    DisposableEffect(lifecycleOwner, controller.embedPlayerView) {
        val pv = controller.embedPlayerView
        if (pv != null) {
            lifecycleOwner.lifecycle.addObserver(pv)
        }
        onDispose {
            if (pv != null) {
                runCatching { lifecycleOwner.lifecycle.removeObserver(pv) }
            }
        }
    }

    // Keep native YouTubePlayerView hosted cleanly so toggling Mini-Player / Fullscreen does not reload the stream
    val playerHostBox: @Composable (Modifier) -> Unit = { boxModifier ->
        Box(modifier = boxModifier.background(Color.Black)) {
            if (!controller.watchFallback) {
                AndroidView(
                    factory = { ctx ->
                        val existing = controller.embedPlayerView
                        if (existing != null) {
                            (existing.parent as? ViewGroup)?.removeView(existing)
                            existing
                        } else {
                            (LayoutInflater.from(ctx).inflate(R.layout.youto_youtube_player, null, false) as YouTubePlayerView).apply {
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                                controller.initializeEmbedPlayer(this)
                            }
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }

    if (isMinimized) {
        Surface(
            color = Color(0xFF1E293B),
            tonalElevation = 8.dp,
            modifier = modifier
                .fillMaxWidth()
                .height(64.dp)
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
                        .size(40.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFFEF4444).copy(alpha = 0.22f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.PlayCircleFilled, contentDescription = null, tint = Color(0xFFEF4444))
                }
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = controller.videoTitle,
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (controller.watchFallback) "Watch Player" else "YouTube Player",
                        color = Color(0xFF94A3B8),
                        fontSize = 11.sp,
                        maxLines = 1
                    )
                }
                IconButton(onClick = { controller.togglePlayPause() }) {
                    Icon(
                        imageVector = if (controller.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = "Play/Pause",
                        tint = Color.White
                    )
                }
                if (controller.suggestedNextUrl.isNotBlank()) {
                    IconButton(onClick = { controller.triggerNext() }) {
                        Icon(Icons.Default.SkipNext, contentDescription = "Next", tint = Color.White)
                    }
                }
                IconButton(onClick = { controller.close() }) {
                    Icon(Icons.Default.Close, contentDescription = "Close", tint = Color(0xFF94A3B8))
                }
            }
        }
        return
    }

    if (controller.isFullscreen) {
        Dialog(
            onDismissRequest = { controller.toggleFullscreen() },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
            ) {
                val customView = controller.fullscreenWebCustomView
                if (customView != null) {
                    AndroidView(
                        factory = { ctx ->
                            FrameLayout(ctx).apply {
                                (customView.parent as? ViewGroup)?.removeView(customView)
                                addView(
                                    customView,
                                    ViewGroup.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.MATCH_PARENT
                                    )
                                )
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    playerHostBox(Modifier.fillMaxSize())
                    PlayerOverlayChrome(
                        controller = controller,
                        activity = activity,
                        onOpenQuality = { showQualitySheet = true },
                        onOpenSpeed = { showSpeedSheet = true },
                        onOpenMore = { showMoreOptionsSheet = true },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xFF0F172A))
    ) {
        // Header Bar (Minimize, Title, Mode toggle, Background Listen, PiP, Close)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF0B1120))
                .padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { onMinimizedChange(true) }) {
                Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Minimize", tint = Color.White)
            }
            Text(
                text = controller.videoTitle,
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (controller.sleepRemainingSeconds > 0) {
                Text(
                    text = formatTime(controller.sleepRemainingSeconds.toFloat()),
                    color = Color(0xFF38BDF8),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .clickable { showSleepTimerSheet = true }
                        .padding(horizontal = 6.dp)
                )
            }
            TextButton(
                onClick = {
                    if (controller.watchFallback) controller.switchBackToEmbed()
                    else controller.switchToWatchFallback(autoSwitch = false)
                },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
            ) {
                Text(
                    text = if (controller.watchFallback) "Embed" else "Watch",
                    color = Color(0xFF38BDF8),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            IconButton(onClick = { controller.toggleBackgroundListening() }) {
                Icon(
                    imageVector = Icons.Default.Headphones,
                    contentDescription = "Background Audio",
                    tint = if (controller.backgroundListeningEnabled) Color(0xFF38BDF8) else Color(0xFF64748B),
                    modifier = Modifier.size(19.dp)
                )
            }
            if (activity != null) {
                IconButton(onClick = { controller.enterPip(activity) }) {
                    Icon(
                        Icons.Default.PictureInPictureAlt,
                        contentDescription = "PiP",
                        tint = Color.White,
                        modifier = Modifier.size(19.dp)
                    )
                }
            }
            IconButton(onClick = { controller.close() }) {
                Icon(Icons.Default.Close, contentDescription = "Close", tint = Color.White)
            }
        }

        // Primary 16:9 YouTubePlayerView Surface + Reference Controls (when NOT in watch fallback or fullscreen)
        if (!controller.watchFallback && controller.videoId.isNotBlank() && !controller.isFullscreen) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .background(Color.Black)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { controller.isControlsVisible = !controller.isControlsVisible }
            ) {
                playerHostBox(Modifier.fillMaxSize())
                PlayerOverlayChrome(
                    controller = controller,
                    activity = activity,
                    onOpenQuality = { showQualitySheet = true },
                    onOpenSpeed = { showSpeedSheet = true },
                    onOpenMore = { showMoreOptionsSheet = true },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        if (controller.watchFallback) {
            Surface(color = Color(0xFF0B1120), modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (controller.canGoPrevious) {
                            IconButton(onClick = { controller.previous() }, modifier = Modifier.size(34.dp)) {
                                Icon(Icons.Default.SkipPrevious, contentDescription = "Previous", tint = Color.White, modifier = Modifier.size(19.dp))
                            }
                        }
                        IconButton(onClick = { controller.seekBy(-10f) }, modifier = Modifier.size(34.dp)) {
                            Icon(Icons.Default.Replay10, contentDescription = "Rewind 10s", tint = Color.White, modifier = Modifier.size(19.dp))
                        }
                        IconButton(onClick = { controller.togglePlayPause() }, modifier = Modifier.size(34.dp)) {
                            Icon(
                                imageVector = if (controller.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                contentDescription = "Play/Pause",
                                tint = Color(0xFFEF4444),
                                modifier = Modifier.size(21.dp)
                            )
                        }
                        IconButton(onClick = { controller.seekBy(10f) }, modifier = Modifier.size(34.dp)) {
                            Icon(Icons.Default.Forward10, contentDescription = "Forward 10s", tint = Color.White, modifier = Modifier.size(19.dp))
                        }
                        IconButton(onClick = { controller.triggerNext() }, modifier = Modifier.size(34.dp)) {
                            Icon(Icons.Default.SkipNext, contentDescription = "Next", tint = Color.White, modifier = Modifier.size(19.dp))
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        ControlPill("${controller.playbackSpeed}x") { showSpeedSheet = true }
                        IconButton(onClick = { showMoreOptionsSheet = true }, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Default.MoreVert, contentDescription = "More", tint = Color.White, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }

        controller.restrictionNotice?.let { notice ->
            Surface(color = Color(0xFF1E293B), modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(notice, color = Color(0xFFFBBF24), fontSize = 11.sp, modifier = Modifier.weight(1f))
                    TextButton(onClick = { controller.switchBackToEmbed() }) {
                        Text("Retry Embed", color = Color(0xFF38BDF8), fontSize = 11.sp)
                    }
                }
            }
        }

        // Watch Page WebView (`m.youtube.com/watch`): Comments, Description, Related Videos, Playlist Queue & Fallback
        AndroidView(
            factory = { ctx ->
                YouTubeAdBlockWebViewFactory.YouTubeSpaceWebView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    val client = YouTubeAdBlockWebViewFactory.configureWatchWebView(
                        context = ctx,
                        webView = this,
                        tabId = controller.watchTabId,
                        initialWatchUrl = controller.watchUrl,
                        currentVideoIdProvider = { controller.videoId },
                        isWatchBlockedProvider = { !controller.watchFallback },
                        onRelatedVideoRequested = { u -> controller.openVideo(u, pushHistory = true) },
                        onWatchUrlChanged = { u -> controller.onWatchUrlUpdated(u) },
                        onPanelOpenChanged = { open -> controller.onWatchPanelChanged(open) },
                        onPageReady = { controller.onWatchPageReady() },
                        onQueueChanged = { controller.prefetchNextCandidate() }
                    )
                    controller.attachWatchWebView(this, client)
                    loadUrl(controller.watchUrl)
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        )
    }

    // Quality Picker Sheet
    if (showQualitySheet) {
        OptionPickerDialog(
            title = "Video Quality",
            items = controller.availableQualities,
            selectedItem = controller.currentQuality,
            labelOf = { PlayerQualityMapper.label(it) },
            onSelect = {
                controller.setQuality(it)
                showQualitySheet = false
            },
            onDismiss = { showQualitySheet = false }
        )
    }

    // Speed Picker Sheet
    if (showSpeedSheet) {
        val speeds = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
        OptionPickerDialog(
            title = "Playback Speed",
            items = speeds,
            selectedItem = controller.playbackSpeed,
            labelOf = { if (it == 1f) "1x (Normal)" else "${it}x" },
            onSelect = {
                controller.setPlaybackRateValue(it)
                showSpeedSheet = false
            },
            onDismiss = { showSpeedSheet = false }
        )
    }

    // More Options Menu (Captions, Audio Track, Sleep Timer, Repeat)
    if (showMoreOptionsSheet) {
        AlertDialog(
            onDismissRequest = { showMoreOptionsSheet = false },
            containerColor = Color(0xFF1E293B),
            title = { Text("Player Options", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SettingsActionRow(
                        icon = Icons.Default.ClosedCaption,
                        label = "Captions · ${if (controller.captionsEnabled) "On" else "Off"}",
                        onClick = {
                            showMoreOptionsSheet = false
                            controller.loadCaptionTracks { showCaptionsSheet = true }
                        }
                    )
                    SettingsActionRow(
                        icon = Icons.Default.Audiotrack,
                        label = "Audio Track",
                        onClick = {
                            showMoreOptionsSheet = false
                            controller.loadAudioTracks { showAudioSheet = true }
                        }
                    )
                    SettingsActionRow(
                        icon = Icons.Default.Bedtime,
                        label = if (controller.sleepRemainingSeconds > 0) {
                            "Sleep Timer (${formatTime(controller.sleepRemainingSeconds.toFloat())} left)"
                        } else {
                            "Sleep Timer"
                        },
                        onClick = {
                            showMoreOptionsSheet = false
                            showSleepTimerSheet = true
                        }
                    )
                    SettingsActionRow(
                        icon = Icons.Default.Repeat,
                        label = "Repeat Video · ${if (controller.repeatEnabled) "On" else "Off"}",
                        onClick = {
                            controller.toggleRepeat()
                            showMoreOptionsSheet = false
                        }
                    )
                    SettingsActionRow(
                        icon = Icons.Default.Headphones,
                        label = "Background Audio · ${if (controller.backgroundListeningEnabled) "On" else "Off"}",
                        onClick = {
                            controller.toggleBackgroundListening()
                            showMoreOptionsSheet = false
                        }
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showMoreOptionsSheet = false }) {
                    Text("Close", color = Color(0xFF94A3B8))
                }
            }
        )
    }

    // Captions Picker
    if (showCaptionsSheet) {
        val options = listOf<YouTubePlayerSettingsBridge.CaptionTrackOption?>(null) + controller.captionTracks
        AlertDialog(
            onDismissRequest = { showCaptionsSheet = false },
            containerColor = Color(0xFF1E293B),
            title = { Text("Captions", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold) },
            text = {
                LazyColumn(modifier = Modifier.heightIn(max = 260.dp)) {
                    items(options) { track ->
                        val label = track?.languageName ?: "Off"
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (track == null) controller.setCaptions("off")
                                    else controller.setCaptions("language:${track.languageCode}|${track.kind}")
                                    showCaptionsSheet = false
                                }
                                .padding(vertical = 10.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(label, color = Color.White, fontSize = 14.sp)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showCaptionsSheet = false }) {
                    Text("Cancel", color = Color(0xFF94A3B8))
                }
            }
        )
    }

    // Audio Track Picker
    if (showAudioSheet) {
        AlertDialog(
            onDismissRequest = { showAudioSheet = false },
            containerColor = Color(0xFF1E293B),
            title = { Text("Audio Track", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold) },
            text = {
                if (controller.audioTracks.isEmpty()) {
                    Text("Only one audio track is available for this video.", color = Color(0xFF94A3B8), fontSize = 13.sp)
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 260.dp)) {
                        items(controller.audioTracks) { track ->
                            val selected = track.id == controller.activeAudioTrackId
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        controller.selectAudioTrack(track.id)
                                        showAudioSheet = false
                                    }
                                    .padding(vertical = 10.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    track.name,
                                    color = if (selected) Color(0xFF38BDF8) else Color.White,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                    fontSize = 14.sp
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showAudioSheet = false }) {
                    Text("Close", color = Color(0xFF94A3B8))
                }
            }
        )
    }

    // Sleep Timer Dialog (Youto SleepTimerSheet port: 15/30/45/60 min + Custom + Cancel)
    if (showSleepTimerSheet) {
        SleepTimerDialog(
            activeRemainingSeconds = controller.sleepRemainingSeconds,
            onStartMinutes = { mins ->
                controller.startSleepTimer(mins)
                showSleepTimerSheet = false
            },
            onCancelTimer = {
                controller.cancelSleepTimer()
                showSleepTimerSheet = false
            },
            onDismiss = { showSleepTimerSheet = false }
        )
    }
}

@Composable
private fun PlayerOverlayChrome(
    controller: YouTubeDualPlayerController,
    activity: Activity?,
    onOpenQuality: () -> Unit,
    onOpenSpeed: () -> Unit,
    onOpenMore: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (!controller.isControlsVisible && !controller.isBuffering) return

    Box(
        modifier = modifier
            .background(Color.Black.copy(alpha = if (controller.isControlsVisible) 0.42f else 0f))
    ) {
        if (controller.isControlsVisible) {
            // Top-right Quick Pills (Quality, Speed, Fullscreen, More)
            Row(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ControlPill(PlayerQualityMapper.label(controller.currentQuality), onOpenQuality)
                Spacer(modifier = Modifier.width(4.dp))
                ControlPill("${controller.playbackSpeed}x", onOpenSpeed)
                Spacer(modifier = Modifier.width(4.dp))
                IconButton(onClick = onOpenMore, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Default.MoreVert, contentDescription = "More", tint = Color.White, modifier = Modifier.size(18.dp))
                }
            }

            // Center Transport Row (Previous, -10s, Play/Pause, +10s, Next) matching ReferencePlayerControls
            Row(
                modifier = Modifier.align(Alignment.Center),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (controller.canGoPrevious) {
                    IconButton(
                        onClick = { controller.previous() },
                        modifier = Modifier
                            .size(38.dp)
                            .background(Color.Black.copy(alpha = 0.48f), CircleShape)
                    ) {
                        Icon(Icons.Default.SkipPrevious, contentDescription = "Previous", tint = Color.White)
                    }
                }
                IconButton(
                    onClick = { controller.seekBy(-10f) },
                    modifier = Modifier
                        .size(40.dp)
                        .background(Color.Black.copy(alpha = 0.48f), CircleShape)
                ) {
                    Icon(Icons.Default.Replay10, contentDescription = "Rewind 10s", tint = Color.White)
                }
                if (controller.isBuffering) {
                    CircularProgressIndicator(
                        color = Color.White,
                        strokeWidth = 2.5.dp,
                        modifier = Modifier.size(42.dp)
                    )
                } else {
                    IconButton(
                        onClick = { controller.togglePlayPause() },
                        modifier = Modifier
                            .size(48.dp)
                            .background(Color(0xFFEF4444).copy(alpha = 0.9f), CircleShape)
                    ) {
                        Icon(
                            imageVector = if (controller.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = "Play/Pause",
                            tint = Color.White,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                }
                IconButton(
                    onClick = { controller.seekBy(10f) },
                    modifier = Modifier
                        .size(40.dp)
                        .background(Color.Black.copy(alpha = 0.48f), CircleShape)
                ) {
                    Icon(Icons.Default.Forward10, contentDescription = "Forward 10s", tint = Color.White)
                }
                IconButton(
                    onClick = { controller.triggerNext() },
                    modifier = Modifier
                        .size(38.dp)
                        .background(Color.Black.copy(alpha = 0.48f), CircleShape)
                ) {
                    Icon(Icons.Default.SkipNext, contentDescription = "Next", tint = Color.White)
                }
            }

            // Bottom Seekbar Row (Time + Slider + Fullscreen)
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${formatTime(controller.currentSecond)} / ${formatTime(controller.durationSeconds)}",
                    color = Color.White,
                    fontSize = 10.sp
                )
                Slider(
                    value = if (controller.durationSeconds > 0f) {
                        (controller.currentSecond / controller.durationSeconds).coerceIn(0f, 1f)
                    } else 0f,
                    onValueChange = { frac ->
                        if (controller.durationSeconds > 0f) {
                            controller.seekTo(frac * controller.durationSeconds)
                        }
                    },
                    colors = SliderDefaults.colors(
                        thumbColor = Color(0xFFEF4444),
                        activeTrackColor = Color(0xFFEF4444),
                        inactiveTrackColor = Color.White.copy(alpha = 0.35f)
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 6.dp)
                )
                IconButton(onClick = { controller.toggleFullscreen() }, modifier = Modifier.size(32.dp)) {
                    Icon(
                        imageVector = if (controller.isFullscreen) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                        contentDescription = "Fullscreen",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        } else if (controller.isBuffering) {
            CircularProgressIndicator(
                color = Color.White,
                strokeWidth = 2.5.dp,
                modifier = Modifier.align(Alignment.Center).size(36.dp)
            )
        }
    }
}

@Composable
private fun ControlPill(label: String, onClick: () -> Unit) {
    Surface(
        color = Color.Black.copy(alpha = 0.58f),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.clickable(onClick = onClick)
    ) {
        Text(
            text = label,
            color = Color.White,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun SettingsActionRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = Color(0xFF38BDF8), modifier = Modifier.size(20.dp))
        Spacer(modifier = Modifier.width(12.dp))
        Text(label, color = Color.White, fontSize = 14.sp)
    }
}

@Composable
private fun <T> OptionPickerDialog(
    title: String,
    items: List<T>,
    selectedItem: T,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF1E293B),
        title = { Text(title, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                items.forEach { item ->
                    val selected = item == selectedItem
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onSelect(item) }
                            .padding(horizontal = 8.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = labelOf(item),
                            color = if (selected) Color(0xFF38BDF8) else Color.White,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                            fontSize = 14.sp
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Close", color = Color(0xFF94A3B8))
            }
        }
    )
}

@Composable
private fun SleepTimerDialog(
    activeRemainingSeconds: Int,
    onStartMinutes: (Int) -> Unit,
    onCancelTimer: () -> Unit,
    onDismiss: () -> Unit
) {
    val presets = listOf(15, 30, 45, 60)
    var selectedMinutes by remember { mutableIntStateOf(30) }
    var customInput by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF1E293B),
        title = { Text("Sleep Timer", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "Pause playback automatically when the timer ends.",
                    color = Color(0xFF94A3B8),
                    fontSize = 12.sp
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    presets.forEach { mins ->
                        val active = selectedMinutes == mins && customInput.isBlank()
                        Surface(
                            color = if (active) Color(0xFF38BDF8) else Color(0xFF0F172A),
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier
                                .weight(1f)
                                .clickable {
                                    selectedMinutes = mins
                                    customInput = ""
                                }
                        ) {
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(vertical = 8.dp)) {
                                Text(
                                    "${mins}m",
                                    color = if (active) Color(0xFF0F172A) else Color.White,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }
                OutlinedTextField(
                    value = customInput,
                    onValueChange = { text ->
                        if (text.all { it.isDigit() } && text.length <= 4) customInput = text
                    },
                    label = { Text("Custom minutes (optional)", color = Color(0xFF94A3B8), fontSize = 12.sp) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = Color(0xFF38BDF8),
                        unfocusedBorderColor = Color(0xFF334155)
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                if (activeRemainingSeconds > 0) {
                    TextButton(onClick = onCancelTimer, modifier = Modifier.fillMaxWidth()) {
                        Text("Cancel Active Timer (${formatTime(activeRemainingSeconds.toFloat())})", color = Color(0xFFEF4444))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val mins = customInput.toIntOrNull()?.takeIf { it > 0 } ?: selectedMinutes
                onStartMinutes(mins)
            }) {
                Text("Start Timer", color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = Color(0xFF94A3B8))
            }
        }
    )
}

private fun formatTime(seconds: Float): String {
    val total = seconds.toInt().coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) {
        String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    } else {
        String.format(Locale.US, "%02d:%02d", m, s)
    }
}
