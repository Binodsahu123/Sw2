package com.swift.browser.videoengine.youtube

import android.app.Activity
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Coordinates Activity Picture-in-Picture (`onUserLeaveHint` / `onPictureInPictureModeChanged`)
 * between `:app`'s `MainActivity` and `:video-engine`'s active `YoutoSpaceRootView` without
 * introducing module cycles or triggering PiP when the user explicitly requests background audio.
 */
object YouTubeSpacePipBridge {

    interface PipHostHandler {
        fun canAutoEnterPip(): Boolean
        fun enterPipFromLeaveHint(activity: Activity): Boolean
        fun onPipModeChanged(inPip: Boolean, activity: Activity?)
    }

    @Volatile
    private var activeHandler: PipHostHandler? = null

    @Volatile
    private var suppressAutoPipUntilElapsedMs: Long = 0L

    private val _isInPipMode = MutableStateFlow(false)
    val isInPipMode: StateFlow<Boolean> = _isInPipMode.asStateFlow()

    fun registerHandler(handler: PipHostHandler) {
        activeHandler = handler
    }

    fun unregisterHandler(handler: PipHostHandler) {
        if (activeHandler === handler) {
            activeHandler = null
        }
    }

    fun markSuppressNextAutoPipForBackgroundAudio(windowMs: Long = 3_000L) {
        suppressAutoPipUntilElapsedMs = SystemClock.elapsedRealtime() + windowMs.coerceAtLeast(0L)
    }

    fun clearSuppressNextAutoPip() {
        suppressAutoPipUntilElapsedMs = 0L
    }

    private fun isAutoPipSuppressedNow(): Boolean {
        val until = suppressAutoPipUntilElapsedMs
        if (until <= 0L) return false
        return SystemClock.elapsedRealtime() <= until
    }

    fun onUserLeaveHint(activity: Activity): Boolean {
        if (isAutoPipSuppressedNow()) {
            clearSuppressNextAutoPip()
            return false
        }
        val handler = activeHandler ?: return false
        if (!handler.canAutoEnterPip()) return false
        return handler.enterPipFromLeaveHint(activity)
    }

    fun onPictureInPictureModeChanged(inPip: Boolean, activity: Activity?) {
        _isInPipMode.value = inPip
        activeHandler?.onPipModeChanged(inPip, activity)
    }

    fun resetForTest() {
        activeHandler = null
        suppressAutoPipUntilElapsedMs = 0L
        _isInPipMode.value = false
    }
}
