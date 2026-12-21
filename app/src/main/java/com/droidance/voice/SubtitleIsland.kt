// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.*
import android.graphics.drawable.*
import android.os.SystemClock
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.*
import android.widget.*
import androidx.core.view.ViewCompat
import com.droidance.R
import com.droidance.ui.mascot.*
import kotlin.math.abs
import kotlin.math.sin

/** One obsidian shell surface for both ordinary main-screen turns and continuous Live. */
internal class SubtitleIsland(context: Context, val live: Boolean) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).toInt()
    private fun dpF(value: Float) = value * density

    private val actions = LinearLayout(context)
    private val header = LinearLayout(context)
    private val mascotStage = MascotStage(context)
    private val statusDot = View(context)
    private val status = TextView(context)
    private val equalizer = EqualizerView(context)
    private val divider = View(context)
    val caption = TextView(context)
    val mic = ImageButton(context)
    val sound = ImageButton(context)
    val resume = ImageButton(context)
    val end = ImageButton(context)
    private val buttons = listOf(mic, sound, resume, end)
    var changed: () -> Unit = {}

    private var currentPaused = false
    private var currentListening = false
    private var currentStateRes = R.string.island_working

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        background = ObsidianSurfaceDrawable(density)
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dpF(PILL_RADIUS_DP))
            }
        }

        // Top action row: fixed 48dp height with symmetrical 6dp outer visual inset.
        actions.gravity = Gravity.CENTER_VERTICAL
        actions.setPadding(dp(OUTER_INSET_DP), 0, dp(BUTTON_END_PADDING_DP), 0)
        actions.addView(mascotStage, LayoutParams(dp(MASCOT_STAGE_DP), dp(MASCOT_STAGE_DP)))

        header.orientation = HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL
        header.filterTouchesWhenObscured = true
        header.setPadding(dp(9), 0, dp(4), 0)
        header.setOnClickListener {
            if (!live) caption.performClick()
        }

        statusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(COLOR_AMBER)
        }
        statusDot.visibility = GONE
        header.addView(statusDot, LayoutParams(dp(6), dp(6)).apply { marginEnd = dp(5) })

        status.setTextColor(COLOR_TEXT_PRIMARY)
        status.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        status.textSize = 13f
        status.setSingleLine()
        status.ellipsize = TextUtils.TruncateAt.END
        status.letterSpacing = -0.01f
        header.addView(status, LayoutParams(0, -2, 1f))

        equalizer.visibility = GONE
        header.addView(equalizer, LayoutParams(dp(12), dp(12)).apply { marginStart = dp(6) })

        actions.addView(header, LayoutParams(0, -1, 1f))

        resume.visibility = GONE
        buttons.forEach { button ->
            button.filterTouchesWhenObscured = true
            button.scaleType = ImageView.ScaleType.FIT_CENTER
            actions.addView(button, LayoutParams(dp(BUTTON_TOUCH_WIDTH_DP), dp(ROW_HEIGHT_DP)))
            styleButton(button, muted = false, isResume = button === resume)
        }

        end.setImageDrawable(stopSquareDrawable())
        end.scaleType = ImageView.ScaleType.CENTER
        end.contentDescription = context.getString(if (live) R.string.live_stop else R.string.voice_stop)

        divider.setBackgroundColor(COLOR_DIVIDER)
        divider.visibility = GONE

        caption.textSize = 13f
        caption.setTextColor(COLOR_TEXT_SECONDARY)
        caption.setLineSpacing(dpF(2f), 1f)
        caption.maxLines = 2
        caption.ellipsize = TextUtils.TruncateAt.END
        caption.setPadding(dp(13), dp(7), dp(13), dp(10))
        caption.filterTouchesWhenObscured = true
        caption.visibility = GONE
        caption.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!live) {
                    syncHeaderText()
                    syncCaptionVisibility()
                }
            }
        })

        addView(actions, LayoutParams(-1, dp(ROW_HEIGHT_DP)))
        addView(divider, LayoutParams(-1, maxOf(1, (0.5f * density).toInt())).apply {
            marginStart = dp(12)
            marginEnd = dp(12)
        })
        addView(caption, LayoutParams(-1, -2))
    }

    fun showCaption(text: String) {
        caption.text = text
        syncCaptionVisibility()
        changed()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val max = (resources.displayMetrics.widthPixels - dp(32)).coerceAtLeast(dp(240))
        val width = resolveSize(minOf(dp(304), max), widthMeasureSpec)
        super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightMeasureSpec)
    }

    private fun styleButton(button: ImageButton, muted: Boolean, isResume: Boolean) {
        val chip = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            when {
                button === end -> {
                    setColor(COLOR_STOP_FILL)
                    setStroke(maxOf(1, (0.6f * density).toInt()), COLOR_STOP_STROKE)
                }
                isResume -> setColor(Color.WHITE)
                muted -> setColor(COLOR_CHIP_MUTED)
                else -> setColor(COLOR_CHIP_NEUTRAL)
            }
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
        }
        val rippleColor = if (isResume) COLOR_RIPPLE_DARK else COLOR_RIPPLE_LIGHT
        button.background = InsetDrawable(
            RippleDrawable(ColorStateList.valueOf(rippleColor), chip, mask),
            dp(BUTTON_INSET_H_DP), dp(BUTTON_INSET_V_DP),
            dp(BUTTON_INSET_H_DP), dp(BUTTON_INSET_V_DP)
        )
        when {
            button === end -> {
                button.clearColorFilter()
                button.setPadding(0, 0, 0, 0)
            }
            isResume -> {
                button.setColorFilter(COLOR_OBSIDIAN_BOTTOM)
                button.setPadding(dp(14), dp(16), dp(13), dp(16))
            }
            else -> {
                button.setColorFilter(if (muted) COLOR_ICON_MUTED else COLOR_ICON_ACTIVE)
                button.setPadding(dp(13), dp(15), dp(13), dp(15))
            }
        }
    }

    private fun stopSquareDrawable(): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(COLOR_STOP_GLYPH)
        cornerRadius = dpF(2.6f)
        val size = dp(10)
        setSize(size, size)
    }

    fun render(listening: Boolean, reading: Boolean, paused: Boolean, state: Int) {
        currentPaused = paused
        currentListening = listening
        currentStateRes = state
        ViewCompat.setStateDescription(header, context.getString(state))
        syncHeaderText()
        syncCaptionVisibility()

        val activeVoice = live && !paused && listening && state == R.string.island_listening
        mascotStage.setMode(
            when {
                paused -> MascotRingMode.PAUSED
                live && !listening -> MascotRingMode.MUTED
                else -> MascotRingMode.ACTIVE
            }
        )
        equalizer.setActive(activeVoice)

        resume.visibility = if (!live && paused) VISIBLE else GONE
        fun icon(button: ImageButton, off: Boolean, drawable: Int, description: Int) {
            button.isSelected = off
            button.setImageResource(drawable)
            button.contentDescription = context.getString(description)
            styleButton(button, muted = off, isResume = button === resume)
        }
        icon(
            mic,
            live && !listening,
            if (live && !listening) R.drawable.ic_island_mic_off else R.drawable.ic_live_mic,
            if (!live) R.string.voice_input else if (listening) R.string.island_mic_off else R.string.island_mic_on
        )
        icon(
            sound,
            !reading,
            if (reading) R.drawable.ic_live_sound else R.drawable.ic_live_mute,
            if (reading) R.string.voice_read_off else R.string.voice_read_on
        )
        if (!live && paused) {
            icon(resume, false, R.drawable.ic_overlay_play, R.string.voice_continue)
        }
    }

    private fun syncHeaderText() {
        val showPausedDot = currentPaused
        statusDot.visibility = if (showPausedDot) VISIBLE else GONE
        val showEq = live && !currentPaused && currentListening && currentStateRes == R.string.island_listening
        val targetWidth: Int
        val targetWeight: Float
        when {
            currentPaused -> {
                status.text = context.getString(currentStateRes)
                status.setTextColor(COLOR_AMBER)
                targetWidth = 0
                targetWeight = 1f
            }
            live -> {
                status.text = context.getString(currentStateRes)
                status.setTextColor(if (!currentListening) COLOR_TEXT_MUTED else COLOR_TEXT_PRIMARY)
                targetWidth = if (showEq) LayoutParams.WRAP_CONTENT else 0
                targetWeight = if (showEq) 0f else 1f
            }
            else -> {
                val title = caption.text?.toString().orEmpty().trim()
                status.text = title.ifBlank { context.getString(R.string.voice_main) }
                status.setTextColor(COLOR_TEXT_PRIMARY)
                targetWidth = 0
                targetWeight = 1f
            }
        }
        val lp = status.layoutParams as LayoutParams
        if (lp.width != targetWidth || lp.weight != targetWeight) {
            lp.width = targetWidth
            lp.weight = targetWeight
            status.layoutParams = lp
        }
    }

    private fun syncCaptionVisibility() {
        val hasText = !caption.text.isNullOrBlank()
        val showDrawer = hasText && (live || currentPaused)
        caption.visibility = if (showDrawer) VISIBLE else GONE
        divider.visibility = if (showDrawer) VISIBLE else GONE
        caption.setTextColor(if (live) COLOR_TEXT_SUBTITLE else COLOR_TEXT_SECONDARY)
    }

    private enum class MascotRingMode { ACTIVE, PAUSED, MUTED }

    /** Obsidian vertical gradient + machined top-to-bottom specular hairline rim. */
    private class ObsidianSurfaceDrawable(private val density: Float) : Drawable() {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 0.8f * density
        }
        private val boundsF = RectF()
        private var lastW = -1
        private var lastH = -1

        override fun draw(canvas: Canvas) {
            val w = bounds.width()
            val h = bounds.height()
            if (w <= 0 || h <= 0) return
            if (w != lastW || h != lastH) {
                lastW = w
                lastH = h
                fillPaint.shader = LinearGradient(
                    0f, 0f, 0f, h.toFloat(),
                    intArrayOf(COLOR_OBSIDIAN_TOP, COLOR_OBSIDIAN_MID, COLOR_OBSIDIAN_BOTTOM),
                    floatArrayOf(0f, 0.54f, 1f),
                    Shader.TileMode.CLAMP
                )
                rimPaint.shader = LinearGradient(
                    0f, 0f, 0f, h.toFloat(),
                    intArrayOf(COLOR_RIM_TOP, COLOR_RIM_MID, COLOR_RIM_BOTTOM),
                    floatArrayOf(0f, 0.48f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
            val radius = PILL_RADIUS_DP * density
            boundsF.set(bounds)
            canvas.drawRoundRect(boundsF, radius, radius, fillPaint)
            val inset = rimPaint.strokeWidth / 2f
            boundsF.inset(inset, inset)
            canvas.drawRoundRect(boundsF, radius - inset, radius - inset, rimPaint)
        }

        override fun setAlpha(alpha: Int) {
            fillPaint.alpha = alpha
            rimPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            fillPaint.colorFilter = colorFilter
            rimPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /** Left-anchored circular mascot bay with rotating cyan-to-white execution orbit. */
    private class MascotStage(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val painter = MascotPainter(context)
        private val discPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLOR_MASCOT_DISC }
        private val staticRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.4f * density
        }
        private val orbitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.6f * density
            strokeCap = Paint.Cap.ROUND
        }
        private val orbitShader = SweepGradient(
            0f, 0f,
            intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, COLOR_ORBIT_CYAN, Color.WHITE, Color.TRANSPARENT),
            floatArrayOf(0f, 0.56f, 0.78f, 0.95f, 1f)
        )
        private val matrix = Matrix()
        private val frame = RectF()
        private var mode = MascotRingMode.ACTIVE
        private var startedAtMs = SystemClock.uptimeMillis()

        fun setMode(value: MascotRingMode) {
            if (mode == value) return
            mode = value
            if (value == MascotRingMode.ACTIVE) startedAtMs = SystemClock.uptimeMillis()
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w / 2f
            val cy = h / 2f
            val radius = minOf(w, h) / 2f
            val ringRadius = radius - 1f * density
            canvas.drawCircle(cx, cy, ringRadius, discPaint)

            val motionEnabled = ValueAnimator.areAnimatorsEnabled()
            val active = mode == MascotRingMode.ACTIVE
            val elapsedMs = if (active && motionEnabled) SystemClock.uptimeMillis() - startedAtMs else 0L

            when (mode) {
                MascotRingMode.ACTIVE -> {
                    val degrees = if (motionEnabled) (elapsedMs % ORBIT_PERIOD_MS) * 360f / ORBIT_PERIOD_MS else 280f
                    matrix.setRotate(degrees)
                    matrix.postTranslate(cx, cy)
                    orbitShader.setLocalMatrix(matrix)
                    orbitPaint.shader = orbitShader
                    canvas.drawCircle(cx, cy, ringRadius, orbitPaint)
                }
                MascotRingMode.PAUSED -> {
                    staticRingPaint.color = COLOR_AMBER_RING
                    canvas.drawCircle(cx, cy, ringRadius, staticRingPaint)
                }
                MascotRingMode.MUTED -> {
                    staticRingPaint.color = COLOR_MUTED_RING
                    canvas.drawCircle(cx, cy, ringRadius, staticRingPaint)
                }
            }

            val inset = 2.5f * density
            frame.set(inset, inset, w - inset, h - inset)
            val pose = if (active) MascotMotion.loopingDancePose(elapsedMs, !motionEnabled)
            else MascotMotion.pose(elapsedMs, MascotMood.LISTENING, true)
            painter.draw(canvas, frame, MascotFraming.FULL, pose)

            if (active && motionEnabled && isAttachedToWindow && isShown && windowVisibility == VISIBLE) {
                postInvalidateOnAnimation()
            }
        }

        override fun onWindowVisibilityChanged(visibility: Int) {
            super.onWindowVisibilityChanged(visibility)
            if (visibility == VISIBLE && mode == MascotRingMode.ACTIVE) invalidate()
        }
    }

    /** Tiny 3-bar aurora audio activity indicator for Live listening state. */
    private class EqualizerView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val barColors = intArrayOf(COLOR_EQ_CYAN, COLOR_EQ_VIOLET, COLOR_EQ_PINK)
        private val phaseOffsets = floatArrayOf(0f, 1.3f, 2.5f)
        private val rect = RectF()
        private var active = false

        fun setActive(value: Boolean) {
            if (active == value) return
            active = value
            visibility = if (value) VISIBLE else GONE
            if (value) invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            if (!active) return
            val w = width.toFloat()
            val h = height.toFloat()
            val barW = 2f * density
            val gap = (w - barW * 3f) / 2f
            val motionEnabled = ValueAnimator.areAnimatorsEnabled()
            val t = SystemClock.uptimeMillis() * 0.007f
            for (i in 0..2) {
                val factor = if (motionEnabled) 0.35f + 0.65f * abs(sin(t + phaseOffsets[i])).toFloat()
                else if (i == 1) 0.9f else 0.55f
                val barH = maxOf(barW, h * factor)
                val left = i * (barW + gap)
                val top = (h - barH) / 2f
                rect.set(left, top, left + barW, top + barH)
                paint.color = barColors[i]
                canvas.drawRoundRect(rect, barW / 2f, barW / 2f, paint)
            }
            if (motionEnabled && isAttachedToWindow && isShown && windowVisibility == VISIBLE) {
                postInvalidateOnAnimation()
            }
        }

        override fun onWindowVisibilityChanged(visibility: Int) {
            super.onWindowVisibilityChanged(visibility)
            if (visibility == VISIBLE && active) invalidate()
        }
    }

    private companion object {
        const val ROW_HEIGHT_DP = 48
        const val PILL_RADIUS_DP = 24f
        const val OUTER_INSET_DP = 6
        const val MASCOT_STAGE_DP = 36
        const val BUTTON_TOUCH_WIDTH_DP = 44
        const val BUTTON_INSET_H_DP = 4
        const val BUTTON_INSET_V_DP = 6
        const val BUTTON_END_PADDING_DP = 2
        const val ORBIT_PERIOD_MS = 2_000L

        const val COLOR_OBSIDIAN_TOP = 0xFF1B1D23.toInt()
        const val COLOR_OBSIDIAN_MID = 0xFF111216.toInt()
        const val COLOR_OBSIDIAN_BOTTOM = 0xFF0B0C0E.toInt()
        const val COLOR_RIM_TOP = 0x33FFFFFF
        const val COLOR_RIM_MID = 0x16FFFFFF
        const val COLOR_RIM_BOTTOM = 0x0AFFFFFF
        const val COLOR_MASCOT_DISC = 0x10FFFFFF
        const val COLOR_ORBIT_CYAN = 0x665AC8FA
        const val COLOR_AMBER = 0xFFFFB340.toInt()
        const val COLOR_AMBER_RING = 0xB3FFB340.toInt()
        const val COLOR_MUTED_RING = 0x2EFFFFFF
        const val COLOR_TEXT_PRIMARY = 0xFFF5F7FA.toInt()
        const val COLOR_TEXT_SUBTITLE = 0xE6FFFFFF.toInt()
        const val COLOR_TEXT_SECONDARY = 0xB8FFFFFF.toInt()
        const val COLOR_TEXT_MUTED = 0x99FFFFFF.toInt()
        const val COLOR_DIVIDER = 0x17FFFFFF
        const val COLOR_CHIP_NEUTRAL = 0x18FFFFFF
        const val COLOR_CHIP_MUTED = 0x0CFFFFFF
        const val COLOR_ICON_ACTIVE = 0xEBFFFFFF.toInt()
        const val COLOR_ICON_MUTED = 0x6BFFFFFF
        const val COLOR_RIPPLE_LIGHT = 0x33FFFFFF
        const val COLOR_RIPPLE_DARK = 0x26000000
        const val COLOR_STOP_FILL = 0x2EFF453A
        const val COLOR_STOP_STROKE = 0x59FF453A
        const val COLOR_STOP_GLYPH = 0xFFFF4D42.toInt()
        const val COLOR_EQ_CYAN = 0xFF5AC8FA.toInt()
        const val COLOR_EQ_VIOLET = 0xFF9A8CFF.toInt()
        const val COLOR_EQ_PINK = 0xFFFF7EB6.toInt()
    }
}
