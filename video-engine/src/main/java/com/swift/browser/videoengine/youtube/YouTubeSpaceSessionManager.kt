package com.swift.browser.videoengine.youtube

import android.app.Activity
import android.content.Context
import android.view.ViewGroup
import androidx.lifecycle.LifecycleOwner
import java.lang.ref.WeakReference

/**
 * Retains a single warmed `YoutoSpaceRootView` session per `Activity` host so returning to
 * YouTube Space never destroys and reloads Browse or active media sessions, and entering
 * Video Center pre-warms `https://m.youtube.com/` cleanly in the background.
 */
object YouTubeSpaceSessionManager {
    private var hostActivityRef: WeakReference<Activity>? = null
    private var retainedStage: YoutoSpaceRootView? = null

    fun warmUp(
        context: Context,
        activity: Activity?,
        lifecycleOwner: LifecycleOwner?
    ) {
        val act = activity ?: return
        val existing = retainedStage
        if (existing != null && hostActivityRef?.get() === act) {
            return
        }
        acquire(
            context = context,
            activity = act,
            lifecycleOwner = lifecycleOwner,
            onExitSpace = {},
            onControllerChanged = {}
        )
    }

    fun acquire(
        context: Context,
        activity: Activity?,
        lifecycleOwner: LifecycleOwner?,
        onExitSpace: () -> Unit,
        onControllerChanged: (YouTubeDualPlayerController?) -> Unit
    ): YoutoSpaceRootView {
        val existing = retainedStage
        val sameHost = if (activity != null) hostActivityRef?.get() === activity else hostActivityRef == null
        if (existing != null && sameHost) {
            (existing.parent as? ViewGroup)?.removeView(existing)
            existing.rebindHost(lifecycleOwner, onExitSpace, onControllerChanged)
            return existing
        }
        if (existing != null) {
            runCatching { existing.destroyAll() }
            retainedStage = null
        }
        val stage = YoutoSpaceRootView(
            context = activity ?: context,
            activity = activity,
            lifecycleOwner = lifecycleOwner,
            onExitSpace = onExitSpace,
            onControllerChanged = onControllerChanged
        )
        hostActivityRef = activity?.let { WeakReference(it) }
        retainedStage = stage
        return stage
    }

    fun detach(stage: YoutoSpaceRootView) {
        if (retainedStage === stage) {
            (stage.parent as? ViewGroup)?.removeView(stage)
            stage.onDetachedFromSpaceScreen()
        } else {
            runCatching { stage.destroyAll() }
        }
    }

    fun releaseForActivity(activity: Activity?) {
        val existing = retainedStage ?: return
        val boundAct = hostActivityRef?.get()
        if (activity == null || boundAct == null || boundAct === activity) {
            retainedStage = null
            hostActivityRef = null
            runCatching { existing.destroyAll() }
        }
    }

    fun activeController(): YouTubeDualPlayerController? = retainedStage?.activeController()

    fun hasRetainedStage(): Boolean = retainedStage != null

    fun resetForTest() {
        releaseForActivity(null)
    }
}
