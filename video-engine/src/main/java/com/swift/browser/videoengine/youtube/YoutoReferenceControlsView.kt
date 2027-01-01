package com.swift.browser.videoengine.youtube

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 1:1 Kotlin port of Youto's `ReferencePlayerControls.java`:
 * - Exposes [transportOverlay] drawn flush over the 16:9 / fullscreen player surface
 *   with top bar (`down`, `captions`, `quality`, `speed`, `more-vertical`), center
 *   circular transport (`-10s`, `previous`, `play/pause`, `next`, `+10s`), initial
 *   play/spinner overlay, clock + `fullscreen`, and flush red [YoutoEdgeSeekBar].
 * - Doubles as the `48dp` Watch-page shortcut strip (`pip`, `bookmark`, `headphones`,
 *   `history`, `repeat`) sitting immediately below the player.
 */
class YoutoReferenceControlsView(
    context: Context,
    private val actions: Actions
) : LinearLayout(context) {

    interface Actions {
        fun toggle()
        fun seek(seconds: Float)
        fun previous()
        fun next()
        fun floating()
        fun listening()
        fun repeat()
        fun bookmark()
        fun timer()
        fun minimize()
        fun fullscreen()
        fun settings()
        fun quality()
        fun speed()
        fun captions()
    }

    companion object {
        fun formatTime(seconds: Float): String {
            val clamped = max(0, seconds.toInt())
            return if (clamped >= 3600) {
                String.format(Locale.US, "%d:%02d:%02d", clamped / 3600, (clamped / 60) % 60, clamped % 60)
            } else {
                String.format(Locale.US, "%02d:%02d", clamped / 60, clamped % 60)
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val hideRunnable = Runnable {
        if (!dragging) hideChrome()
    }

    private val overlay = FrameLayout(context)
    private val chrome = FrameLayout(context)
    private val initial = FrameLayout(context)
    private val spinner = ProgressBar(context)
    private val initialPause = YoutoLineIcon(context, "pause", -1, false)
    private val initialPlay = YoutoLineIcon(context, "play", -1, false)

    private val qualityTv = TextView(context)
    private val speedTv = TextView(context)
    private val transport = LinearLayout(context)
    private val rewindBtn: FrameLayout
    private val previousBtn: FrameLayout
    private val playBtn: FrameLayout
    private val nextBtn: FrameLayout
    private val forwardBtn: FrameLayout
    private val timeRow = LinearLayout(context)
    private val clockTv = TextView(context)
    private val seekBar: YoutoEdgeSeekBar
    private val scrubPreview: YoutoEdgeSeekBar.ScrubPreview
    private val bookmarkShortcut: FrameLayout
    private val shortcutInner = LinearLayout(context)

    private var theme = YoutoTheme(context)
    private var chromeVisible = false
    private var overlayEnabled = false
    private var endScreenInteraction = false
    private var fullscreenControls = false
    private var playing = false
    private var starting = false
    private var embedCenterVisible = false
    private var dragging = false
    private var dragDuration = 0f
    private var position = 0f
    private var duration = 0f
    private var displayedClock = ""

    private val taps: GestureDetector

    init {
        orientation = VERTICAL
        chrome.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(-1728053248, 1426063360, -1728053248)
        )
        overlay.addView(chrome, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        spinner.indeterminateTintList = ColorStateList.valueOf(-1)
        initial.addView(spinner, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER))
        initial.addView(initialPause, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))
        initial.addView(initialPlay, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))
        initial.setOnClickListener {
            actions.toggle()
            showTransport()
        }
        overlay.addView(initial, FrameLayout.LayoutParams(dp(70), dp(70), Gravity.CENTER))
        initial.visibility = View.GONE
        chrome.visibility = View.INVISIBLE

        val topBar = FrameLayout(context)
        topBar.addView(
            iconButton("down", "Minimize to mini-player") { actions.minimize() },
            FrameLayout.LayoutParams(dp(36), dp(44), Gravity.TOP or Gravity.START)
        )
        topBar.addView(
            iconButton("captions", "Captions") { actions.captions() },
            FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP or Gravity.END).apply {
                rightMargin = dp(166)
            }
        )

        qualityTv.apply {
            text = "Auto (360p)"
            setTextColor(-1)
            textSize = 12f
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            setSingleLine()
            gravity = Gravity.CENTER
            setPadding(dp(8), 0, dp(8), 0)
            contentDescription = "Video quality"
            isFocusable = true
            setOnClickListener {
                actions.quality()
                showTransport()
            }
        }
        topBar.addView(
            qualityTv,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44), Gravity.TOP or Gravity.END).apply {
                rightMargin = dp(102)
            }
        )

        speedTv.apply {
            text = "1x"
            setTextColor(-1)
            textSize = 12f
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            setSingleLine()
            gravity = Gravity.CENTER
            setPadding(dp(5), 0, dp(5), 0)
            contentDescription = "Playback speed"
            isFocusable = true
            setOnClickListener {
                actions.speed()
                showTransport()
            }
        }
        topBar.addView(
            speedTv,
            FrameLayout.LayoutParams(dp(56), dp(44), Gravity.TOP or Gravity.END).apply {
                rightMargin = dp(46)
            }
        )

        topBar.addView(
            iconButton("more-vertical", "Video settings") { actions.settings() },
            FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP or Gravity.END).apply {
                rightMargin = dp(2)
            }
        )
        chrome.addView(topBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44), Gravity.TOP))

        transport.gravity = Gravity.CENTER
        rewindBtn = skipButton(-10).also {
            applyButtonSurface(it, filled = false)
            transport.addView(it, LayoutParams(dp(48), dp(52)))
        }
        previousBtn = iconButton("previous", "Previous video") { actions.previous() }.also {
            applyButtonSurface(it, filled = false)
            transport.addView(it, LayoutParams(dp(48), dp(52)))
        }
        playBtn = iconButton("play", "Play video") { actions.toggle() }.also {
            applyButtonSurface(it, filled = true)
            it.removeAllViews()
            transport.addView(it, LayoutParams(dp(52), dp(52)).apply {
                setMargins(dp(8), 0, dp(8), 0)
            })
        }
        nextBtn = iconButton("next", "Next suggested video") { actions.next() }.also {
            applyButtonSurface(it, filled = false)
            transport.addView(it, LayoutParams(dp(48), dp(52)))
        }
        forwardBtn = skipButton(10).also {
            applyButtonSurface(it, filled = false)
            transport.addView(it, LayoutParams(dp(48), dp(52)))
        }
        chrome.addView(transport, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(60), Gravity.CENTER))

        val bottomColumn = LinearLayout(context).apply { orientation = VERTICAL }
        timeRow.gravity = Gravity.CENTER_VERTICAL
        timeRow.setPadding(dp(12), 0, 0, 0)
        clockTv.setTextColor(-1)
        clockTv.textSize = 12f
        timeRow.addView(clockTv, LayoutParams(0, dp(32), 1f))
        timeRow.addView(
            iconButton("fullscreen", "Fullscreen video") { actions.fullscreen() },
            LayoutParams(dp(44), dp(32))
        )
        bottomColumn.addView(timeRow)

        seekBar = YoutoEdgeSeekBar(context) { finishScrub(false) }.apply {
            max = 100000
            contentDescription = "Video progress"
        }
        bottomColumn.addView(seekBar, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        chrome.addView(bottomColumn, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56), Gravity.BOTTOM))

        scrubPreview = seekBar.preview
        chrome.addView(scrubPreview, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(sb: SeekBar) {
                if (!overlayEnabled || duration <= 0f) return
                dragDuration = duration
                dragging = true
                showTransport()
                timeRow.visibility = View.INVISIBLE
                transport.visibility = View.INVISIBLE
                scrubPreview.showTime(targetTime())
                seekBar.setLifted(true)
            }

            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                if (dragging) {
                    scrubPreview.showTime(targetTime())
                } else if (!seekBar.handlingTouch && duration > 0f) {
                    val sec = (duration * progress) / sb.max.coerceAtLeast(1)
                    showClock(sec)
                    actions.seek(sec)
                }
            }

            override fun onStopTrackingTouch(sb: SeekBar) {
                finishScrub(true)
            }
        })

        taps = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (chromeVisible && playing) {
                    hideChrome()
                } else {
                    showTransport()
                }
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val delta = if (e.x < overlay.width / 2f) -10 else 10
                jumpBy(delta)
                return true
            }
        })

        overlay.setOnTouchListener { _, event -> taps.onTouchEvent(event) }

        shortcutInner.gravity = Gravity.CENTER
        addView(shortcutInner, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
        applyTheme(theme)
        addShortcut(shortcutInner, "pip", "Floating player") { actions.floating() }
        bookmarkShortcut = addShortcut(shortcutInner, "bookmark", "Save bookmark") { actions.bookmark() }
        addShortcut(shortcutInner, "headphones", "Background play") { actions.listening() }
        addShortcut(shortcutInner, "history", "Sleep timer") { actions.timer() }
        addShortcut(shortcutInner, "repeat", "Repeat video") { actions.repeat() }
    }

    fun transportOverlay(): View = overlay

    fun shortcutRowView(): View = shortcutInner

    fun touchesSeek(rawX: Int, rawY: Int): Boolean {
        val rect = android.graphics.Rect()
        return seekBar.isShown && seekBar.getGlobalVisibleRect(rect) && rect.contains(rawX, rawY)
    }

    fun applyTheme(newTheme: YoutoTheme) {
        val changed = theme.dark != newTheme.dark
        theme = newTheme
        setBackgroundColor(newTheme.bg)
        if (changed) {
            for (i in 0 until shortcutInner.childCount) {
                val cell = shortcutInner.getChildAt(i) as? FrameLayout ?: continue
                val icon = cell.getChildAt(0) as? YoutoLineIcon ?: continue
                val isFilled = (cell == bookmarkShortcut) && (cell.tag == true)
                icon.setAppearance(newTheme.fg, isFilled)
            }
        }
    }

    fun setFullscreenControls(fullscreen: Boolean) {
        if (fullscreenControls == fullscreen) return
        fullscreenControls = fullscreen
        val btnW = dp(if (fullscreen) 62 else 48)
        val btnH = dp(if (fullscreen) 62 else 52)
        val iconPx = dp(if (fullscreen) 28 else 23)
        val buttons = arrayOf(rewindBtn, previousBtn, nextBtn, forwardBtn)
        for (btn in buttons) {
            btn.layoutParams = LayoutParams(btnW, btnH)
            if (btn.childCount > 0) {
                btn.getChildAt(0).layoutParams = FrameLayout.LayoutParams(iconPx, iconPx, Gravity.CENTER)
            }
        }
        val playSize = dp(if (fullscreen) 62 else 52)
        val playMargin = dp(if (fullscreen) 18 else 8)
        playBtn.layoutParams = LayoutParams(playSize, playSize).apply {
            setMargins(playMargin, 0, playMargin, 0)
        }
        resizePlayIcon()
        transport.layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(if (fullscreen) 88 else 60), Gravity.CENTER)
        clockTv.textSize = if (fullscreen) 15f else 12f
    }

    private fun resizePlayIcon() {
        if (playBtn.childCount > 0) {
            val sz = dp(if (fullscreenControls) 34 else 28)
            playBtn.getChildAt(0).layoutParams = FrameLayout.LayoutParams(sz, sz, Gravity.CENTER)
        }
    }

    fun update(
        isPlayingNow: Boolean,
        posSeconds: Float,
        durSeconds: Float,
        canPrevious: Boolean,
        canNext: Boolean,
        bookmarked: Boolean
    ) {
        if (playing != isPlayingNow || playBtn.childCount == 0) {
            playing = isPlayingNow
            playBtn.removeAllViews()
            playBtn.addView(
                YoutoLineIcon(context, if (playing) "pause" else "play", -1, false),
                FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER)
            )
            resizePlayIcon()
        }
        updateCenter()
        playBtn.contentDescription = if (playing) "Pause video" else "Play video"
        position = posSeconds
        val safeDur = if (durSeconds.isNaN() || durSeconds.isInfinite()) 0f else max(0f, durSeconds)
        duration = safeDur
        seekBar.isEnabled = safeDur > 0f
        if (duration <= 0f) {
            finishScrub(false)
        }
        if (!dragging) {
            syncTimeline()
        }
        previousBtn.isEnabled = canPrevious
        previousBtn.alpha = if (canPrevious) 1f else 0.3f
        nextBtn.isEnabled = canNext
        nextBtn.alpha = if (canNext) 1f else 0.3f

        if (bookmarked != (bookmarkShortcut.tag as? Boolean)) {
            bookmarkShortcut.tag = bookmarked
            bookmarkShortcut.removeAllViews()
            bookmarkShortcut.addView(
                YoutoLineIcon(context, "bookmark", theme.fg, bookmarked),
                FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
            )
        }
    }

    fun setOverlayEnabled(enabled: Boolean) {
        if (enabled && overlayEnabled && overlay.visibility == View.VISIBLE) return
        if (!enabled) {
            finishScrub(false)
        }
        overlayEnabled = enabled
        handler.removeCallbacks(hideRunnable)
        overlay.visibility = if (enabled) View.VISIBLE else View.GONE
        if (enabled && (chromeVisible || endScreenInteraction)) {
            showTransport()
        } else {
            updateCenter()
        }
    }

    fun setEndScreenInteraction(ended: Boolean) {
        if (endScreenInteraction == ended) return
        endScreenInteraction = ended
        handler.removeCallbacks(hideRunnable)
        overlay.visibility = if (overlayEnabled) View.VISIBLE else View.GONE
        if (ended && overlayEnabled) {
            chromeVisible = true
            showTransport()
        } else if (overlayEnabled) {
            updateCenter()
        }
    }

    fun setTopSettingLabels(quality: String, speed: String) {
        qualityTv.text = if (quality.startsWith("Auto (")) "Auto" else quality
        speedTv.text = speed
        qualityTv.contentDescription = "Video quality: $quality"
        speedTv.contentDescription = "Playback speed: $speed"
    }

    fun showTransport() {
        if (!overlayEnabled) return
        initial.visibility = View.GONE
        chromeVisible = true
        chrome.animate().cancel()
        chrome.visibility = View.VISIBLE
        chrome.alpha = 1f
        handler.removeCallbacks(hideRunnable)
        if (!dragging && !endScreenInteraction) {
            handler.postDelayed(hideRunnable, 3000L)
        }
    }

    fun startTrack() {
        finishScrub(false)
        embedCenterVisible = false
        handler.removeCallbacks(hideRunnable)
        chrome.animate().cancel()
        chromeVisible = false
        chrome.visibility = View.INVISIBLE
        starting = true
        setLoading(true)
    }

    fun setLoading(loadingNow: Boolean) {
        if (loadingNow && spinner.visibility != View.VISIBLE && !dragging) {
            handler.removeCallbacks(hideRunnable)
            chrome.animate().cancel()
            chromeVisible = false
            chrome.visibility = View.INVISIBLE
        }
        spinner.visibility = if (loadingNow) View.VISIBLE else View.GONE
        if (!loadingNow && starting) {
            starting = false
        }
        updateCenter()
    }

    fun setEmbedCenterVisible(visible: Boolean) {
        if (embedCenterVisible == visible) return
        embedCenterVisible = visible
        updateCenter()
    }

    fun release() {
        finishScrub(false)
        seekBar.resetLift()
        handler.removeCallbacksAndMessages(null)
        chrome.animate().cancel()
    }

    private fun updateCenter() {
        val activeLoad = playing || starting || spinner.visibility == View.VISIBLE
        val hideNative = embedCenterVisible && !(playing && !starting && spinner.visibility != View.VISIBLE)
        val a = if (hideNative) 0f else 1f
        playBtn.alpha = a
        initial.alpha = a
        initial.visibility = if (!chromeVisible && (starting || spinner.visibility == View.VISIBLE || !playing)) {
            View.VISIBLE
        } else {
            View.GONE
        }
        initialPause.visibility = View.GONE
        initialPlay.visibility = if (activeLoad) View.GONE else View.VISIBLE
        initial.contentDescription = if (activeLoad) "Pause video" else "Play video"
    }

    private fun hideChrome() {
        chromeVisible = false
        updateCenter()
        chrome.animate()
            .alpha(0f)
            .setDuration(160L)
            .withEndAction {
                if (!chromeVisible) {
                    chrome.visibility = View.INVISIBLE
                }
            }
            .start()
    }

    private fun targetTime(): Float {
        return (dragDuration * seekBar.progress) / seekBar.max.coerceAtLeast(1)
    }

    private fun finishScrub(commit: Boolean) {
        if (!dragging) return
        val seekTarget = min(duration, targetTime())
        dragging = false
        scrubPreview.visibility = View.INVISIBLE
        timeRow.visibility = View.VISIBLE
        transport.visibility = View.VISIBLE
        seekBar.setLifted(false)
        if (commit && duration > 0f) {
            showClock(seekTarget)
            actions.seek(seekTarget)
        } else {
            syncTimeline()
        }
        showTransport()
    }

    private fun showClock(sec: Float) {
        val formatted = "${formatTime(sec)} / ${if (duration > 0f) formatTime(duration) else "--:--"}"
        if (formatted == displayedClock) return
        displayedClock = formatted
        clockTv.text = formatted
    }

    private fun syncTimeline() {
        seekBar.progress = if (duration > 0f) {
            ((position / duration) * seekBar.max).roundToInt()
        } else {
            0
        }
        showClock(position)
    }

    private fun jumpBy(deltaSeconds: Int) {
        if (duration > 0f) {
            actions.seek(max(0f, min(duration, position + deltaSeconds)))
        }
        showTransport()
    }

    private fun applyButtonSurface(frame: FrameLayout, filled: Boolean) {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (filled) -1728053248 else 0)
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(-1)
        }
        frame.background = RippleDrawable(ColorStateList.valueOf(1157627903), bg, mask)
    }

    private fun iconButton(icon: String, desc: String, onClick: () -> Unit): FrameLayout {
        return FrameLayout(context).apply {
            addView(
                YoutoLineIcon(context, icon, -1, false),
                FrameLayout.LayoutParams(dp(23), dp(23), Gravity.CENTER)
            )
            contentDescription = desc
            isFocusable = true
            setOnClickListener {
                onClick()
                showTransport()
            }
        }
    }

    private fun skipButton(delta: Int): FrameLayout {
        return iconButton(
            if (delta < 0) "seek-back" else "seek-forward",
            if (delta < 0) "Rewind 10 seconds" else "Forward 10 seconds"
        ) {
            jumpBy(delta)
        }
    }

    private fun addShortcut(parent: LinearLayout, icon: String, desc: String, onClick: () -> Unit): FrameLayout {
        return FrameLayout(context).apply {
            addView(
                YoutoLineIcon(context, icon, theme.fg, false),
                FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
            )
            isFocusable = true
            contentDescription = desc
            background = RippleDrawable(ColorStateList.valueOf(620756991), null, null)
            setOnClickListener { onClick() }
            parent.addView(this, LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
    }

    private fun dp(value: Int): Int = YoutoTheme.dp(context, value)
}
