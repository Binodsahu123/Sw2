package com.swift.browser.videoengine.youtube

import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.swift.browser.audioengine.WebMediaPlaybackController
import java.util.UUID

/**
 * Dedicated YouTube Space inside Video Center (`:video-engine`).
 * Keeps main SwiftBrowser tabs isolated while delivering the Youto architecture:
 * - Browsing WebView (`https://m.youtube.com/`) with Brave AdBlock + Youto feed/Shorts shields
 * - Youto 4-tab Bottom Bar (`Home`, `Shorts`, `Subscriptions`, `You`) with smooth SPA transitions
 * - Dual-Player Controller (`YouTubePlayerView` + automatic Watch `PlaybackWebView` fallback + Mini-Player)
 */
@Composable
fun YouTubeSpaceScreen(
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val browseTabId = remember { "yt_browse_${UUID.randomUUID().toString().take(8)}" }
    var browseWebView by remember { mutableStateOf<WebView?>(null) }
    var browseClient by remember { mutableStateOf<YouTubeAdBlockWebViewFactory.AdBlockedYouTubeWebViewClient?>(null) }
    var currentUrl by remember { mutableStateOf(YouTubeLinks.HOME_URL) }
    var activeSection by remember { mutableStateOf("home") }
    var blockedAdsCount by remember { mutableIntStateOf(0) }

    var activeController by remember { mutableStateOf<YouTubeDualPlayerController?>(null) }
    var isPlayerMinimized by remember { mutableStateOf(false) }

    fun openWatchOverlay(url: String) {
        val prevShorts = YouTubeLinks.isShorts(currentUrl)
        if (prevShorts) {
            browseWebView?.evaluateJavascript(YouTubeAdBlockWebViewFactory.shortPreparePauseScript(), null)
        } else {
            browseWebView?.evaluateJavascript(
                "document.querySelectorAll('video,audio').forEach(function(m){try{if(!m.paused)m.pause();}catch(_){}});",
                null
            )
        }
        val existing = activeController
        if (existing != null) {
            existing.openVideo(url, pushHistory = true)
        } else {
            activeController = YouTubeDualPlayerController(
                context = context,
                initialWatchUrl = url,
                onCloseOverlay = {
                    activeController = null
                    isPlayerMinimized = false
                    if (YouTubeLinks.isShorts(currentUrl)) {
                        browseWebView?.evaluateJavascript(YouTubeAdBlockWebViewFactory.shortResumeScript(), null)
                    }
                }
            )
        }
        isPlayerMinimized = false
    }

    BackHandler(enabled = true) {
        val ctrl = activeController
        when {
            ctrl != null && ctrl.isFullscreen -> ctrl.toggleFullscreen()
            ctrl != null && !isPlayerMinimized -> isPlayerMinimized = true
            browseWebView?.canGoBack() == true -> browseWebView?.goBack()
            else -> onBack()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            activeController?.release()
            activeController = null
            runCatching { WebMediaPlaybackController.unregisterWebView(browseTabId) }
            browseWebView?.let { wv ->
                runCatching {
                    wv.stopLoading()
                    wv.destroy()
                }
            }
        }
    }

    Scaffold(
        topBar = {
            Surface(
                color = Color(0xFF1E293B),
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                        .padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back to Video Player",
                            tint = Color.White
                        )
                    }
                    Icon(
                        imageVector = Icons.Default.PlayCircleFilled,
                        contentDescription = null,
                        tint = Color(0xFFEF4444),
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "YouTube",
                        color = Color.White,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f)
                    )
                    if (blockedAdsCount > 0) {
                        Surface(
                            color = Color(0xFF0EA5E9).copy(alpha = 0.16f),
                            shape = MaterialTheme.shapes.small
                        ) {
                            Text(
                                text = "Shield $blockedAdsCount",
                                color = Color(0xFF38BDF8),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                    IconButton(onClick = { browseWebView?.reload() }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh", tint = Color.White)
                    }
                }
            }
        },
        bottomBar = {
            if (activeController == null || isPlayerMinimized) {
                YouTubeBottomPivotBar(
                    activeSection = activeSection,
                    onSelectSection = { section ->
                        if (activeSection == "shorts" && section != "shorts") {
                            browseWebView?.evaluateJavascript(YouTubeAdBlockWebViewFactory.shortPreparePauseScript(), null)
                        }
                        activeSection = section
                        val script = YouTubeLinks.pivotScript(section)
                        browseWebView?.evaluateJavascript(script, null)
                        if (section == "shorts") {
                            browseWebView?.evaluateJavascript(YouTubeAdBlockWebViewFactory.shortResumeScript(), null)
                        }
                    }
                )
            }
        },
        containerColor = Color(0xFF0F172A)
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
        ) {
            // 1. Primary Browsing WebView (`m.youtube.com`)
            AndroidView(
                factory = { ctx ->
                    YouTubeAdBlockWebViewFactory.YouTubeSpaceWebView(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        val client = YouTubeAdBlockWebViewFactory.configureBrowseWebView(
                            context = ctx,
                            webView = this,
                            tabId = browseTabId,
                            onUrlChanged = { url ->
                                currentUrl = url
                                val sec = YouTubeLinks.sectionOf(url)
                                if (sec.isNotEmpty()) activeSection = sec
                            },
                            onWatchVideoRequested = { watchUrl ->
                                openWatchOverlay(watchUrl)
                            },
                            onBlockedAd = {
                                blockedAdsCount++
                            }
                        )
                        browseClient = client
                        browseWebView = this
                        client.updateTrackedUrl(YouTubeLinks.HOME_URL)
                        loadUrl(YouTubeLinks.HOME_URL)
                    }
                },
                modifier = Modifier.fillMaxSize()
            )

            // 2. Dual-Player Overlay (Expanded YouTubePlayerView + Watch Fallback, or Mini-Player)
            val controller = activeController
            if (controller != null) {
                Box(
                    modifier = if (isPlayerMinimized) {
                        Modifier.align(Alignment.BottomCenter)
                    } else {
                        Modifier.fillMaxSize()
                    }
                ) {
                    YouTubeDualPlayerOverlay(
                        controller = controller,
                        isMinimized = isPlayerMinimized,
                        onMinimizedChange = { isPlayerMinimized = it }
                    )
                }
            }
        }
    }
}

