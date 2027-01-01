package com.swift.browser.videoengine.youtube

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.DialogInterface
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.AbsListView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.graphics.ColorUtils
import androidx.core.widget.TextViewCompat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 1:1 Kotlin port of Youto's custom theme palette (`UiTheme.java`).
 */
class YoutoTheme(context: Context, forceDark: Boolean? = null) {
    val dark: Boolean = forceDark ?: ((context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES)
    val bg: Int = if (dark) -15921907 else -1
    val fg: Int = if (dark) -657931 else -15921907
    val card: Int = if (dark) -15000805 else -723724
    val muted: Int = if (dark) -6250336 else -10066330
    val border: Int = if (dark) -13290187 else -2565928

    val sheetSurface: Int = if (dark) -15197925 else -1
    val sheetField: Int = if (dark) -14145234 else -920843
    val sheetHandle: Int = if (dark) -11315878 else -2697254
    val sheetAccent: Int = if (dark) -26535 else -5618420
    val sheetSelectedBg: Int = if (dark) -13618890 else -4383
    val navPillSelected: Int = if (dark) -13027015 else -1710617
    val navUnselected: Int = if (dark) -3092270 else -12303288

    companion object {
        fun dp(context: Context, value: Int): Int {
            return (value * context.resources.displayMetrics.density).roundToInt()
        }

        fun dpF(context: Context, value: Float): Int {
            return (value * context.resources.displayMetrics.density).roundToInt()
        }
    }
}

/**
 * 1:1 Kotlin port of Youto's custom 24x24 Canvas vector icon view (`LineIcon.java`).
 */
class YoutoLineIcon(
    context: Context,
    private val kind: String,
    color: Int,
    filled: Boolean = false
) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val arcRect = RectF()
    private var iconColor: Int = color
    private var iconFilled: Boolean = filled

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun setAppearance(color: Int, filled: Boolean) {
        if (iconColor == color && iconFilled == filled) return
        iconColor = color
        iconFilled = filled
        invalidate()
    }

