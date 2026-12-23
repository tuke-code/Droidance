// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.agent.device

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.ScrollView
import com.droidance.core.agent.tools.NotesTool
import com.droidance.R
import com.droidance.ui.mascot.MascotFraming
import com.droidance.ui.mascot.MascotMotion
import com.droidance.ui.mascot.MascotPainter
import com.droidance.ui.mascot.MascotPose
import com.droidance.ui.overlay.RuntimeIslandActivityPainter
import com.droidance.ui.overlay.RuntimeIslandAnimations
import com.droidance.ui.overlay.RuntimeIslandLabelView
import com.droidance.ui.overlay.RuntimeIslandPresentation
import com.droidance.ui.overlay.RuntimeIslandStyle
import kotlin.math.abs

/** Shared obsidian capsule control island inside the virtual-space viewer activity. */
@SuppressLint("ViewConstructor")
internal class ViewerControlIslandView(
    context: Context,
    private val onClose: () -> Unit,
    private val onBack: () -> Unit,
    private val onTextInput: () -> Unit,
    private val onToggle: () -> Unit,
    private val onStop: () -> Unit,
    private val onDragStart: (Float, Float) -> Unit,
    private val onDragMove: (Float, Float) -> Unit,
    private val onDragEnd: () -> Unit
) : LinearLayout(context) {
    private val headerRow = LinearLayout(context)
    private val mascotStage: MascotStageView
    private val statusDot = View(context)
    private lateinit var statusView: RuntimeIslandLabelView
    private lateinit var backView: ImageButton
    private lateinit var textInputView: ImageButton
    private lateinit var controlView: ImageButton
    private lateinit var stopView: ImageButton
    private val divider = View(context)
    private val stageView = TextView(context)
    private val planItems = LinearLayout(context)
    private val planScroll = ScrollView(context)
    private var shownPlan = emptyList<NotesTool.PlanStep>()
    private var planExpanded = false
    private var currentTaskTitle = ""

    private fun updateStageAndSize() {
        val hasPlan = shownPlan.isNotEmpty()
        val stageText = when {
            hasPlan -> RuntimeIslandPresentation.activeStage(shownPlan)
            waiting -> currentTaskTitle
            executing && currentTaskTitle.isNotBlank() -> context.getString(R.string.runtime_island_executing)
            else -> ""
        }
        val showStage = stageText.isNotBlank()
        val showItems = hasPlan && planExpanded
        divider.visibility = if (showStage) VISIBLE else GONE
        stageView.visibility = if (showStage) VISIBLE else GONE
        stageView.isClickable = hasPlan
        stageView.isFocusable = hasPlan
        if (hasPlan) {
            val arrow = if (showItems) "⌄" else "›"
            stageView.text = "$stageText  $arrow"
            stageView.setTextColor(RuntimeIslandStyle.TEXT_PRIMARY)
            stageView.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            stageView.contentDescription = context.getString(
                if (showItems) R.string.runtime_hide_plan else R.string.runtime_show_plan,
                stageText
            )
        } else {
            stageView.text = stageText
            stageView.setTextColor(RuntimeIslandStyle.TEXT_PROGRESS)
            stageView.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            stageView.contentDescription = stageText.ifBlank { null }
        }
        val itemsHeight = if (showItems) dp(PLAN_ITEM_HEIGHT_DP) * shownPlan.size.coerceAtMost(4) + dp(4f) else 0
        planScroll.visibility = if (showItems) VISIBLE else GONE
        planScroll.layoutParams = planScroll.layoutParams.apply { height = itemsHeight }
        val stageHeight = if (showStage) maxOf(1, dp(0.5f)) + dp(STAGE_ROW_HEIGHT_DP) else 0
        val height = dp(RuntimeIslandStyle.HEADER_HEIGHT_DP) + stageHeight + itemsHeight
        layoutParams?.let { params ->
            if (params.height != height) {
                params.height = height
                layoutParams = params
            }
        }
    }

    private fun updatePlan(plan: List<NotesTool.PlanStep>) {
        if (plan == shownPlan) return
        shownPlan = plan
        if (plan.isEmpty()) planExpanded = false
        planItems.removeAllViews()
        val padding = dp(RuntimeIslandStyle.PROGRESS_HORIZONTAL_PADDING_DP)
        for (step in plan) {
            val (glyph, status, color) = when (step.status) {
                "done" -> Triple("✓", R.string.runtime_stage_done, RuntimeIslandStyle.TEXT_SECONDARY)
                "in_progress" -> Triple("●", R.string.runtime_stage_active, RuntimeIslandStyle.TEXT_PRIMARY)
                "failed" -> Triple("!", R.string.runtime_stage_blocked, RuntimeIslandStyle.AMBER)
                else -> Triple("○", R.string.runtime_stage_pending, RuntimeIslandStyle.TEXT_SECONDARY)
            }
            planItems.addView(TextView(context).apply {
                text = "$glyph  ${step.step}"
                contentDescription = context.getString(status, step.step)
                textSize = RuntimeIslandStyle.PROGRESS_TEXT_SP
                setTextColor(color)
                gravity = Gravity.CENTER_VERTICAL
                setPaddingRelative(padding, 0, padding, 0)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(PLAN_ITEM_HEIGHT_DP)))
        }
    }

    private var dragStartRawX = 0f
    private var dragStartRawY = 0f
    private var dragging = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var executing = false
    private var waiting = false
    private val density: Float get() = resources.displayMetrics.density
    private val chipSizePx: Int get() = dp(RuntimeIslandStyle.CHIP_SIZE_DP)
    private val controlTargetPx: Int get() = dp(RuntimeIslandStyle.VIEWER_CONTROL_TARGET_DP)
    private fun dp(value: Float): Int = (value * density).toInt()

    private val surfacePainter = RuntimeIslandStyle.ObsidianSurfacePainter(resources.displayMetrics.density)

    init {
        orientation = VERTICAL
        setWillNotDraw(false)
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, RuntimeIslandStyle.CAPSULE_RADIUS_DP * density)
            }
        }

        headerRow.orientation = HORIZONTAL
        headerRow.gravity = Gravity.CENTER_VERTICAL
        headerRow.setPadding(dp(RuntimeIslandStyle.MASCOT_LEFT_DP), 0, dp(2f), 0)

        // Left-anchored mascot bay closes the viewer when tapped.
        mascotStage = MascotStageView(context).apply {
            contentDescription = context.getString(R.string.takeover_close_viewer)
            isFocusable = true
            setOnClickListener { onClose() }
        }
        headerRow.addView(
            mascotStage,
            LayoutParams(dp(RuntimeIslandStyle.MASCOT_SIZE_DP), dp(RuntimeIslandStyle.MASCOT_SIZE_DP))
        )

        statusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(RuntimeIslandStyle.AMBER)
        }
        statusDot.visibility = GONE
        headerRow.addView(
            statusDot,
            LayoutParams(dp(RuntimeIslandStyle.STATUS_DOT_DP), dp(RuntimeIslandStyle.STATUS_DOT_DP)).apply {
                marginStart = dp(RuntimeIslandStyle.MASCOT_LABEL_GAP_DP)
            }
        )

        statusView = RuntimeIslandLabelView(context).apply {
            setLabel("", executing = false)
        }
        headerRow.addView(
            statusView,
            LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                marginStart = dp(RuntimeIslandStyle.MASCOT_LABEL_GAP_DP)
                marginEnd = dp(4f)
            }
        )

        headerRow.addView(
            controlIconChip(R.drawable.ic_overlay_arrow_back, R.string.common_back) { onBack() }
                .also {
                    backView = it
                    it.visibility = GONE
                }
        )
        headerRow.addView(
            controlIconChip(R.drawable.ic_overlay_keyboard, R.string.takeover_text_input) { onTextInput() }
                .also {
                    textInputView = it
                    it.visibility = GONE
                }
        )
        headerRow.addView(
            controlIconChip(R.drawable.ic_overlay_pause, R.string.takeover_start_control) { onToggle() }
                .also { controlView = it }
        )
        headerRow.addView(
            controlIconChip(R.drawable.ic_overlay_stop, R.string.common_stop) { onStop() }
                .also {
                    stopView = it
                    it.setImageDrawable(RuntimeIslandStyle.stopIcon(density))
                    it.clearColorFilter()
                    it.imageTintList = null
                    it.setPadding(0, 0, 0, 0)
                    it.scaleType = ImageView.ScaleType.CENTER
                    it.background = stopBackground()
                }
        )

        divider.setBackgroundColor(RuntimeIslandStyle.DIVIDER)
        val hPad = dp(RuntimeIslandStyle.PROGRESS_HORIZONTAL_PADDING_DP)

        addView(headerRow, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(RuntimeIslandStyle.HEADER_HEIGHT_DP)))
        addView(
            divider,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, dp(0.5f))).apply {
                marginStart = hPad
                marginEnd = hPad
            }
        )
        stageView.apply {
            setTextColor(RuntimeIslandStyle.TEXT_PRIMARY)
            textSize = RuntimeIslandStyle.PROGRESS_TEXT_SP
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(hPad, 0, hPad, 0)
            visibility = GONE
            setOnClickListener {
                if (shownPlan.isNotEmpty()) {
                    planExpanded = !planExpanded
                    updateStageAndSize()
                }
            }
        }
        addView(stageView, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(STAGE_ROW_HEIGHT_DP)))
        planItems.orientation = VERTICAL
        planItems.setPadding(0, 0, 0, dp(4f))
        planScroll.apply {
            visibility = GONE
            addView(planItems)
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) parent.requestDisallowInterceptTouchEvent(true)
                false
            }
        }
        addView(planScroll, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0))
    }

    override fun onDraw(canvas: Canvas) {
        if (Build.VERSION.SDK_INT >= 35) {
            val animated = executing && RuntimeIslandAnimations.areEnabled(context)
            setRequestedFrameRate(
                if (animated || dragging) REQUESTED_FRAME_RATE_CATEGORY_HIGH
                else REQUESTED_FRAME_RATE_CATEGORY_NO_PREFERENCE
            )
        }
        surfacePainter.draw(canvas, 0f, 0f, width.toFloat(), height.toFloat())
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            dragStartRawX = ev.rawX
            dragStartRawY = ev.rawY
            dragging = false
            onDragStart(ev.rawX, ev.rawY)
        }
        if (ev.actionMasked == MotionEvent.ACTION_MOVE &&
            (abs(ev.rawX - dragStartRawX) > touchSlop || abs(ev.rawY - dragStartRawY) > touchSlop)) {
            dragging = true
        }
        return dragging
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (abs(ev.rawX - dragStartRawX) > touchSlop || abs(ev.rawY - dragStartRawY) > touchSlop) dragging = true
                if (dragging) onDragMove(ev.rawX, ev.rawY)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    if (ev.actionMasked == MotionEvent.ACTION_UP) onDragMove(ev.rawX, ev.rawY)
                    onDragEnd()
                }
                dragging = false
            }
        }
        return true
    }

    private fun controlIconChip(drawableRes: Int, description: Int, onClick: () -> Unit): ImageButton =
        ImageButton(context).apply {
            setImageResource(drawableRes)
            contentDescription = context.getString(description)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(13f), dp(15f), dp(13f), dp(15f))
            setOnClickListener { onClick() }
            background = chipBackground(highlightWhite = false)
            imageTintList = ColorStateList.valueOf(RuntimeIslandStyle.ICON_ACTIVE)
            layoutParams = LayoutParams(controlTargetPx, dp(RuntimeIslandStyle.HEADER_HEIGHT_DP))
        }

    private fun chipBackground(highlightWhite: Boolean): InsetDrawable {
        val chip = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (highlightWhite) Color.WHITE else RuntimeIslandStyle.CHIP_NEUTRAL)
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
        }
        val ripple = if (highlightWhite) RuntimeIslandStyle.RIPPLE_DARK else RuntimeIslandStyle.RIPPLE_LIGHT
        val insetH = (controlTargetPx - chipSizePx) / 2
        val insetV = (dp(RuntimeIslandStyle.HEADER_HEIGHT_DP) - chipSizePx) / 2
        return InsetDrawable(RippleDrawable(ColorStateList.valueOf(ripple), chip, mask), insetH, insetV, insetH, insetV)
    }

    private fun stopBackground(): InsetDrawable {
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
        }
        val insetH = (controlTargetPx - chipSizePx) / 2
        val insetV = (dp(RuntimeIslandStyle.HEADER_HEIGHT_DP) - chipSizePx) / 2
        return InsetDrawable(
            RippleDrawable(ColorStateList.valueOf(RuntimeIslandStyle.RIPPLE_LIGHT), RuntimeIslandStyle.stopChip(density), mask),
            insetH, insetV, insetH, insetV
        )
    }

    fun render(
        label: String,
        manual: Boolean,
        teaching: Boolean,
        state: RuntimeIslandPresentation.State,
        taskTitle: String = "",
        plan: List<NotesTool.PlanStep> = emptyList()
    ) {
        executing = state == RuntimeIslandPresentation.State.EXECUTING && !manual && !teaching
        waiting = manual || teaching ||
            state == RuntimeIslandPresentation.State.WAITING_FOR_USER ||
            state == RuntimeIslandPresentation.State.USER_CONTROL ||
            state == RuntimeIslandPresentation.State.WAITING_PERMISSION
        currentTaskTitle = taskTitle.trim()
        updatePlan(plan)
        updateStageAndSize()

        statusDot.visibility = if (waiting) VISIBLE else GONE
        val labelMarginStart = dp(if (waiting) RuntimeIslandStyle.STATUS_DOT_GAP_DP else RuntimeIslandStyle.MASCOT_LABEL_GAP_DP)
        (statusView.layoutParams as LayoutParams).let { lp ->
            if (lp.marginStart != labelMarginStart) {
                lp.marginStart = labelMarginStart
                statusView.layoutParams = lp
            }
        }
        statusView.setLabel(
            label, executing,
            textColor = if (waiting) RuntimeIslandStyle.AMBER else RuntimeIslandStyle.TEXT_PRIMARY
        )

        mascotStage.setState(executing, amberRing = waiting)

        val idle = state == RuntimeIslandPresentation.State.READY
        val userControl = manual || teaching || idle
        backView.visibility = if (userControl) VISIBLE else GONE
        textInputView.visibility = if (userControl && Build.VERSION.SDK_INT >=
            Build.VERSION_CODES.UPSIDE_DOWN_CAKE) VISIBLE else GONE
        controlView.visibility = if (teaching || idle) GONE else VISIBLE
        controlView.setImageResource(if (manual) R.drawable.ic_overlay_play else R.drawable.ic_overlay_pause)
        controlView.contentDescription = context.getString(
            if (manual) R.string.takeover_return_control else R.string.takeover_start_control
        )
        controlView.background = chipBackground(highlightWhite = manual)
        controlView.imageTintList = ColorStateList.valueOf(RuntimeIslandStyle.chipTint(manual))
        if (manual) controlView.setPadding(dp(14f), dp(16f), dp(13f), dp(16f))
        else controlView.setPadding(dp(13f), dp(15f), dp(13f), dp(15f))

        if (Build.VERSION.SDK_INT >= 35 && !executing) {
            setRequestedFrameRate(REQUESTED_FRAME_RATE_CATEGORY_NO_PREFERENCE)
        }
        invalidate()
    }

    fun markActive() {
        invalidate()
        mascotStage.invalidate()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) {
            invalidate()
            mascotStage.invalidate()
        }
    }

    private class MascotStageView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val mascotPainter = MascotPainter(context)
        private val activityPainter = RuntimeIslandActivityPainter()
        private val discPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = RuntimeIslandStyle.MASCOT_DISC }
        private val frame = RectF()
        private var executing = false
        private var amberRing = false
        private var startedAtMs = SystemClock.uptimeMillis()

        fun setState(executing: Boolean, amberRing: Boolean) {
            val changed = this.executing != executing || this.amberRing != amberRing
            if (executing && !this.executing) startedAtMs = SystemClock.uptimeMillis()
            this.executing = executing
            this.amberRing = amberRing
            if (changed) invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w / 2f
            val cy = h / 2f
            val ringRadius = minOf(w, h) / 2f - 1f * density
            canvas.drawCircle(cx, cy, ringRadius, discPaint)

            val animated = executing && RuntimeIslandAnimations.areEnabled(context)
            val elapsedMs = if (animated) SystemClock.uptimeMillis() - startedAtMs else 0L
            if (executing) {
                activityPainter.drawOrbit(
                    canvas, cx, cy, ringRadius, density, elapsedMs,
                    degreesOverride = if (animated) null else 280f
                )
            } else {
                activityPainter.drawStaticRing(
                    canvas, cx, cy, ringRadius, density,
                    if (amberRing) RuntimeIslandStyle.AMBER_RING else RuntimeIslandStyle.MUTED_RING
                )
            }
            val inset = 2.5f * density
            frame.set(inset, inset, w - inset, h - inset)
            mascotPainter.draw(
                canvas, frame, MascotFraming.FULL,
                if (executing) MascotMotion.loopingDancePose(elapsedMs, !animated) else MascotPose()
            )
            if (animated && isAttachedToWindow && isShown && windowVisibility == VISIBLE) {
                postInvalidateOnAnimation()
            }
        }
    }

    private companion object {
        const val STAGE_ROW_HEIGHT_DP = 40f
        const val PLAN_ITEM_HEIGHT_DP = 36f
    }
}