@Composable
private fun YouTubeBottomPivotBar(
    activeSection: String,
    onSelectSection: (String) -> Unit
) {
    Surface(
        color = Color(0xFF0B1120),
        tonalElevation = 8.dp,
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(58.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            PivotItem(
                label = "Home",
                icon = Icons.Default.Home,
                selected = activeSection == "home",
                onClick = { onSelectSection("home") },
                modifier = Modifier.weight(1f)
            )
            PivotItem(
                label = "Shorts",
                icon = Icons.Default.Bolt,
                selected = activeSection == "shorts",
                onClick = { onSelectSection("shorts") },
                modifier = Modifier.weight(1f)
            )
            PivotItem(
                label = "Subscriptions",
                icon = Icons.Default.Subscriptions,
                selected = activeSection == "subscriptions",
                onClick = { onSelectSection("subscriptions") },
                modifier = Modifier.weight(1f)
            )
            PivotItem(
                label = "You",
                icon = Icons.Default.Person,
                selected = activeSection == "you",
                onClick = { onSelectSection("you") },
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun PivotItem(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val tint = if (selected) Color(0xFFEF4444) else Color(0xFF94A3B8)
    Column(
        modifier = modifier
            .fillMaxHeight()
            .clickable(onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(imageVector = icon, contentDescription = label, tint = tint, modifier = Modifier.size(22.dp))
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = label,
            color = tint,
            fontSize = 10.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
        )
    }
}