    private fun drawPoly(canvas: Canvas, vararg pts: Float) {
        if (pts.size < 4) return
        val path = Path()
        path.moveTo(pts[0], pts[1])
        var i = 2
        while (i < pts.size - 1) {
            path.lineTo(pts[i], pts[i + 1])
            i += 2
        }
        canvas.drawPath(path, p)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.save()
        val side = min(width, height).toFloat()
        canvas.translate((width - side) / 2f, (height - side) / 2f)
        val scale = side / 24f
        canvas.scale(scale, scale)

        p.color = iconColor
        p.strokeWidth = 1.65f
        p.strokeJoin = Paint.Join.ROUND
        p.strokeCap = Paint.Cap.ROUND
        p.style = Paint.Style.STROKE

        val isBright = ColorUtils.calculateLuminance(iconColor) > 0.5
        val contrastColor = if (isBright) -16777216 else -1

        when (kind) {
            "headphones" -> {
                arcRect.set(4f, 3f, 20f, 19f)
                canvas.drawArc(arcRect, 180f, 180f, false, p)
                drawPoly(canvas, 4f, 11f, 4f, 18f)
                drawPoly(canvas, 20f, 11f, 20f, 18f)
                canvas.drawRoundRect(3f, 12f, 7f, 21f, 2f, 2f, p)
                canvas.drawRoundRect(17f, 12f, 21f, 21f, 2f, 2f, p)
            }
            "lock-player" -> {
                canvas.drawRoundRect(5f, 10f, 19f, 21f, 3f, 3f, p)
                arcRect.set(8f, 3f, 16f, 14f)
                canvas.drawArc(arcRect, 180f, 180f, false, p)
                drawPoly(canvas, 8f, 8f, 8f, 10f)
                drawPoly(canvas, 16f, 8f, 16f, 10f)
                drawPoly(canvas, 12f, 14f, 12f, 17f)
            }
            "seek-forward", "seek-back" -> {
                val forward = kind == "seek-forward"
                canvas.save()
                if (forward) {
                    canvas.translate(24f, 0f)
                    canvas.scale(-1f, 1f)
                }
                arcRect.set(3f, 4f, 21f, 22f)
                canvas.drawArc(arcRect, -90f, 300f, false, p)
                drawPoly(canvas, 11f, 0.8f, 7.8f, 4f, 11f, 7.2f)
                drawPoly(canvas, 7.8f, 4f, 12f, 4f)
                canvas.restore()
                p.style = Paint.Style.FILL
                p.typeface = Typeface.DEFAULT_BOLD
                p.textSize = 8.5f
                p.textAlign = Paint.Align.CENTER
                canvas.drawText("10", 12f, 17f, p)
            }
            "previous" -> {
                drawPoly(canvas, 5f, 5f, 5f, 19f)
                drawPoly(canvas, 19f, 5f, 8f, 12f, 19f, 19f, 19f, 5f)
            }
            "youtube" -> {
                p.style = Paint.Style.FILL
                canvas.drawRoundRect(1f, 4f, 23f, 20f, 5f, 5f, p)
                p.color = contrastColor
                val tri = Path().apply {
                    moveTo(10f, 8f)
                    lineTo(16f, 12f)
                    lineTo(10f, 16f)
                    close()
                }
                canvas.drawPath(tri, p)
            }
            "reload" -> {
                arcRect.set(4f, 4f, 20f, 20f)
                canvas.drawArc(arcRect, 25f, 295f, false, p)
                drawPoly(canvas, 21f, 4f, 21f, 10f, 15f, 10f)
            }
            "repeat" -> {
                drawPoly(canvas, 4f, 9f, 4f, 5f, 21f, 5f, 17f, 1f)
                drawPoly(canvas, 21f, 15f, 21f, 19f, 4f, 19f, 8f, 23f)
            }
            "search" -> {
                canvas.drawCircle(10f, 10f, 6.5f, p)
                drawPoly(canvas, 15f, 15f, 21f, 21f)
            }
            "shorts" -> {
                val outer = Path().apply {
                    moveTo(7.2f, 5.1f)
                    lineTo(14.7f, 1.8f)
                    cubicTo(20.4f, -0.4f, 23.0f, 7.3f, 17.7f, 9.6f)
                    lineTo(16.5f, 10.1f)
                    cubicTo(21.6f, 10.4f, 22.4f, 16.9f, 17.0f, 19.1f)
                    lineTo(9.3f, 22.2f)
                    cubicTo(3.6f, 24.4f, 1.0f, 16.7f, 6.3f, 14.4f)
                    lineTo(7.5f, 13.9f)
                    cubicTo(2.4f, 13.6f, 1.6f, 7.3f, 7.2f, 5.1f)
                    close()
                }
                if (iconFilled) p.style = Paint.Style.FILL
                canvas.drawPath(outer, p)
                if (iconFilled) p.color = contrastColor
                p.style = Paint.Style.FILL
                val playTri = Path().apply {
                    moveTo(10f, 8.6f)
                    lineTo(15.6f, 12f)
                    lineTo(10f, 15.4f)
                    close()
                }
                canvas.drawPath(playTri, p)
            }
            "captions" -> {
                canvas.drawRoundRect(2f, 5f, 22f, 19f, 2f, 2f, p)
                drawPoly(canvas, 10f, 9f, 6f, 9f, 6f, 15f, 10f, 15f)
                drawPoly(canvas, 18f, 9f, 14f, 9f, 14f, 15f, 18f, 15f)
            }
            "fit" -> {
                drawPoly(canvas, 2f, 9f, 2f, 4.5f, 6.5f, 4.5f)
                drawPoly(canvas, 17.5f, 4.5f, 22f, 4.5f, 22f, 9f)
                drawPoly(canvas, 2f, 15f, 2f, 19.5f, 6.5f, 19.5f)
                drawPoly(canvas, 17.5f, 19.5f, 22f, 19.5f, 22f, 15f)
                canvas.drawRoundRect(6.2f, 8.5f, 17.8f, 15.5f, 1.2f, 1.2f, p)
            }
            "pip" -> {
                canvas.drawRoundRect(2f, 4f, 22f, 20f, 2f, 2f, p)
                p.style = Paint.Style.FILL
                canvas.drawRoundRect(12f, 11f, 20f, 18f, 1f, 1f, p)
            }
            "back" -> drawPoly(canvas, 15f, 5f, 8f, 12f, 15f, 19f)
            "cast" -> {
                drawPoly(canvas, 3f, 9f, 3f, 4f, 21f, 4f, 21f, 19f, 15f, 19f)
                arcRect.set(-4f, 10f, 14f, 28f)
                canvas.drawArc(arcRect, 270f, 90f, false, p)
                arcRect.set(-1f, 13f, 8f, 22f)
                canvas.drawArc(arcRect, 270f, 90f, false, p)
                p.style = Paint.Style.FILL
                canvas.drawCircle(3f, 20f, 1.4f, p)
            }
            "down" -> drawPoly(canvas, 5f, 8f, 12f, 15f, 19f, 8f)
            "home" -> {
                if (iconFilled) p.style = Paint.Style.FILL
                val homePath = Path().apply {
                    moveTo(3f, 10f)
                    lineTo(12f, 2.8f)
                    lineTo(21f, 10f)
                    lineTo(21f, 21f)
                    lineTo(14.8f, 21f)
                    lineTo(14.8f, 14f)
                    lineTo(9.2f, 14f)
                    lineTo(9.2f, 21f)
                    lineTo(3f, 21f)
                    close()
                }
                canvas.drawPath(homePath, p)
            }
            "menu" -> {
                p.style = Paint.Style.FILL
                for (i in 0 until 3) {
                    canvas.drawCircle((i * 7 + 5).toFloat(), 12f, 1.8f, p)
                }
            }
            "next" -> {
                drawPoly(canvas, 19f, 5f, 19f, 19f)
                drawPoly(canvas, 5f, 5f, 16f, 12f, 5f, 19f, 5f, 5f)
            }
            "open" -> {
                drawPoly(canvas, 5f, 19f, 19f, 5f)
                drawPoly(canvas, 6f, 5f, 19f, 5f, 19f, 18f)
            }
            "play" -> {
                p.style = Paint.Style.FILL
                val tri = Path().apply {
                    moveTo(8f, 4f)
                    lineTo(21f, 12f)
                    lineTo(8f, 20f)
                    close()
                }
                canvas.drawPath(tri, p)
            }
            "user" -> {
                canvas.drawCircle(12f, 7f, 4f, p)
                arcRect.set(3f, 12f, 21f, 28f)
                canvas.drawArc(arcRect, 180f, 180f, false, p)
            }
            "check" -> drawPoly(canvas, 4f, 12f, 10f, 18f, 20f, 6f)
            "clock", "history" -> {
                canvas.drawCircle(12f, 12f, 9f, p)
                drawPoly(canvas, 12f, if (kind == "clock") 7f else 6f, 12f, 12f, if (kind == "clock") 15f else 16f, 14f)
            }
            "close" -> {
                drawPoly(canvas, 6f, 6f, 18f, 18f)
                drawPoly(canvas, 18f, 6f, 6f, 18f)
            }
            "pause" -> {
                p.strokeWidth = 4f
                drawPoly(canvas, 8f, 5f, 8f, 19f)
                drawPoly(canvas, 16f, 5f, 16f, 19f)
            }
            "sound" -> {
                drawPoly(canvas, 3f, 9f, 7f, 9f, 13f, 4f, 13f, 20f, 7f, 15f, 3f, 15f, 3f, 9f)
                arcRect.set(8f, 5f, 21f, 19f)
                canvas.drawArc(arcRect, -65f, 130f, false, p)
                arcRect.set(8f, 1f, 25f, 23f)
                canvas.drawArc(arcRect, -65f, 130f, false, p)
            }
            "speed" -> {
                arcRect.set(2.5f, 4f, 21.5f, 23f)
                canvas.drawArc(arcRect, 145f, 250f, false, p)
                drawPoly(canvas, 4.2f, 19f, 6.4f, 19f)
                drawPoly(canvas, 17.6f, 19f, 19.8f, 19f)
                drawPoly(canvas, 6.4f, 9.3f, 7.6f, 10.2f)
                drawPoly(canvas, 12f, 6.6f, 12f, 8f)
                drawPoly(canvas, 12f, 14.5f, 17.5f, 8.7f)
                p.style = Paint.Style.FILL
                canvas.drawCircle(12f, 14.5f, 1.9f, p)
            }
            "fullscreen" -> {
                drawPoly(canvas, 3f, 9f, 3f, 3f, 9f, 3f)
                drawPoly(canvas, 15f, 3f, 21f, 3f, 21f, 9f)
                drawPoly(canvas, 21f, 15f, 21f, 21f, 15f, 21f)
                drawPoly(canvas, 9f, 21f, 3f, 21f, 3f, 15f)
            }
            "quality" -> {
                canvas.drawRoundRect(2f, 4f, 22f, 20f, 2.5f, 2.5f, p)
                drawPoly(canvas, 6f, 9f, 18f, 9f)
                drawPoly(canvas, 6f, 15f, 18f, 15f)
                drawPoly(canvas, 10f, 7f, 10f, 11f)
                drawPoly(canvas, 15f, 13f, 15f, 17f)
            }
            "chevron" -> drawPoly(canvas, 9f, 6f, 15f, 12f, 9f, 18f)
            "more-vertical" -> {
                p.style = Paint.Style.FILL
                for (i in 0 until 3) {
                    canvas.drawCircle(12f, (i * 7 + 5).toFloat(), 1.8f, p)
                }
            }
            "settings" -> {
                canvas.drawCircle(12f, 12f, 3.3f, p)
                for (i in 0 until 8) {
                    canvas.save()
                    canvas.rotate(i * 45f, 12f, 12f)
                    canvas.drawLine(12f, 2.3f, 12f, 5f, p)
                    canvas.restore()
                }
                canvas.drawCircle(12f, 12f, 7f, p)
            }
            "subscriptions" -> {
                drawPoly(canvas, 7f, 2.5f, 17f, 2.5f)
                drawPoly(canvas, 4.5f, 5.5f, 19.5f, 5.5f)
                canvas.drawRoundRect(2.5f, 8.5f, 21.5f, 21f, 2.5f, 2.5f, p)
                p.style = Paint.Style.FILL
                val tri = Path().apply {
                    moveTo(10f, 11.5f)
                    lineTo(15.5f, 14.75f)
                    lineTo(10f, 18f)
                    close()
                }
                canvas.drawPath(tri, p)
            }
            "bookmark" -> {
                if (iconFilled) p.style = Paint.Style.FILL
                val bm = Path().apply {
                    moveTo(6f, 3f)
                    lineTo(18f, 3f)
                    lineTo(18f, 21f)
                    lineTo(12f, 17f)
                    lineTo(6f, 21f)
                    close()
                }
                canvas.drawPath(bm, p)
            }
            else -> canvas.drawCircle(12f, 12f, 8f, p)
        }
        canvas.restore()
    }
}

