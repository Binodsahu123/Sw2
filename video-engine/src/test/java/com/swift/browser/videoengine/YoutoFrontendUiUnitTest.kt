package com.swift.browser.videoengine

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import com.swift.browser.videoengine.youtube.YoutoBottomNavBar
import com.swift.browser.videoengine.youtube.YoutoEdgeSeekBar
import com.swift.browser.videoengine.youtube.YoutoFullscreenViewport
import com.swift.browser.videoengine.youtube.YoutoLineIcon
import com.swift.browser.videoengine.youtube.YoutoReferenceControlsView
import com.swift.browser.videoengine.youtube.YoutoSpaceRootView
import com.swift.browser.videoengine.youtube.YoutoTheme
import com.swift.browser.videoengine.youtube.YoutoViewportMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class YoutoFrontendUiUnitTest {

    @Test
    fun testYoutoThemePalettesAndAllLineIconsRenderWithoutError() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val darkTheme = YoutoTheme(ctx, forceDark = true)
        val lightTheme = YoutoTheme(ctx, forceDark = false)

        assertTrue(darkTheme.dark)
        assertEquals(-15921907, darkTheme.bg)
        assertEquals(-15000805, darkTheme.card)
        assertEquals(-13027015, darkTheme.navPillSelected)
        assertFalse(lightTheme.dark)
        assertEquals(-1, lightTheme.bg)

        val icons = listOf(
            "home", "shorts", "subscriptions", "user",
            "seek-back", "seek-forward", "previous", "next",
            "play", "pause", "down", "captions", "fullscreen",
            "more-vertical", "headphones", "pip", "repeat",
            "history", "clock", "bookmark", "close", "check",
            "chevron", "search", "sound", "settings", "open", "fit",
            "cast", "reload", "back", "youtube", "menu", "lock-player"
        )
        val bmp = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        for (kind in icons) {
            for (filled in listOf(false, true)) {
                val icon = YoutoLineIcon(ctx, kind, darkTheme.fg, filled)
                icon.measure(
                    View.MeasureSpec.makeMeasureSpec(48, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(48, View.MeasureSpec.EXACTLY)
                )
                icon.layout(0, 0, 48, 48)
                icon.draw(canvas)
            }
        }
        bmp.recycle()
    }

    @Test
    fun testYoutoBottomNavBarSelectionAndTouchObservation() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val navigatedUrls = mutableListOf<String>()
        val nav = YoutoBottomNavBar(ctx, 0) { url -> navigatedUrls.add(url) }

        assertEquals(4, nav.childCount)
        assertEquals(0, nav.currentSelected())

        nav.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(168, View.MeasureSpec.EXACTLY)
        )
        nav.layout(0, 0, 1080, 168)

        // Tapping currently selected tab 0 should not trigger navigation
        nav.getChildAt(0).performClick()
        assertTrue(navigatedUrls.isEmpty())

        // Tapping tab 1 ("Shorts") should dispatch m.youtube.com/shorts
        nav.getChildAt(1).performClick()
        assertEquals(listOf("https://m.youtube.com/shorts"), navigatedUrls)

        nav.select(2)
        assertEquals(2, nav.currentSelected())

        // Scroll touch sequence should be accepted smoothly by observe()
        val down = MotionEvent.obtain(0L, 10L, MotionEvent.ACTION_DOWN, 300f, 500f, 0)
        val moveUp = MotionEvent.obtain(0L, 30L, MotionEvent.ACTION_MOVE, 300f, 380f, 0)
        val up = MotionEvent.obtain(0L, 50L, MotionEvent.ACTION_UP, 300f, 380f, 0)
        nav.observe(down)
        nav.observe(moveUp)
        nav.observe(up)
        down.recycle()
        moveUp.recycle()
        up.recycle()
    }

    @Test
    fun testEdgeSeekBarAndViewportMathAndFullscreenViewport() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        var canceled = false
        val seek = YoutoEdgeSeekBar(ctx) { canceled = true }
        seek.max = 1000
        seek.progress = 500
        seek.measure(
            View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(48, View.MeasureSpec.EXACTLY)
        )
        seek.layout(0, 0, 1000, 48)
        assertEquals(500f, seek.thumbX(), 0.01f)

        seek.preview.showTime(125f)
        assertEquals("02:05", seek.preview.label)
        assertEquals(View.VISIBLE, seek.preview.visibility)

        val bmp = Bitmap.createBitmap(1000, 48, Bitmap.Config.ARGB_8888)
        seek.draw(Canvas(bmp))
        bmp.recycle()
        assertFalse(canceled)

        // Viewport math parity
        assertEquals(607, YoutoViewportMath.heightForWidth(1080))
        val fit = YoutoViewportMath.calculate(2400, 1080, fill = false)
        assertEquals(1080, fit[1])
        assertEquals(1920, fit[0])
        val fill = YoutoViewportMath.calculate(2400, 1080, fill = true)
        assertEquals(2400, fill[0])
        assertEquals(1350, fill[1])
        assertTrue(YoutoViewportMath.shouldDismissSwipe(120f, 400f, 0f))
        assertFalse(YoutoViewportMath.shouldDismissSwipe(10f, 400f, 0f))

        // Fullscreen viewport Fit / Fill toggle
        val fs = YoutoFullscreenViewport(ctx)
        assertFalse(fs.isFill())
        fs.setFillMode(true)
        assertTrue(fs.isFill())
    }

    @Test
    fun testReferenceControlsViewAndSpaceRootInflation() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        var toggled = false
        var minimized = false
        var seekTarget = -1f

        val controls = YoutoReferenceControlsView(
            activity,
            object : YoutoReferenceControlsView.Actions {
                override fun toggle() { toggled = true }
                override fun seek(seconds: Float) { seekTarget = seconds }
                override fun previous() = Unit
                override fun next() = Unit
                override fun floating() = Unit
                override fun listening() = Unit
                override fun repeat() = Unit
                override fun bookmark() = Unit
                override fun timer() = Unit
                override fun minimize() { minimized = true }
                override fun fullscreen() = Unit
                override fun settings() = Unit
                override fun quality() = Unit
                override fun speed() = Unit
                override fun captions() = Unit
            }
        )

        assertEquals("00:00", YoutoReferenceControlsView.formatTime(0f))
        assertEquals("03:45", YoutoReferenceControlsView.formatTime(225f))
        assertEquals("1:01:05", YoutoReferenceControlsView.formatTime(3665f))

        controls.setTopSettingLabels("Auto (720p)", "1.5x")
        controls.setOverlayEnabled(true)
        controls.showTransport()
        controls.update(
            isPlayingNow = true,
            posSeconds = 30f,
            durSeconds = 120f,
            canPrevious = true,
            canNext = true,
            bookmarked = true
        )
        controls.setFullscreenControls(true)
        controls.release()
        assertFalse(toggled)
        assertFalse(minimized)
        assertEquals(-1f, seekTarget, 0.001f)

        // Verify full stage root inflates cleanly without crashing
        val stage = YoutoSpaceRootView(
            context = activity,
            activity = activity,
            lifecycleOwner = null,
            onExitSpace = {},
            onControllerChanged = {}
        )
        assertTrue(stage.childCount >= 4)
        assertEquals(FrameLayout.LayoutParams::class.java, stage.browseWebView.layoutParams::class.java)
        stage.destroyAll()
    }

    @Test
    fun testYoutoBottomSheetsShowAndDismissWithoutError() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()

        var selectedChoice = -1
        val languages = listOf(
            "English original",
            "Hindi · Auto-dubbed",
            "Spanish",
            "French",
            "German",
            "Japanese (auto-generated)",
            "Korean",
            "Portuguese",
            "Arabic",
            "Italian"
        )
        val optDialog = com.swift.browser.videoengine.youtube.YoutoBottomSheets.showOptionSheet(
            activity = activity,
            title = "Audio track",
            items = languages,
            selectedIndex = 1,
            searchable = true
        ) { idx -> selectedChoice = idx }
        assertTrue(optDialog.isShowing)
        optDialog.dismiss()
        assertFalse(optDialog.isShowing)
        assertEquals(-1, selectedChoice)

        var startedMinutes = -1
        val sleepDialog = com.swift.browser.videoengine.youtube.YoutoBottomSheets.showSleepTimerSheet(
            activity = activity,
            hasActiveTimer = true,
            onStartMinutes = { m -> startedMinutes = m },
            onCancelTimer = {}
        )
        assertTrue(sleepDialog.isShowing)
        sleepDialog.dismiss()
        assertFalse(sleepDialog.isShowing)
        assertEquals(-1, startedMinutes)

        val settingsDialog = com.swift.browser.videoengine.youtube.YoutoBottomSheets.showSettingsSheet(
            activity = activity,
            maxScrollHeightPx = 600,
            rows = listOf(
                com.swift.browser.videoengine.youtube.YoutoBottomSheets.SettingsRowItem("repeat", "Repeat · Off") {}
            )
        )
        assertTrue(settingsDialog.isShowing)
        settingsDialog.dismiss()
        assertFalse(settingsDialog.isShowing)
    }
}
