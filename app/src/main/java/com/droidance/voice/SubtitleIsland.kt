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
import com.droidance.core.agent.tools.NotesTool
import com.droidance.ui.mascot.*
import com.droidance.ui.overlay.RuntimeIslandActivityPainter
import com.droidance.ui.overlay.RuntimeIslandStyle
import kotlin.math.abs
import kotlin.math.sin

/**
 * Shared obsidian capsule for both continuous Live voice (`live = true`) and
 * non-voice main-screen task progress (`live = false`).
 */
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
    private val transcript = TextView(context)
    private val stage = TextView(context)
    private val planList = LinearLayout(context)
    private val planScroll = ScrollView(context)
    private var plan = emptyList<NotesTool.PlanStep>()
    private var planExpanded = false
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
    private var taskTitle = ""
    private var liveTaskTitle = ""
    private var progressText = ""
    private var liveStageText = ""
    private var liveStageColor = RuntimeIslandStyle.TEXT_SUBTITLE
    private var updatingCaption = false

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        background = RuntimeIslandStyle.ObsidianSurfaceDrawable(density)
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dpF(RuntimeIslandStyle.CAPSULE_RADIUS_DP))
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
            if (!live || caption.visibility != VISIBLE) caption.performClick()
        }

        statusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(RuntimeIslandStyle.AMBER)
        }
        statusDot.visibility = GONE
        header.addView(statusDot, LayoutParams(dp(6), dp(6)).apply { marginEnd = dp(5) })

        status.setTextColor(RuntimeIslandStyle.TEXT_PRIMARY)
        status.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        status.textSize = RuntimeIslandStyle.LABEL_TEXT_SP
        status.setSingleLine()
        status.ellipsize = TextUtils.TruncateAt.END
        status.letterSpacing = -0.01f
        header.addView(status, LayoutParams(0, -2, 1f))

        equalizer.visibility = GONE
        header.addView(equalizer, LayoutParams(dp(12), dp(12)).apply { marginStart = dp(6) })

        actions.addView(header, LayoutParams(0, -1, 1f))

        buttons.forEach { button ->
            button.filterTouchesWhenObscured = true
            button.scaleType = ImageView.ScaleType.FIT_CENTER
            actions.addView(button, LayoutParams(dp(BUTTON_TOUCH_WIDTH_DP), dp(ROW_HEIGHT_DP)))
            styleButton(button, muted = false, highlightWhite = false)
        }
        if (!live) {
            mic.visibility = GONE
            sound.visibility = GONE
            resume.visibility = VISIBLE
        } else {
            resume.visibility = GONE
        }

        end.setImageDrawable(RuntimeIslandStyle.stopIcon(density))
        end.scaleType = ImageView.ScaleType.CENTER
        end.contentDescription = context.getString(if (live) R.string.live_stop else R.string.voice_stop)

        divider.setBackgroundColor(RuntimeIslandStyle.DIVIDER)
        divider.visibility = GONE

        transcript.textSize = 12f
        transcript.setTextColor(RuntimeIslandStyle.TEXT_SECONDARY)
        transcript.setLineSpacing(dpF(1.5f), 1f)
        transcript.maxLines = 3
        transcript.ellipsize = TextUtils.TruncateAt.END
        transcript.setPadding(dp(14), dp(7), dp(14), dp(4))
        transcript.visibility = GONE

        caption.textSize = if (live) 13f else RuntimeIslandStyle.PROGRESS_TEXT_SP
        caption.setTextColor(if (live) RuntimeIslandStyle.TEXT_SUBTITLE else RuntimeIslandStyle.TEXT_PROGRESS)
        caption.setLineSpacing(dpF(2f), 1f)
        caption.minLines = 2
        caption.maxLines = 2
        caption.ellipsize = TextUtils.TruncateAt.END
        caption.setPadding(dp(14), dp(if (live) 9 else 8), dp(14), dp(if (live) 12 else 10))
        caption.filterTouchesWhenObscured = true
        caption.visibility = VISIBLE
        caption.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!live && !updatingCaption) {
                    taskTitle = s?.toString().orEmpty()
                    syncHeaderText()
                    syncCaptionVisibility()
                }
            }
        })

        addView(actions, LayoutParams(-1, dp(ROW_HEIGHT_DP)))
        addView(divider, LayoutParams(-1, maxOf(1, (0.5f * density).toInt())).apply {
            marginStart = dp(14)
            marginEnd = dp(14)
        })
        if (live) {
            stage.textSize = RuntimeIslandStyle.PROGRESS_TEXT_SP
            stage.setTextColor(RuntimeIslandStyle.TEXT_PRIMARY)
            stage.setPaddingRelative(dp(14), dp(6), dp(14), dp(6))
            stage.minHeight = dp(40)
            stage.gravity = Gravity.CENTER_VERTICAL
            stage.maxLines = 2
            stage.ellipsize = TextUtils.TruncateAt.END
            stage.filterTouchesWhenObscured = true
            stage.visibility = GONE
            stage.setOnClickListener {
                planExpanded = !planExpanded
                renderPlan()
                syncCaptionVisibility()
                changed()
            }
            planList.orientation = VERTICAL
            planScroll.visibility = GONE
            planScroll.addView(planList, FrameLayout.LayoutParams(-1, -2))
            addView(stage, LayoutParams(-1, -2))
            addView(planScroll, LayoutParams(-1, 0))
            addView(transcript, LayoutParams(-1, -2))
        }
        addView(caption, LayoutParams(-1, -2))
    }

    fun showCaption(text: String) {
        if (!live) {
            if (caption.text?.toString() == text) return
            caption.text = text
            syncCaptionVisibility()
            changed()
            return
        }
        val clean = text.trim()
        if (liveStageText == clean && liveStageColor == RuntimeIslandStyle.TEXT_SUBTITLE) return
        liveStageText = clean
        liveStageColor = RuntimeIslandStyle.TEXT_SUBTITLE
        syncCaptionVisibility()
        changed()
    }

    /** Renders a single calm line/two-line message in the fixed bottom stage without collapsing. */
    fun showStage(text: String, primary: Boolean = false, secondary: Boolean = false) {
        if (!live) return
        val clean = text.trim()
        val color = when {
            primary -> RuntimeIslandStyle.TEXT_PRIMARY
            secondary -> RuntimeIslandStyle.TEXT_SECONDARY
            else -> RuntimeIslandStyle.TEXT_SUBTITLE
        }
        if (liveStageText == clean && liveStageColor == color) return
        liveStageText = clean
        liveStageColor = color
        syncCaptionVisibility()
        changed()
    }

    fun showTranscript(text: String) {
        if (!live) return
        // Keep the capsule strictly two layers (header + fixed 2-line stage).
        // LiveService maps user transcript into showStage(...) when no reply is active.
        transcript.visibility = GONE
    }

    fun showPlan(steps: List<NotesTool.PlanStep>) {
        if (!live || plan == steps) return
        plan = steps
        if (plan.isEmpty()) planExpanded = false
        planList.removeAllViews()
        for (step in plan) {
            val (glyph, status, color) = when (step.status) {
                "done" -> Triple("✓", R.string.runtime_stage_done, RuntimeIslandStyle.TEXT_SECONDARY)
                "in_progress" -> Triple("●", R.string.runtime_stage_active, RuntimeIslandStyle.TEXT_PRIMARY)
                "failed" -> Triple("!", R.string.runtime_stage_blocked, RuntimeIslandStyle.AMBER)
                else -> Triple("○", R.string.runtime_stage_pending, RuntimeIslandStyle.TEXT_SECONDARY)
            }
            planList.addView(TextView(context).apply {
                text = "$glyph  ${step.step}"
                contentDescription = context.getString(status, step.step)
                gravity = Gravity.CENTER_VERTICAL
                setTextColor(color)
                textSize = RuntimeIslandStyle.PROGRESS_TEXT_SP
                setPaddingRelative(dp(14), 0, dp(14), 0)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }, LayoutParams(-1, dp(36)))
        }
        renderPlan()
        syncCaptionVisibility()
        changed()
    }

    private fun renderPlan() {
        val current = plan.firstOrNull { it.status == "in_progress" }
            ?: plan.firstOrNull { it.status == "failed" }
            ?: plan.firstOrNull { it.status == "pending" }
            ?: plan.lastOrNull()
        stage.visibility = if (current == null) GONE else VISIBLE
        stage.text = current?.let { "${it.step}  ${if (planExpanded) "⌄" else "›"}" }
        stage.contentDescription = current?.let {
            context.getString(if (planExpanded) R.string.runtime_hide_plan else R.string.runtime_show_plan, it.step)
        }
        val rows = if (planExpanded) plan.size.coerceAtMost(4) else 0
        planScroll.visibility = if (rows > 0) VISIBLE else GONE
        planScroll.layoutParams = planScroll.layoutParams.apply { height = dp(36) * rows }
    }

    fun acceptsPlanScroll(x: Float, y: Float) = planScroll.visibility == VISIBLE &&
        x >= planScroll.left && x < planScroll.right && y >= planScroll.top && y < planScroll.bottom

    /** Updates the bottom progress line on the non-voice main-screen capsule. */
    fun setProgress(text: String) {
        if (live) return
        val trimmed = text.trim()
        if (progressText == trimmed) return
        progressText = trimmed
        syncHeaderText()
        syncCaptionVisibility()
        changed()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val max = (resources.displayMetrics.widthPixels - dp(32)).coerceAtLeast(dp(240))
        val width = resolveSize(minOf(dp(304), max), widthMeasureSpec)
        super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightMeasureSpec)
    }

    private fun styleButton(button: ImageButton, muted: Boolean, highlightWhite: Boolean) {
        val chip = when {
            button === end -> RuntimeIslandStyle.stopChip(density)
            highlightWhite -> GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
            }
            muted -> GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(RuntimeIslandStyle.CHIP_MUTED)
            }
            else -> GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(RuntimeIslandStyle.CHIP_NEUTRAL)
            }
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
        }
        val rippleColor = if (highlightWhite) RuntimeIslandStyle.RIPPLE_DARK else RuntimeIslandStyle.RIPPLE_LIGHT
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
            highlightWhite -> {
                button.setColorFilter(RuntimeIslandStyle.OBSIDIAN_BOTTOM)
                button.setPadding(dp(14), dp(16), dp(13), dp(16))
            }
            button === resume -> {
                button.setColorFilter(RuntimeIslandStyle.ICON_ACTIVE)
                button.setPadding(dp(13), dp(15), dp(13), dp(15))
            }
            else -> {
                button.setColorFilter(if (muted) RuntimeIslandStyle.ICON_MUTED else RuntimeIslandStyle.ICON_ACTIVE)
                button.setPadding(dp(13), dp(15), dp(13), dp(15))
            }
        }
    }

    fun render(
        listening: Boolean,
        reading: Boolean,
        paused: Boolean,
        state: Int,
        manualControl: Boolean = false,
        liveTaskTitle: String = "",
        showSound: Boolean = true
    ) {
        currentPaused = paused
        currentListening = listening
        currentStateRes = state
        this.liveTaskTitle = liveTaskTitle
        ViewCompat.setStateDescription(header, context.getString(state))
        updateHeaderSpacing(paused)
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

        fun icon(button: ImageButton, off: Boolean, drawable: Int, description: Int, highlightWhite: Boolean = false) {
            button.isSelected = off
            button.setImageResource(drawable)
            button.contentDescription = context.getString(description)
            styleButton(button, muted = off, highlightWhite = highlightWhite)
        }
        if (live) {
            mic.visibility = VISIBLE
            sound.visibility = if (showSound) VISIBLE else GONE
            resume.visibility = if (manualControl) VISIBLE else GONE
            icon(
                mic,
                !listening,
                if (!listening) R.drawable.ic_island_mic_off else R.drawable.ic_live_mic,
                if (listening) R.string.island_mic_off else R.string.island_mic_on
            )
            icon(
                sound,
                !reading,
                if (reading) R.drawable.ic_live_sound else R.drawable.ic_live_mute,
                if (reading) R.string.voice_read_off else R.string.voice_read_on
            )
        } else {
            mic.visibility = GONE
            sound.visibility = GONE
            resume.visibility = VISIBLE
        }
        if (resume.visibility == VISIBLE) {
            icon(
                resume,
                false,
                if (paused) R.drawable.ic_overlay_play else R.drawable.ic_overlay_pause,
                if (paused) R.string.voice_continue else R.string.takeover_start_control,
                highlightWhite = paused
            )
        }
    }

    private fun updateHeaderSpacing(paused: Boolean) {
        val stageSize = dp(if (paused) MASCOT_STAGE_COMPACT_DP else MASCOT_STAGE_DP)
        val stageLp = mascotStage.layoutParams
        if (stageLp.width != stageSize || stageLp.height != stageSize) {
            stageLp.width = stageSize
            stageLp.height = stageSize
            mascotStage.layoutParams = stageLp
        }
        val startPad = dp(if (paused) 7 else 9)
        val endPad = dp(if (paused) 2 else 4)
        if (header.paddingStart != startPad || header.paddingEnd != endPad) {
            header.setPadding(startPad, 0, endPad, 0)
        }
        val targetSize = if (paused) 12.5f else RuntimeIslandStyle.LABEL_TEXT_SP
        if (status.textSize / resources.displayMetrics.scaledDensity != targetSize) {
            status.textSize = targetSize
        }
    }

    private fun syncHeaderText() {
        statusDot.visibility = if (currentPaused) VISIBLE else GONE
        val showEq = live && !currentPaused && currentListening && currentStateRes == R.string.island_listening
        val targetWidth: Int
        val targetWeight: Float
        when {
            currentPaused -> {
                status.text = context.getString(currentStateRes)
                status.setTextColor(RuntimeIslandStyle.AMBER)
                targetWidth = 0
                targetWeight = 1f
            }
            live -> {
                status.text = liveTaskTitle.takeIf { currentStateRes == R.string.island_working && it.isNotBlank() }
                    ?: context.getString(currentStateRes)
                status.setTextColor(
                    if (!currentListening) RuntimeIslandStyle.TEXT_MUTED else RuntimeIslandStyle.TEXT_PRIMARY
                )
                targetWidth = if (showEq) LayoutParams.WRAP_CONTENT else 0
                targetWeight = if (showEq) 0f else 1f
            }
            else -> {
                val title = taskTitle.trim().ifBlank { caption.text?.toString().orEmpty().trim() }
                status.text = title.ifBlank { context.getString(R.string.voice_main) }
                status.setTextColor(RuntimeIslandStyle.TEXT_PRIMARY)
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
        if (live) {
            val target = liveStageText.ifBlank { context.getString(R.string.island_hint_listening) }
            val color = if (liveStageText.isBlank()) RuntimeIslandStyle.TEXT_SECONDARY else liveStageColor
            if (caption.text?.toString() != target) {
                updatingCaption = true
                try { caption.text = target } finally { updatingCaption = false }
            }
            caption.visibility = VISIBLE
            divider.visibility = VISIBLE
            caption.setTextColor(color)
            return
        }
        val bottomText = when {
            progressText.isNotBlank() -> progressText
            currentPaused -> context.getString(R.string.island_hint_paused)
            else -> context.getString(R.string.island_hint_working)
        }
        if (caption.text?.toString() != bottomText) {
            updatingCaption = true
            try { caption.text = bottomText } finally { updatingCaption = false }
        }
        caption.visibility = VISIBLE
        divider.visibility = VISIBLE
        caption.setTextColor(
            if (progressText.isBlank()) RuntimeIslandStyle.TEXT_SECONDARY
            else RuntimeIslandStyle.TEXT_PROGRESS
        )
    }

    private enum class MascotRingMode { ACTIVE, PAUSED, MUTED }

    /** Left-anchored circular mascot bay sharing [RuntimeIslandActivityPainter]. */
    private class MascotStage(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val painter = MascotPainter(context)
        private val activityPainter = RuntimeIslandActivityPainter()
        private val discPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = RuntimeIslandStyle.MASCOT_DISC }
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
            val ringRadius = minOf(w, h) / 2f - 1f * density
            canvas.drawCircle(cx, cy, ringRadius, discPaint)

            val motionEnabled = ValueAnimator.areAnimatorsEnabled()
            val active = mode == MascotRingMode.ACTIVE
            val elapsedMs = if (active && motionEnabled) SystemClock.uptimeMillis() - startedAtMs else 0L

            when (mode) {
                MascotRingMode.ACTIVE -> activityPainter.drawOrbit(
                    canvas, cx, cy, ringRadius, density, elapsedMs,
                    degreesOverride = if (motionEnabled) null else 280f
                )
                MascotRingMode.PAUSED -> activityPainter.drawStaticRing(
                    canvas, cx, cy, ringRadius, density, RuntimeIslandStyle.AMBER_RING
                )
                MascotRingMode.MUTED -> activityPainter.drawStaticRing(
                    canvas, cx, cy, ringRadius, density, RuntimeIslandStyle.MUTED_RING
                )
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
        const val OUTER_INSET_DP = 6
        const val MASCOT_STAGE_DP = 36
        const val MASCOT_STAGE_COMPACT_DP = 34
        const val BUTTON_TOUCH_WIDTH_DP = 44
        const val BUTTON_INSET_H_DP = 4
        const val BUTTON_INSET_V_DP = 6
        const val BUTTON_END_PADDING_DP = 2
        const val MAX_TRANSCRIPT_CHARS = 96

        const val COLOR_EQ_CYAN = 0xFF5AC8FA.toInt()
        const val COLOR_EQ_VIOLET = 0xFF9A8CFF.toInt()
        const val COLOR_EQ_PINK = 0xFFFF7EB6.toInt()
    }
}