/**
 * 1:1 Kotlin port of Youto's flush red bottom seek bar (`EdgeSeekBar.java`).
 */
class YoutoEdgeSeekBar(
    context: Context,
    private val onCancelDrag: () -> Unit
) : SeekBar(context) {

    private val density: Float = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val liftAnim = ValueAnimator().apply {
        interpolator = DecelerateInterpolator()
        addUpdateListener { anim ->
            lift = anim.animatedValue as Float
            invalidate()
            if (preview.visibility == View.VISIBLE) {
                preview.invalidate()
            }
        }
    }

    var handlingTouch: Boolean = false
        private set

    private var lift: Float = 0f

    val preview: ScrubPreview = ScrubPreview(context)

    init {
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        setPadding(0, 0, 0, 0)
        background = null
        thumb = null
    }

    fun setLifted(lifted: Boolean) {
        liftAnim.cancel()
        val target = if (lifted) 1f else 0f
        if (!isAttachedToWindow || !ValueAnimator.areAnimatorsEnabled()) {
            lift = target
            invalidate()
        } else {
            liftAnim.setFloatValues(lift, target)
            liftAnim.duration = if (lifted) 110L else 90L
            liftAnim.start()
        }
    }

    fun resetLift() {
        liftAnim.cancel()
        lift = 0f
        invalidate()
    }

    fun thumbX(): Float {
        val m = max.coerceAtLeast(1)
        return width * (progress.toFloat() / m.toFloat())
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_CANCEL || event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            onCancelDrag()
        }
        handlingTouch = true
        return try {
            super.onTouchEvent(event)
        } finally {
            handlingTouch = false
        }
    }

    override fun onDetachedFromWindow() {
        onCancelDrag()
        liftAnim.cancel()
        lift = 0f
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return

        val barH = max(1, (density * ((lift * 3f) + 2f)).roundToInt())
        val hf = h.toFloat()
        val bottomY = hf - ((lift * (h - barH)) / 2f)
        val topY = bottomY - barH
        val tx = thumbX()

        paint.color = -1720158088
        canvas.drawRect(0f, topY, w.toFloat(), bottomY, paint)

        paint.color = -44205
        canvas.drawRect(0f, topY, tx, bottomY, paint)

        val thumbR = min(min(h, w) / 2f, density * ((lift * 3f) + 5f))
        val cx = max(thumbR, min(w.toFloat() - thumbR, tx))
        val cy = (hf - thumbR) - (((hf / 2f) - thumbR) * lift)
        if (lift > 0f) {
            paint.alpha = (lift * 64f).roundToInt()
            canvas.drawCircle(cx, cy, (density * 4f * lift) + thumbR, paint)
            paint.alpha = 255
        }
        canvas.drawCircle(cx, cy, thumbR, paint)
    }

    private fun dp(value: Int): Int = (value * density).roundToInt()

    inner class ScrubPreview(context: Context) : View(context) {
        private val previewPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val bounds = Rect()
        private val pill = RectF()
        private val halfHeight: Float
        private val baseline: Float
        private var halfWidth: Float = 0f
        private var wholeSecond: Int = -1
        var label: String = ""
            private set

        init {
            visibility = View.INVISIBLE
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            previewPaint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            previewPaint.textAlign = Paint.Align.CENTER
            previewPaint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, resources.displayMetrics)
            halfHeight = ((previewPaint.descent() - previewPaint.ascent()) / 2f) + dp(5)
            baseline = -(previewPaint.ascent() + previewPaint.descent()) / 2f
        }

        fun showTime(seconds: Float) {
            val secInt = seconds.toInt()
            if (secInt != wholeSecond) {
                wholeSecond = secInt
                val text = YoutoReferenceControlsView.formatTime(seconds)
                label = text
                halfWidth = (previewPaint.measureText(text) / 2f) + dp(11)
            }
            visibility = View.VISIBLE
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            if (!getLocalVisibleRect(bounds)) {
                bounds.set(0, 0, width, height)
            }
            val margin = dp(6).toFloat()
            val tx = thumbX()
            val anchorY = ((bounds.bottom - dp(43)) - halfHeight) - (dp(6) * lift)
            val scaleFactor = min((lift * 0.08f) + 0.92f, max(0f, bounds.width() - margin * 2f) / max(1f, halfWidth * 2f))
            val scaledHalfW = (halfWidth * scaleFactor) + margin
            val cx = max(bounds.left + scaledHalfW, min(bounds.right - scaledHalfW, tx))
            val cy = max(bounds.top + halfHeight + margin, anchorY)

            val saved = canvas.save()
            canvas.translate(cx, cy)
            canvas.scale(scaleFactor, scaleFactor)
            pill.set(-halfWidth, -halfHeight, halfWidth, halfHeight)
            previewPaint.color = -317188072
            canvas.drawRoundRect(pill, halfHeight, halfHeight, previewPaint)
            previewPaint.color = -1
            canvas.drawText(label, 0f, baseline, previewPaint)
            canvas.restoreToCount(saved)
        }
    }
}

/**
 * 1:1 Kotlin port of Youto's bottom navigation bar (`YouTubeNavBar.java`) with
 * scroll-to-capsule animation, selected pill indicator, and swipe-right home trigger.
 */
