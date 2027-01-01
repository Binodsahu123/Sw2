package com.swift.browser.videoengine.youtube

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay

/**
 * Full-bleed Youto YouTube experience (Browse + Dual-Player + Mini-Player + Fullscreen)
 * matching Youto's exact frontend layout, bottom navigation capsule, flush 16:9 player,
 * shortcut strip, swipe-down mini card, and rounded bottom sheets — while preserving all
 * SwiftBrowser backend connections (`BraveAdBlockEngine`, `YouTubePlayerView` 13.0.0,
 * `YouTubePlayerSettingsBridge`, `WatchRecovery`, `StartupRecovery`, PiP & MediaSession).
 */
@Composable
fun YouTubeSpaceScreen(
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val lifecycleOwner = LocalLifecycleOwner.current
    val theme = remember(context) { YoutoTheme(context) }

    var activeController by remember { mutableStateOf<YouTubeDualPlayerController?>(null) }
    val isInPip by YouTubeSpacePipBridge.isInPipMode.collectAsState()

    val stageView = remember(context, activity, lifecycleOwner) {
        YouTubeSpaceSessionManager.acquire(
            context = context,
            activity = activity,
            lifecycleOwner = lifecycleOwner,
            onExitSpace = onBack,
            onControllerChanged = { ctrl -> activeController = ctrl }
        )
    }

    // Sleep timer countdown ticker matching YouTubeDualPlayerController
    LaunchedEffect(activeController) {
        val ctrl = activeController ?: return@LaunchedEffect
        while (true) {
            delay(1000L)
            ctrl.tickSleepTimer()
        }
    }

    // Reactive Compose -> Native View sync whenever controller playback/metadata/mode changes
    LaunchedEffect(activeController, stageView) {
        val ctrl = activeController ?: return@LaunchedEffect
        snapshotFlow {
            listOf(
                ctrl.videoId,
                ctrl.watchUrl,
                ctrl.videoTitle,
                ctrl.isPlaying,
                ctrl.isBuffering,
                ctrl.currentSecond,
                ctrl.durationSeconds,
                ctrl.watchFallback,
                ctrl.canGoPrevious,
                ctrl.suggestedNextUrl,
                ctrl.currentQuality,
                ctrl.playbackSpeed,
                ctrl.repeatEnabled,
                ctrl.captionsEnabled,
                ctrl.backgroundListeningEnabled,
                ctrl.isFullscreen,
                ctrl.fullscreenWebCustomView,
                ctrl.restrictionNotice,
                ctrl.sleepRemainingSeconds
            )
        }.collect {
            stageView.syncControllerState()
        }
    }

    DisposableEffect(stageView) {
        onDispose {
            YouTubeSpaceSessionManager.detach(stageView)
        }
    }

    BackHandler(enabled = true) {
        if (!stageView.handleBackPressed()) {
            onBack()
        }
    }

    val baseModifier = Modifier
        .fillMaxSize()
        .background(Color(theme.bg))
    val paddedModifier = if (isInPip) {
        baseModifier
    } else {
        baseModifier
            .statusBarsPadding()
            .navigationBarsPadding()
    }

    Box(modifier = paddedModifier) {
        AndroidView(
            factory = { stageView },
            modifier = Modifier.fillMaxSize()
        )
    }
}

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