class YoutoBottomNavBar(
    context: Context,
    initialSelected: Int,
    private val onBrowseUrl: (String) -> Unit
) : LinearLayout(context) {

    companion object {
        val LABELS = arrayOf("Home", "Shorts", "Subscriptions", "You")
        val ICONS = arrayOf("home", "shorts", "subscriptions", "user")
        val PATHS = arrayOf("/", "/shorts", "/feed/subscriptions", "/feed/you")
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var palette: YoutoTheme? = null
    private var selected: Int = initialSelected

    private var onHomeSwipeListener: (() -> Unit)? = null
    private var aborted = false
    private var claimed = false
    private var possible = false
    private var downX = 0f
    private var downY = 0f

    private var tracking = false
    private var anchorX = 0f
    private var anchorY = 0f
    private var compact = false
    private var progress = 0f
    private var motion: ValueAnimator? = null

    init {
        setWillNotDraw(false)
        orientation = HORIZONTAL
        isBaselineAligned = false
        minimumHeight = dp(56)
        background = null

        for (i in LABELS.indices) {
            val item = LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER
                isFocusable = true
                contentDescription = LABELS[i]
            }
            item.addView(YoutoLineIcon(context, ICONS[i], 0, false), LayoutParams(dp(23), dp(23)))
            val tv = TextView(context).apply {
                text = LABELS[i]
                typeface = Typeface.SANS_SERIF
                gravity = Gravity.CENTER
                setSingleLine()
                setHorizontallyScrolling(false)
                includeFontPadding = false
                ellipsize = TextUtils.TruncateAt.END
                TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this, 9, 11, 1, TypedValue.COMPLEX_UNIT_SP)
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val tvLp = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(17)).apply {
                topMargin = dp(2)
            }
            item.addView(tv, tvLp)

            val targetUrl = YouTubeLinks.HOME_URL.trimEnd('/') + PATHS[i]
            item.setOnClickListener {
                if (i != selected) {
                    onBrowseUrl(targetUrl)
                }
            }
            addView(item, LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
        refreshTheme()
    }

    fun onHomeSwipe(listener: (() -> Unit)?) {
        onHomeSwipeListener = listener
    }

    fun currentSelected(): Int = selected

    fun compactProgress(): Float = progress

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val swipe = onHomeSwipeListener ?: return super.dispatchTouchEvent(ev)
        val action = ev.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            aborted = false
            claimed = false
            possible = true
            downX = ev.rawX
            downY = ev.rawY
            super.dispatchTouchEvent(ev)
            return true
        }
        val dx = ev.rawX - downX
        val dy = abs(ev.rawY - downY)
        if (ev.pointerCount > 1) {
            possible = false
            aborted = true
        }
        if (possible && action == MotionEvent.ACTION_MOVE && max(abs(dx), dy) > ViewConfiguration.get(context).scaledTouchSlop) {
            possible = false
            if (dx > dy * 1.5f) {
                claimed = true
                val cancel = MotionEvent.obtain(ev)
                cancel.action = MotionEvent.ACTION_CANCEL
                try {
                    super.dispatchTouchEvent(cancel)
                } finally {
                    cancel.recycle()
                }
            }
        }
        if (!claimed) {
            return super.dispatchTouchEvent(ev)
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            claimed = false
            val dt = (ev.eventTime - ev.downTime).coerceAtLeast(1L)
            val passedThreshold = dx > min(dp(80).toFloat(), width * 0.18f) || (dx > dp(32) && 1000f * dx > dt * dp(520))
            if (action == MotionEvent.ACTION_UP && !aborted && passedThreshold && dx > dy * 1.5f && isShown) {
                swipe()
            }
        }
        return true
    }

    fun select(index: Int) {
        val prev = selected
        if (index == prev || index < -1 || index >= LABELS.size) return
        selected = index
        if (prev >= 0) styleTab(prev)
        if (selected >= 0) styleTab(selected)
        invalidate()
    }

    fun observe(ev: MotionEvent) {
        val rx = ev.rawX
        val ry = ev.rawY
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tracking = true
                anchorX = rx
                anchorY = ry
            }
            MotionEvent.ACTION_MOVE -> {
                if (tracking && ev.pointerCount == 1) {
                    val dy = ry - anchorY
                    val minDist = dp(if (compact) 7 else 15)
                    if (abs(dy) < minDist || abs(dy) <= abs(rx - anchorX)) return
                    anchorX = rx
                    anchorY = ry
                    shrink(dy < 0f)
                }
            }
            else -> tracking = false
        }
    }

    private fun shrink(toCompact: Boolean) {
        if (compact == toCompact) return
        compact = toCompact
        motion?.cancel()
        val anim = ValueAnimator.ofFloat(progress, if (toCompact) 1f else 0f)
        motion = anim
        anim.duration = if (toCompact) 190L else 155L
        anim.interpolator = DecelerateInterpolator()
        anim.addUpdateListener {
            progress = it.animatedValue as Float
            invalidate()
        }
        anim.start()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val theme = palette ?: return
        if (childCount == 0) return

        val padH = dp(6) * progress
        val padV = dp(3) * progress
        val radius = dp(18) * progress

        paint.style = Paint.Style.FILL
        paint.color = ColorUtils.blendARGB(theme.bg, theme.card, progress)
        paint.alpha = 255 - (progress * 15f).roundToInt()
        canvas.drawRoundRect(padH, padV, width - padH, height - padV, radius, radius, paint)

        if (progress > 0f) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = resources.displayMetrics.density
            paint.color = if (theme.dark) 956301311 else 637534208
            paint.alpha = (paint.alpha * progress).roundToInt()
            canvas.drawRoundRect(padH, padV, width - padH, height - padV, radius, radius, paint)
            paint.style = Paint.Style.FILL
        }

        val sel = selected
        if (sel in 0 until childCount) {
            val child = getChildAt(sel)
            val cx = child.left + child.width * 0.5f
            val cy = (height * 0.5f) - dp(10)
            paint.color = theme.navPillSelected
            paint.alpha = 255
            canvas.drawRoundRect(cx - dp(22), cy - dp(14), cx + dp(22), cy + dp(14), dp(14).toFloat(), dp(14).toFloat(), paint)
        }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (changedView == this && visibility == View.VISIBLE && palette != null) {
            refreshTheme()
        }
    }

    fun refreshTheme() {
        val fresh = YoutoTheme(context)
        val cur = palette
        if (cur == null || cur.dark != fresh.dark) {
            palette = fresh
            val rippleColor = ColorStateList.valueOf(if (fresh.dark) 620756991 else 402653184)
            for (i in LABELS.indices) {
                getChildAt(i).background = RippleDrawable(rippleColor, null, null)
                styleTab(i)
            }
            invalidate()
        }
    }

    private fun styleTab(index: Int) {
        val theme = palette ?: return
        val isSel = index == selected
        val tint = if (isSel) theme.fg else theme.navUnselected
        val col = getChildAt(index) as? LinearLayout ?: return
        col.isSelected = isSel
        (col.getChildAt(0) as? YoutoLineIcon)?.setAppearance(tint, isSel)
        (col.getChildAt(1) as? TextView)?.setTextColor(tint)
    }

    private fun dp(value: Int): Int = YoutoTheme.dp(context, value)
}

/**
 * 1:1 port of `VideoViewportSize.java` and `SwipeThreshold.java`.
 */
object YoutoViewportMath {
    const val DEFAULT_ASPECT = 1.7777778f

    fun aspect(w: Int, h: Int): Float {
        if (w > 0 && h > 0) {
            val f = w.toFloat() / h.toFloat()
            if (f in 0.35f..4.0f && abs(f - DEFAULT_ASPECT) >= 0.015f) {
                return f
            }
        }
        return DEFAULT_ASPECT
    }

    fun heightForWidth(w: Int, aspect: Float = DEFAULT_ASPECT): Int {
        return if (aspect == DEFAULT_ASPECT) (w * 9) / 16 else (w / aspect).roundToInt()
    }

    fun restingHeight(w: Int, availableH: Int, reservedBottom: Int, aspect: Float = DEFAULT_ASPECT): Int {
        return max(1, min(heightForWidth(w, aspect), max(availableH / 3, availableH - reservedBottom)))
    }

    fun calculate(w: Int, h: Int, fill: Boolean, aspect: Float = DEFAULT_ASPECT): IntArray {
        if (w <= 0 || h <= 0) return intArrayOf(0, 0)
        val a = if (aspect == DEFAULT_ASPECT) 16.0 / 9.0 else aspect.toDouble()
        val targetH = if (fill) max(w / a, h.toDouble()) else min(w / a, h.toDouble())
        return intArrayOf((a * targetH).roundToInt(), targetH.roundToInt())
    }

    fun shouldDismissSwipe(translationDp: Float, heightDp: Float, velocityDpPerSec: Float): Boolean {
        if (heightDp <= 0f || velocityDpPerSec < -650f) return false
        val threshold = min(108f, max(42f, heightDp * 0.22f))
        return if (translationDp < threshold) {
            translationDp >= 20f && velocityDpPerSec >= 650f
        } else {
            true
        }
    }
}

/**
 * 1:1 Kotlin port of `FullscreenViewport.java` supporting Fit / Fill toggle and pinch-to-zoom.
 */
class YoutoFullscreenViewport(context: Context) : FrameLayout(context) {
    private val media = FrameLayout(context)
    private val toggle = TextView(context)
    private var aspect = YoutoViewportMath.DEFAULT_ASPECT
    private var fill = false
    private var pinchScale = 1f
    private var pinching = false

    private val gesture = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                pinchScale = 1f
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                pinchScale *= detector.scaleFactor
                if (pinchScale > 1.12f) {
                    setFillMode(true)
                } else if (pinchScale < 0.88f) {
                    setFillMode(false)
                }
                return true
            }
        }
    )

    var onFillChanged: ((Boolean) -> Unit)? = null

    init {
        setBackgroundColor(-16777216)
        clipChildren = true
        clipToPadding = true
        addView(media, LayoutParams(1, 1, Gravity.CENTER))

        toggle.textSize = 12f
        toggle.setTextColor(-1)
        toggle.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        toggle.gravity = Gravity.CENTER
        toggle.background = GradientDrawable().apply {
            setColor(-1289608670)
            cornerRadius = dp(22).toFloat()
        }
        toggle.setPadding(dp(16), 0, dp(16), 0)
        toggle.minWidth = dp(78)
        toggle.setOnClickListener {
            setFillMode(!fill)
            onFillChanged?.invoke(fill)
        }
        val toggleLp = LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44), Gravity.TOP or Gravity.END).apply {
            setMargins(dp(18), dp(16), dp(18), 0)
        }
        addView(toggle, toggleLp)
        updateLabel()
    }

    fun showVideo(view: View) {
        clearVideo()
        (view.parent as? ViewGroup)?.removeView(view)
        media.addView(view, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        updateLabel()
        requestLayout()
    }

    fun clearVideo() {
        media.removeAllViews()
        pinching = false
        updateLabel()
        requestLayout()
    }

    fun setFillMode(filled: Boolean) {
        if (fill == filled) return
        fill = filled
        updateLabel()
        requestLayout()
    }

    fun isFill(): Boolean = fill

    fun setMediaAspect(newAspect: Float) {
        if (aspect != newAspect) {
            aspect = newAspect
            requestLayout()
        }
    }

    private fun updateLabel() {
        toggle.text = if (fill) "Fit" else "Fill"
        toggle.contentDescription = if (fill) "Fit full video in screen" else "Fill screen, crop video edges"
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        val dims = YoutoViewportMath.calculate(w, h, fill, aspect)
        media.measure(
            MeasureSpec.makeMeasureSpec(dims[0], MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(dims[1], MeasureSpec.EXACTLY)
        )
        measureChildWithMargins(toggle, widthMeasureSpec, 0, heightMeasureSpec, 0)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val w = width
        val h = height
        val mw = media.measuredWidth
        val mh = media.measuredHeight
        val mx = (w - mw) / 2
        val my = (h - mh) / 2
        media.layout(mx, my, mx + mw, my + mh)

        val lp = toggle.layoutParams as LayoutParams
        val tr = w - lp.rightMargin
        val tt = lp.topMargin
        toggle.layout(tr - toggle.measuredWidth, tt, tr, tt + toggle.measuredHeight)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.pointerCount > 1 && !pinching) {
            pinching = true
            val cancel = MotionEvent.obtain(ev)
            cancel.action = MotionEvent.ACTION_CANCEL
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
        }
        gesture.onTouchEvent(ev)
        return if (!pinching) {
            super.dispatchTouchEvent(ev)
        } else {
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                pinching = false
            }
            true
        }
    }

    private fun dp(value: Int): Int = YoutoTheme.dp(context, value)
}

/**
 * 1:1 Kotlin port of `FullscreenWindow.java` managing landscape orientation & immersive system bars.
 */
class YoutoFullscreenWindow(private val activity: Activity) {
    private var active = false
    private var barsBehavior = 0
    private var cutoutMode = 0
    private var decorFlags = 0
    private var windowFlags = 0
    private var savedOrientation = 0

    @Suppress("DEPRECATION")
    fun enter() {
        if (active) return
        active = true
        val w = activity.window ?: return
        savedOrientation = activity.requestedOrientation
        windowFlags = w.attributes.flags
        decorFlags = w.decorView.systemUiVisibility
        w.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        if (Build.VERSION.SDK_INT >= 28) {
            val attrs = w.attributes
            cutoutMode = attrs.layoutInDisplayCutoutMode
            attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            w.attributes = attrs
        }
        if (Build.VERSION.SDK_INT >= 30) {
            w.insetsController?.let { ctrl ->
                barsBehavior = ctrl.systemBarsBehavior
                ctrl.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                ctrl.hide(WindowInsets.Type.systemBars())
            }
        } else {
            w.decorView.systemUiVisibility = decorFlags or 4102
        }
        activity.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    @Suppress("DEPRECATION")
    fun exit() {
        if (!active) return
        active = false
        val w = activity.window ?: return
        if ((windowFlags and WindowManager.LayoutParams.FLAG_FULLSCREEN) == 0) {
            w.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        }
        w.decorView.systemUiVisibility = decorFlags
        if (Build.VERSION.SDK_INT >= 28) {
            val attrs = w.attributes
            attrs.layoutInDisplayCutoutMode = cutoutMode
            w.attributes = attrs
        }
        if (Build.VERSION.SDK_INT >= 30) {
            w.insetsController?.let { ctrl ->
                ctrl.systemBarsBehavior = barsBehavior
                ctrl.show(WindowInsets.Type.systemBars())
            }
        }
        activity.requestedOrientation = savedOrientation
        w.decorView.requestApplyInsets()
    }
}

/**
 * 1:1 Kotlin port of `SwipePanel.java`, `BrowserSheet.java`, `OptionSheet.java`,
 * `SleepTimerSheet.java`, and `VideoOverlay.openSettings()` bottom sheet dialogs.
 */
object YoutoBottomSheets {

    private class SwipeBottomDialog(private val owner: Activity) : Dialog(owner) {
        private val density = owner.resources.displayMetrics.density
        private val slop = ViewConfiguration.get(owner).scaledTouchSlop
        private val location = IntArray(2)
        private var closing = false
        private var dragging = false
        private var surface: View? = null
        private var scrollableList: View? = null
        private var offset = 0f
        private var startX = 0f
        private var startY = 0f
        private var velocity: VelocityTracker? = null

        fun enableSwipe(panelView: View, handleView: View, accessibilityTitle: String) {
            surface = panelView
            handleView.contentDescription = "Swipe down to close $accessibilityTitle"
            handleView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            handleView.accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.isDismissable = true
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_DISMISS)
                }

                override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                    if (action == 1048576) {
                        cancel()
                        return true
                    }
                    return super.performAccessibilityAction(host, action, args)
                }
            }
        }

        private fun contains(v: View, x: Float, y: Float): Boolean {
            v.getLocationOnScreen(location)
            val l = location[0]
            val t = location[1]
            return x >= l && x < l + v.width && y >= t && y < t + v.height
        }

        private fun listAt(v: View, x: Float, y: Float): View? {
            if (!v.isShown || !contains(v, x, y)) return null
            if (v is ScrollView || v is AbsListView) return v
            if (v is ViewGroup) {
                for (i in v.childCount - 1 downTo 0) {
                    listAt(v.getChildAt(i), x, y)?.let { return it }
                }
            }
            return null
        }

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (closing) return true
            val surf = surface ?: return super.dispatchTouchEvent(ev)
            val action = ev.actionMasked
            val rx = ev.rawX
            val ry = ev.rawY
            if (action == MotionEvent.ACTION_DOWN) {
                resetGesture()
                if (contains(surf, rx, ry)) {
                    startX = rx
                    startY = ry
                    scrollableList = listAt(surf, rx, ry)
                    velocity = VelocityTracker.obtain()
                }
            }
            val vt = velocity ?: return super.dispatchTouchEvent(ev)
            vt.addMovement(ev)
            when (action) {
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (dragging) {
                        settle(false)
                        return true
                    }
                    resetGesture()
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging) {
                        val list = scrollableList
                        if (list != null && list.canScrollVertically(-1)) {
                            startX = rx
                            startY = ry
                        } else if (ry - startY > slop && ry - startY > abs(rx - startX) * 1.3f) {
                            dragging = true
                            surf.animate().cancel()
                            offset = surf.translationY
                            val cancel = MotionEvent.obtain(ev)
                            cancel.action = MotionEvent.ACTION_CANCEL
                            super.dispatchTouchEvent(cancel)
                            cancel.recycle()
                        }
                    }
                    if (dragging) {
                        surf.translationY = max(0f, (offset + ry) - startY - slop)
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        vt.computeCurrentVelocity(1000)
                        val dismiss = action == MotionEvent.ACTION_UP &&
                            YoutoViewportMath.shouldDismissSwipe(
                                surf.translationY / density,
                                surf.height / density,
                                vt.yVelocity / density
                            )
                        settle(dismiss)
                        return true
                    }
                    resetGesture()
                }
            }
            return super.dispatchTouchEvent(ev)
        }

        private fun resetGesture() {
            velocity?.recycle()
            velocity = null
            scrollableList = null
            dragging = false
        }

        private fun settle(dismiss: Boolean) {
            val surf = surface ?: return
            resetGesture()
            closing = dismiss
            val targetY = if (dismiss) surf.height + density * 16f else 0f
            val dur = ((min(1f, abs(targetY - surf.translationY) / max(1, surf.height)) * 100f) + 125f).toLong()
            surf.animate()
                .translationY(targetY)
                .setDuration(dur)
                .setInterpolator(PathInterpolator(0.2f, 0f, 0f, 1f))
                .withEndAction {
                    if (dismiss && isShowing) {
                        window?.setWindowAnimations(0)
                        cancel()
                    }
                }
                .start()
        }

        override fun onStop() {
            resetGesture()
            surface?.animate()?.cancel()
            super.onStop()
        }
    }

    private fun rounded(context: Context, color: Int, radiusDp: Int, strokeColor: Int? = null): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = YoutoTheme.dp(context, radiusDp).toFloat()
            if (strokeColor != null) {
                setStroke(YoutoTheme.dp(context, 1), strokeColor)
            }
        }
    }

    data class SettingsRowItem(
        val icon: String,
        val label: String,
        val onClick: () -> Unit
    )

    fun showSettingsSheet(
        activity: Activity,
        maxScrollHeightPx: Int,
        rows: List<SettingsRowItem>
    ): Dialog {
        val theme = YoutoTheme(activity)
        val dialog = SwipeBottomDialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, YoutoTheme.dp(activity, 12), 0, YoutoTheme.dp(activity, 16))
            background = GradientDrawable().apply {
                setColor(if (theme.dark) -15197925 else -526345)
                cornerRadius = YoutoTheme.dp(activity, 24).toFloat()
            }
        }

        val handleText = TextView(activity).apply {
            text = "\u2501\u2501\u2501"
            setTextColor(-4342339)
            textSize = 15f
            gravity = Gravity.CENTER
        }
        panel.addView(handleText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, YoutoTheme.dp(activity, 28)))

        val headerRow = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(YoutoTheme.dp(activity, 24), 0, YoutoTheme.dp(activity, 12), 0)
        }
        val titleTv = TextView(activity).apply {
            text = "Settings"
            textSize = 20f
            setTextColor(theme.fg)
        }
        headerRow.addView(titleTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val closeBtn = FrameLayout(activity).apply {
            addView(
                YoutoLineIcon(activity, "down", theme.fg, false),
                FrameLayout.LayoutParams(YoutoTheme.dp(activity, 22), YoutoTheme.dp(activity, 22), Gravity.CENTER)
            )
            contentDescription = "Close settings"
            isFocusable = true
            setOnClickListener { dialog.dismiss() }
        }
        headerRow.addView(closeBtn, LinearLayout.LayoutParams(YoutoTheme.dp(activity, 48), YoutoTheme.dp(activity, 48)))
        panel.addView(headerRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, YoutoTheme.dp(activity, 52)))

        val scroll = ScrollView(activity)
        val rowsColumn = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        for (item in rows) {
            val row = LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(YoutoTheme.dp(activity, 20), 0, YoutoTheme.dp(activity, 16), 0)
                contentDescription = item.label
                isFocusable = true
                background = RippleDrawable(
                    ColorStateList.valueOf(872384573),
                    null,
                    rounded(activity, -1, 12)
                )
                setOnClickListener {
                    dialog.dismiss()
                    item.onClick()
                }
            }
            row.addView(
                YoutoLineIcon(activity, item.icon, theme.fg, false),
                LinearLayout.LayoutParams(YoutoTheme.dp(activity, 22), YoutoTheme.dp(activity, 22))
            )
            val labelTv = TextView(activity).apply {
                text = item.label
                textSize = 16f
                setTextColor(theme.fg)
            }
            val labelLp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = YoutoTheme.dp(activity, 18)
            }
            row.addView(labelTv, labelLp)
            rowsColumn.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, YoutoTheme.dp(activity, 54)))
        }
        scroll.addView(rowsColumn)
        val clampedHeight = min(YoutoTheme.dp(activity, 432), max(YoutoTheme.dp(activity, 162), maxScrollHeightPx))
        panel.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, clampedHeight))

        dialog.setContentView(panel)
        dialog.enableSwipe(panel, handleText, "Settings")
        dialog.setCanceledOnTouchOutside(true)
        dialog.show()
        dialog.window?.let { w ->
            w.setBackgroundDrawableResource(android.R.color.transparent)
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            w.setGravity(Gravity.BOTTOM)
            w.setDimAmount(0.25f)
        }
        return dialog
    }

    fun showOptionSheet(
        activity: Activity,
        title: String,
        items: List<String>,
        selectedIndex: Int,
        searchable: Boolean = false,
        onChoice: (Int) -> Unit
    ): Dialog {
        val theme = YoutoTheme(activity)
        val dialog = SwipeBottomDialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(activity, theme.sheetSurface, 26)
            setPadding(YoutoTheme.dp(activity, 14), YoutoTheme.dp(activity, 10), YoutoTheme.dp(activity, 14), YoutoTheme.dp(activity, 14))
            isFocusableInTouchMode = true
        }

        val handle = View(activity).apply {
            background = rounded(activity, theme.sheetHandle, 4)
        }
        val handleLp = LinearLayout.LayoutParams(YoutoTheme.dp(activity, 36), YoutoTheme.dp(activity, 4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        }
        panel.addView(handle, handleLp)

        val header = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(YoutoTheme.dp(activity, 8), YoutoTheme.dp(activity, 4), 0, YoutoTheme.dp(activity, 4))
            minimumHeight = YoutoTheme.dp(activity, 56)
        }
        val titleTv = TextView(activity).apply {
            text = title
            textSize = 20f
            setTextColor(theme.fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(titleTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        panel.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val showSearch = items.size > 8 && searchable
        val maxListH = max(
            YoutoTheme.dp(activity, 94),
            min(
                YoutoTheme.dp(activity, 448),
                ((activity.resources.displayMetrics.heightPixels * 0.58).toInt()) - YoutoTheme.dp(activity, if (showSearch) 142 else 86)
            )
        )

        val scroll = ScrollView(activity).apply { isVerticalScrollBarEnabled = false }
        val listColumn = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(listColumn)

        val emptyTv = TextView(activity).apply {
            text = "No matching languages"
            textSize = 14f
            setTextColor(theme.muted)
            gravity = Gravity.CENTER
            visibility = View.GONE
        }

        if (showSearch) {
            val searchRow = LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(activity, theme.sheetField, 15)
                setPadding(YoutoTheme.dp(activity, 14), 0, YoutoTheme.dp(activity, 12), 0)
            }
            searchRow.addView(
                YoutoLineIcon(activity, "search", theme.muted, false),
                LinearLayout.LayoutParams(YoutoTheme.dp(activity, 19), YoutoTheme.dp(activity, 19))
            )
            val edit = EditText(activity).apply {
                hint = "Search languages"
                setTextColor(theme.fg)
                setHintTextColor(theme.muted)
                textSize = 15f
                setSingleLine()
                background = null
                setPadding(YoutoTheme.dp(activity, 10), 0, 0, 0)
                imeOptions = EditorInfo.IME_ACTION_DONE
            }
            searchRow.addView(edit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            val countTv = TextView(activity).apply {
                text = items.size.toString()
                textSize = 13f
                setTextColor(theme.muted)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER_VERTICAL
            }
            searchRow.addView(countTv)
            val searchLp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, YoutoTheme.dp(activity, 48)).apply {
                setMargins(YoutoTheme.dp(activity, 4), 0, YoutoTheme.dp(activity, 4), YoutoTheme.dp(activity, 10))
            }
            panel.addView(searchRow, searchLp)

            edit.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    val q = (s?.toString() ?: "").trim().lowercase(Locale.ROOT)
                    var matches = 0
                    for (idx in 0 until listColumn.childCount) {
                        val child = listColumn.getChildAt(idx)
                        if (child !== emptyTv) {
                            val itemIdx = child.tag as Int
                            val ok = items[itemIdx].lowercase(Locale.ROOT).contains(q)
                            child.visibility = if (ok) View.VISIBLE else View.GONE
                            if (ok) matches++
                        }
                    }
                    countTv.text = matches.toString()
                    emptyTv.visibility = if (matches == 0) View.VISIBLE else View.GONE
                    scroll.scrollTo(0, 0)
                    scroll.layoutParams?.let { lp ->
                        lp.height = min(maxListH, max(YoutoTheme.dp(activity, 68), matches * YoutoTheme.dp(activity, 52)))
                        scroll.layoutParams = lp
                    }
                }
            })
        }

        val badges = arrayOf(" original", " \u00b7 Auto-dubbed", " (auto-generated)")
        for (rowIdx in items.indices) {
            val origIdx = if (!searchable || selectedIndex < 0) {
                rowIdx
            } else if (rowIdx == 0) {
                selectedIndex
            } else if (rowIdx <= selectedIndex) {
                rowIdx - 1
            } else {
                rowIdx
            }
            val isSelected = origIdx == selectedIndex
            var labelText = items[origIdx]
            var badgeText = ""
            if (searchable) {
                for (suffix in badges) {
                    if (labelText.endsWith(suffix)) {
                        labelText = labelText.substring(0, labelText.length - suffix.length)
                        badgeText = when {
                            suffix == " original" -> "Original"
                            suffix.contains("dubbed") -> "Auto-dubbed"
                            else -> "Auto-generated"
                        }
                        break
                    }
                }
            }

            val row = LinearLayout(activity).apply {
                tag = origIdx
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = YoutoTheme.dp(activity, 50)
                setPadding(YoutoTheme.dp(activity, 15), YoutoTheme.dp(activity, 9), YoutoTheme.dp(activity, 15), YoutoTheme.dp(activity, 9))
                this.isSelected = isSelected
                isFocusable = true
                contentDescription = labelText
                background = RippleDrawable(
                    ColorStateList.valueOf(872384573),
                    rounded(activity, if (isSelected) theme.sheetSelectedBg else 0, 14),
                    rounded(activity, -1, 14)
                )
                setOnClickListener {
                    dialog.dismiss()
                    onChoice(origIdx)
                }
            }
            val rowText = TextView(activity).apply {
                text = labelText
                textSize = 16f
                setTextColor(if (isSelected) theme.sheetAccent else theme.fg)
                if (isSelected) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(rowText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            if (badgeText.isNotEmpty()) {
                val badgeTv = TextView(activity).apply {
                    text = badgeText
                    textSize = 11f
                    setTextColor(if (theme.dark) -3618355 else -11316134)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    background = rounded(activity, theme.sheetField, 7)
                    setPadding(YoutoTheme.dp(activity, 8), YoutoTheme.dp(activity, 4), YoutoTheme.dp(activity, 8), YoutoTheme.dp(activity, 4))
                }
                row.addView(badgeTv)
            }
            if (isSelected) {
                val checkLp = LinearLayout.LayoutParams(YoutoTheme.dp(activity, 22), YoutoTheme.dp(activity, 22)).apply {
                    leftMargin = YoutoTheme.dp(activity, 10)
                }
                row.addView(YoutoLineIcon(activity, "check", theme.sheetAccent, false), checkLp)
            }
            listColumn.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        listColumn.addView(emptyTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, YoutoTheme.dp(activity, 64)))
        panel.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, min(maxListH, items.size * YoutoTheme.dp(activity, 52)), 1f))

        dialog.setContentView(panel)
        dialog.enableSwipe(panel, handle, title)
        dialog.setCanceledOnTouchOutside(true)
        dialog.show()
        dialog.window?.let { w ->
            w.setBackgroundDrawableResource(android.R.color.transparent)
            w.setGravity(Gravity.BOTTOM)
            w.setDimAmount(0.32f)
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN)
            val attrs = w.attributes
            attrs.y = YoutoTheme.dp(activity, 10)
            w.attributes = attrs
            w.setLayout(
                min(YoutoTheme.dp(activity, 490), activity.resources.displayMetrics.widthPixels - YoutoTheme.dp(activity, 20)),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        return dialog
    }

    fun showSleepTimerSheet(
        activity: Activity,
        hasActiveTimer: Boolean,
        onStartMinutes: (Int) -> Unit,
        onCancelTimer: () -> Unit
    ): Dialog {
        val theme = YoutoTheme(activity)
        val dialog = SwipeBottomDialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(activity, theme.sheetSurface, 26)
            setPadding(YoutoTheme.dp(activity, 18), YoutoTheme.dp(activity, 10), YoutoTheme.dp(activity, 18), YoutoTheme.dp(activity, 18))
        }
        val handle = View(activity).apply {
            background = rounded(activity, theme.sheetHandle, 4)
        }
        panel.addView(handle, LinearLayout.LayoutParams(YoutoTheme.dp(activity, 36), YoutoTheme.dp(activity, 4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })

        val headerRow = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = YoutoTheme.dp(activity, 52)
        }
        headerRow.addView(TextView(activity).apply {
            text = "Sleep timer"
            textSize = 21f
            setTextColor(theme.fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        panel.addView(headerRow)

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(YoutoTheme.dp(activity, 6), 0, YoutoTheme.dp(activity, 6), YoutoTheme.dp(activity, 8))
        }
        body.addView(TextView(activity).apply {
            text = "Pause playback when the timer ends."
            textSize = 13f
            setTextColor(theme.muted)
            gravity = Gravity.CENTER
            setPadding(0, YoutoTheme.dp(activity, 7), 0, YoutoTheme.dp(activity, 22))
        })

        var chosenMinutes = 30
        val presets = intArrayOf(15, 30, 45, 60)
        val pillViews = arrayOfNulls<TextView>(presets.size)

        val pillsRow = LinearLayout(activity)
        for (idx in presets.indices) {
            val isDefault = idx == 1
            val pill = TextView(activity).apply {
                text = "${presets[idx]} min"
                textSize = 12f
                gravity = Gravity.CENTER
                isFocusable = true
                setTextColor(if (isDefault) theme.bg else theme.fg)
                background = rounded(activity, if (isDefault) theme.fg else theme.card, 24, -2565928)
            }
            val lp = LinearLayout.LayoutParams(0, YoutoTheme.dp(activity, 40), 1f).apply {
                if (idx > 0) leftMargin = YoutoTheme.dp(activity, 8)
            }
            pillViews[idx] = pill
            pill.setOnClickListener {
                chosenMinutes = presets[idx]
                for (j in pillViews.indices) {
                    val v = pillViews[j] ?: continue
                    val sel = j == idx
                    v.setTextColor(if (sel) theme.bg else theme.fg)
                    v.background = rounded(activity, if (sel) theme.fg else theme.card, 24, -2565928)
                }
            }
            pillsRow.addView(pill, lp)
        }
        body.addView(pillsRow)
        body.addView(View(activity), LinearLayout.LayoutParams(1, YoutoTheme.dp(activity, 20)))

        val customRow = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(YoutoTheme.dp(activity, 14), 0, YoutoTheme.dp(activity, 12), 0)
            background = rounded(activity, theme.bg, 13, -2565928)
            contentDescription = "Custom timer duration"
            isFocusable = true
        }
        customRow.addView(
            YoutoLineIcon(activity, "history", theme.fg, false),
            LinearLayout.LayoutParams(YoutoTheme.dp(activity, 21), YoutoTheme.dp(activity, 21))
        )
        val customLabel = TextView(activity).apply {
            text = "Custom duration"
            textSize = 14f
            setTextColor(theme.fg)
            gravity = Gravity.CENTER_VERTICAL
        }
        customRow.addView(customLabel, LinearLayout.LayoutParams(0, YoutoTheme.dp(activity, 48), 1f).apply {
            leftMargin = YoutoTheme.dp(activity, 12)
        })
        customRow.addView(
            YoutoLineIcon(activity, "chevron", theme.muted, false),
            LinearLayout.LayoutParams(YoutoTheme.dp(activity, 18), YoutoTheme.dp(activity, 18))
        )
        customRow.setOnClickListener {
            showCustomDurationSheet(activity, theme) { mins ->
                chosenMinutes = mins
                customLabel.text = "$mins minutes"
                for (pv in pillViews) {
                    pv?.setTextColor(theme.fg)
                    pv?.background = rounded(activity, theme.card, 24, -2565928)
                }
            }
        }
        body.addView(customRow)
        body.addView(View(activity), LinearLayout.LayoutParams(1, YoutoTheme.dp(activity, 16)))

        val startBtn = TextView(activity).apply {
            text = "Start timer"
            textSize = 16f
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(theme.bg)
            gravity = Gravity.CENTER
            background = rounded(activity, theme.fg, 13)
            isFocusable = true
            setOnClickListener {
                onStartMinutes(chosenMinutes)
                dialog.dismiss()
                Toast.makeText(activity, "Sleep timer: $chosenMinutes minutes", Toast.LENGTH_SHORT).show()
            }
        }
        body.addView(startBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, YoutoTheme.dp(activity, 50)))

        if (hasActiveTimer) {
            body.addView(View(activity), LinearLayout.LayoutParams(1, YoutoTheme.dp(activity, 8)))
            val cancelBtn = TextView(activity).apply {
                text = "Cancel active timer"
                textSize = 13f
                setTextColor(theme.muted)
                gravity = Gravity.CENTER
                setOnClickListener {
                    onCancelTimer()
                    dialog.dismiss()
                    Toast.makeText(activity, "Timer cancelled", Toast.LENGTH_SHORT).show()
                }
            }
            body.addView(cancelBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, YoutoTheme.dp(activity, 40)))
        }

        panel.addView(body)
        dialog.setContentView(panel)
        dialog.enableSwipe(panel, handle, "Sleep timer")
        dialog.setCanceledOnTouchOutside(true)
        dialog.show()
        dialog.window?.let { w ->
            w.setBackgroundDrawableResource(android.R.color.transparent)
            w.setGravity(Gravity.BOTTOM)
            w.setDimAmount(0.38f)
            val attrs = w.attributes
            attrs.y = YoutoTheme.dp(activity, 10)
            w.attributes = attrs
            w.setLayout(
                min(YoutoTheme.dp(activity, 490), activity.resources.displayMetrics.widthPixels - YoutoTheme.dp(activity, 20)),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        return dialog
    }

    private fun showCustomDurationSheet(
        activity: Activity,
        theme: YoutoTheme,
        onConfirm: (Int) -> Unit
    ) {
        val subDialog = SwipeBottomDialog(activity)
        subDialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(activity, theme.sheetSurface, 26)
            setPadding(YoutoTheme.dp(activity, 18), YoutoTheme.dp(activity, 10), YoutoTheme.dp(activity, 18), YoutoTheme.dp(activity, 18))
        }
        val handle = View(activity).apply { background = rounded(activity, theme.sheetHandle, 4) }
        panel.addView(handle, LinearLayout.LayoutParams(YoutoTheme.dp(activity, 36), YoutoTheme.dp(activity, 4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })
        panel.addView(TextView(activity).apply {
            text = "Custom duration"
            textSize = 20f
            setTextColor(theme.fg)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(0, YoutoTheme.dp(activity, 12), 0, YoutoTheme.dp(activity, 12))
        })
        val edit = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "Minutes (1\u2013240)"
            setTextColor(theme.fg)
            setHintTextColor(theme.muted)
            background = rounded(activity, theme.sheetField, 13)
            setPadding(YoutoTheme.dp(activity, 16), YoutoTheme.dp(activity, 12), YoutoTheme.dp(activity, 16), YoutoTheme.dp(activity, 12))
        }
        panel.addView(edit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        panel.addView(View(activity), LinearLayout.LayoutParams(1, YoutoTheme.dp(activity, 14)))

        val btnRow = LinearLayout(activity).apply { gravity = Gravity.END }
        val cancelBtn = TextView(activity).apply {
            text = "Cancel"
            textSize = 15f
            setTextColor(theme.muted)
            setPadding(YoutoTheme.dp(activity, 16), YoutoTheme.dp(activity, 10), YoutoTheme.dp(activity, 16), YoutoTheme.dp(activity, 10))
            setOnClickListener { subDialog.dismiss() }
        }
        val setBtn = TextView(activity).apply {
            text = "Set"
            textSize = 15f
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(theme.bg)
            background = rounded(activity, theme.fg, 12)
            setPadding(YoutoTheme.dp(activity, 20), YoutoTheme.dp(activity, 10), YoutoTheme.dp(activity, 20), YoutoTheme.dp(activity, 10))
            setOnClickListener {
                val parsed = edit.text.toString().toIntOrNull()
                if (parsed == null || parsed !in 1..240) {
                    edit.error = "Enter 1 to 240 minutes"
                } else {
                    onConfirm(parsed)
                    subDialog.dismiss()
                }
            }
        }
        btnRow.addView(cancelBtn)
        btnRow.addView(setBtn)
        panel.addView(btnRow)

        subDialog.setContentView(panel)
        subDialog.enableSwipe(panel, handle, "Custom duration")
        subDialog.setCanceledOnTouchOutside(true)
        subDialog.show()
        subDialog.window?.let { w ->
            w.setBackgroundDrawableResource(android.R.color.transparent)
            w.setGravity(Gravity.BOTTOM)
            w.setDimAmount(0.38f)
            val attrs = w.attributes
            attrs.y = YoutoTheme.dp(activity, 10)
            w.attributes = attrs
            w.setLayout(
                min(YoutoTheme.dp(activity, 490), activity.resources.displayMetrics.widthPixels - YoutoTheme.dp(activity, 20)),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
    }
}
