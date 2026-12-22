// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.ui.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import com.droidance.R
import com.droidance.ui.mascot.*
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max

/** Renders the shared obsidian capsule for the external virtual-space overlay. */
@Singleton
class RuntimeSurfaceBitmapRenderer @Inject constructor(
    @ApplicationContext private val context: Context
) {
    /** Action slot semantics: OPEN opens viewer / pauses, TAKEOVER pauses, RESUME returns control. */
    enum class IslandAction { OPEN, TAKEOVER, RESUME, NONE }

    data class IslandBitmap(
        val png: ByteArray,
        val topOffsetPx: Int,
        val widthPx: Int,
        val heightPx: Int,
        val stopButtonLeftPx: Int
    )

    internal data class IslandLayout(
        val widthPx: Int,
        val heightPx: Int,
        val paddingPx: Int,
        val stopButtonLeftPx: Int
    )

    private val metrics = context.resources.displayMetrics
    private val density = metrics.density
    private val pointerPng: ByteArray by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        renderPointerBitmap()
    }
    private val mascotPainter by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { MascotPainter(context) }
    private val titlePainter = RuntimeIslandTextPainter(
        context,
        textSizeSp = RuntimeIslandStyle.LABEL_TEXT_SP,
        mediumWeight = true,
        textColor = RuntimeIslandStyle.TEXT_PRIMARY
    )
    private val progressPainter = RuntimeIslandTextPainter(
        context,
        textSizeSp = RuntimeIslandStyle.PROGRESS_TEXT_SP,
        mediumWeight = false,
        textColor = RuntimeIslandStyle.TEXT_PROGRESS
    )
    private val activityPainter = RuntimeIslandActivityPainter()
    private val surfacePainter = RuntimeIslandStyle.ObsidianSurfacePainter(density)
    private val discPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = RuntimeIslandStyle.MASCOT_DISC }
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = RuntimeIslandStyle.DIVIDER }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = RuntimeIslandStyle.AMBER }
    private val stopStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = RuntimeIslandStyle.STOP_STROKE
        style = Paint.Style.STROKE
        strokeWidth = dpFloat(0.6f)
    }
    private val chipFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val glyphStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val glyphFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val labelBounds = RectF()
    private val progressBounds = RectF()
    private val mascotBounds = RectF()
    private val chipBounds = RectF()
    private val glyphPath = Path()

    internal fun islandLayout(collapsed: Boolean = false): IslandLayout {
        val padding = dp(ISLAND_SHADOW_PADDING_DP)
        val height = if (collapsed) dp(RuntimeIslandStyle.HEADER_HEIGHT_DP)
        else max(dp(RuntimeIslandStyle.HEIGHT_DP), titlePainter.heightPx() + dp(RuntimeIslandStyle.PROGRESS_ROW_HEIGHT_DP))
        val width = if (collapsed) height else islandWidthPx()
        val stopLeft = width - dp(RuntimeIslandStyle.EDGE_PADDING_DP) - dp(RuntimeIslandStyle.CHIP_SIZE_DP)
        return IslandLayout(
            width + padding * 2,
            height + padding * 2,
            padding,
            stopButtonLeftPx = stopLeft + padding
        )
    }

    @Synchronized
    fun renderIsland(
        currentActionText: String,
        action: IslandAction,
        paused: Boolean,
        state: RuntimeIslandPresentation.State,
        phase: Float,
        collapsed: Boolean = false,
        progressText: String = ""
    ): IslandBitmap {
        val layout = islandLayout(collapsed)
        val bitmap = Bitmap.createBitmap(layout.widthPx, layout.heightPx, Bitmap.Config.ARGB_8888)
        if (collapsed) {
            val canvas = Canvas(bitmap)
            drawCollapsedStatic(canvas, layout)
            drawCollapsedActivity(
                canvas, layout,
                state == RuntimeIslandPresentation.State.EXECUTING && !paused,
                paused || state != RuntimeIslandPresentation.State.EXECUTING,
                RuntimeIslandAnimations.areEnabled(context),
                (phase * MascotMotion.CYCLE_MS).toLong()
            )
        } else {
            drawIsland(Canvas(bitmap), layout, currentActionText, action, paused, state, phase, progressText)
        }
        return IslandBitmap(
            png = bitmap.toPng().also { bitmap.recycle() },
            topOffsetPx = RuntimeIslandPosition.defaultTopPx(screenHeightPx(), layout.heightPx),
            widthPx = layout.widthPx,
            heightPx = layout.heightPx,
            stopButtonLeftPx = layout.stopButtonLeftPx
        )
    }

    internal fun drawCollapsedStatic(canvas: Canvas, layout: IslandLayout) {
        val padding = layout.paddingPx.toFloat()
        surfacePainter.draw(canvas, padding, padding, layout.widthPx - padding, layout.heightPx - padding)
        val cx = layout.widthPx / 2f
        val cy = layout.heightPx / 2f
        val discRadius = dpFloat(RuntimeIslandStyle.MASCOT_SIZE_DP / 2f - 1f)
        canvas.drawCircle(cx, cy, discRadius, discPaint)
    }

    internal fun drawCollapsedActivity(
        canvas: Canvas,
        layout: IslandLayout,
        executing: Boolean,
        amberRing: Boolean,
        motionEnabled: Boolean,
        elapsedMs: Long
    ) {
        val cx = layout.widthPx / 2f
        val cy = layout.heightPx / 2f
        val ringRadius = dpFloat(RuntimeIslandStyle.MASCOT_SIZE_DP / 2f - 1f)
        if (executing) {
            activityPainter.drawOrbit(
                canvas, cx, cy, ringRadius, density, elapsedMs,
                degreesOverride = if (motionEnabled) null else 280f
            )
        } else {
            activityPainter.drawStaticRing(
                canvas, cx, cy, ringRadius, density,
                if (amberRing) RuntimeIslandStyle.AMBER_RING else RuntimeIslandStyle.MUTED_RING
            )
        }
        val size = dpFloat(RuntimeIslandStyle.MASCOT_SIZE_DP - 5f)
        mascotBounds.set(cx - size / 2f, cy - size / 2f, cx + size / 2f, cy + size / 2f)
        mascotPainter.draw(
            canvas, mascotBounds, MascotFraming.FULL,
            if (executing) MascotMotion.loopingDancePose(elapsedMs, !motionEnabled) else MascotPose()
        )
    }

    @Synchronized
    internal fun drawIsland(
        canvas: Canvas,
        layout: IslandLayout,
        currentActionText: String,
        action: IslandAction,
        paused: Boolean,
        state: RuntimeIslandPresentation.State,
        phase: Float,
        progressText: String = ""
    ) {
        val executing = state == RuntimeIslandPresentation.State.EXECUTING && !paused
        val motionEnabled = RuntimeIslandAnimations.areEnabled(context)
        drawIslandStatic(canvas, layout, currentActionText, action, paused, state, progressText)
        drawIslandActivity(
            canvas, layout, action, executing,
            paused || state != RuntimeIslandPresentation.State.EXECUTING,
            motionEnabled,
            if (motionEnabled) (phase * MascotMotion.CYCLE_MS).toLong() else 0L
        )
    }

    @Synchronized
    internal fun drawIslandStatic(
        canvas: Canvas,
        layout: IslandLayout,
        currentActionText: String,
        action: IslandAction,
        paused: Boolean,
        state: RuntimeIslandPresentation.State = if (paused) RuntimeIslandPresentation.State.USER_CONTROL else RuntimeIslandPresentation.State.EXECUTING,
        progressText: String = ""
    ) {
        val padding = layout.paddingPx
        val totalHeight = layout.heightPx - padding * 2
        val headerHeight = dp(RuntimeIslandStyle.HEADER_HEIGHT_DP)
        val headerCenterY = headerHeight / 2f
        val chipSize = dp(RuntimeIslandStyle.CHIP_SIZE_DP)
        val gap = dp(RuntimeIslandStyle.CHIP_GAP_DP)
        val pillWidth = layout.widthPx - padding * 2
        val stopLeft = layout.stopButtonLeftPx - padding
        val hasActionChip = action != IslandAction.NONE
        val actionLeft = if (hasActionChip) stopLeft - gap - chipSize else stopLeft
        val waiting = paused || state == RuntimeIslandPresentation.State.WAITING_FOR_USER ||
            state == RuntimeIslandPresentation.State.USER_CONTROL ||
            state == RuntimeIslandPresentation.State.WAITING_PERMISSION

        val save = canvas.save()
        canvas.translate(padding.toFloat(), padding.toFloat())

        // Obsidian vertical gradient + specular rim stroke
        surfacePainter.draw(canvas, 0f, 0f, pillWidth.toFloat(), totalHeight.toFloat())

        // Left mascot bay backing disc
        val mascotCenterX = dpFloat(RuntimeIslandStyle.MASCOT_LEFT_DP + RuntimeIslandStyle.MASCOT_SIZE_DP / 2f)
        val ringRadius = dpFloat(RuntimeIslandStyle.MASCOT_SIZE_DP / 2f - 1f)
        canvas.drawCircle(mascotCenterX, headerCenterY, ringRadius, discPaint)

        // Header text (task title or amber waiting/paused status)
        var labelLeft = dpFloat(RuntimeIslandStyle.LABEL_INSET_DP)
        if (waiting) {
            val dotRadius = dpFloat(RuntimeIslandStyle.STATUS_DOT_DP / 2f)
            canvas.drawCircle(labelLeft + dotRadius, headerCenterY, dotRadius, dotPaint)
            labelLeft += dpFloat(RuntimeIslandStyle.STATUS_DOT_DP + RuntimeIslandStyle.STATUS_DOT_GAP_DP)
        }
        val labelRight = (actionLeft - gap).toFloat()
        labelBounds.set(labelLeft, 0f, labelRight, headerHeight.toFloat())
        titlePainter.draw(
            canvas, labelBounds, currentActionText,
            colorOverride = if (waiting) RuntimeIslandStyle.AMBER else RuntimeIslandStyle.TEXT_PRIMARY
        )

        // Right control chips
        if (hasActionChip) {
            val glyph = if (action == IslandAction.OPEN)
                if (paused) IslandAction.RESUME else IslandAction.TAKEOVER else action
            drawChip(
                canvas, actionLeft, headerCenterY, chipSize,
                fill = if (paused) Color.WHITE else RuntimeIslandStyle.CHIP_NEUTRAL,
                stroke = false
            ) { cx, cy, unit ->
                drawActionGlyph(canvas, cx, cy, unit, glyph, RuntimeIslandStyle.chipTint(paused))
            }
        }
        drawChip(canvas, stopLeft, headerCenterY, chipSize, RuntimeIslandStyle.STOP_FILL, stroke = true) { cx, cy, unit ->
            drawStopGlyph(canvas, cx, cy, unit)
        }

        // Hairline divider + bottom operation progress row
        val dividerPad = dpFloat(RuntimeIslandStyle.PROGRESS_HORIZONTAL_PADDING_DP)
        val dividerTop = headerHeight.toFloat()
        val dividerH = max(1f, dpFloat(0.5f))
        canvas.drawRect(dividerPad, dividerTop, pillWidth - dividerPad, dividerTop + dividerH, dividerPaint)

        val progressTop = dividerTop + dividerH
        val progressTextToDraw = progressText.trim().ifBlank {
            if (state == RuntimeIslandPresentation.State.EXECUTING && !paused) {
                context.getString(R.string.runtime_island_executing)
            } else {
                RuntimeIslandPresentation.label(context, state)
            }
        }
        progressBounds.set(dividerPad, progressTop, pillWidth - dividerPad, totalHeight.toFloat() - dpFloat(2f))
        progressPainter.draw(canvas, progressBounds, progressTextToDraw)

        canvas.restoreToCount(save)
    }

    @Synchronized
    internal fun drawIslandActivity(
        canvas: Canvas,
        layout: IslandLayout,
        action: IslandAction,
        executing: Boolean,
        amberRing: Boolean,
        motionEnabled: Boolean,
        elapsedMs: Long
    ) {
        val padding = layout.paddingPx
        val headerCenterY = dp(RuntimeIslandStyle.HEADER_HEIGHT_DP) / 2f
        val mascotCenterX = dpFloat(RuntimeIslandStyle.MASCOT_LEFT_DP + RuntimeIslandStyle.MASCOT_SIZE_DP / 2f)
        val ringRadius = dpFloat(RuntimeIslandStyle.MASCOT_SIZE_DP / 2f - 1f)
        val save = canvas.save()
        canvas.translate(padding.toFloat(), padding.toFloat())
        if (executing) {
            activityPainter.drawOrbit(
                canvas, mascotCenterX, headerCenterY, ringRadius, density, elapsedMs,
                degreesOverride = if (motionEnabled) null else 280f
            )
        } else {
            activityPainter.drawStaticRing(
                canvas, mascotCenterX, headerCenterY, ringRadius, density,
                if (amberRing) RuntimeIslandStyle.AMBER_RING else RuntimeIslandStyle.MUTED_RING
            )
        }
        val mascotSize = dpFloat(RuntimeIslandStyle.MASCOT_SIZE_DP - 5f)
        mascotBounds.set(
            mascotCenterX - mascotSize / 2f,
            headerCenterY - mascotSize / 2f,
            mascotCenterX + mascotSize / 2f,
            headerCenterY + mascotSize / 2f
        )
        mascotPainter.draw(
            canvas, mascotBounds, MascotFraming.FULL,
            if (executing) MascotMotion.loopingDancePose(elapsedMs, !motionEnabled) else MascotPose()
        )
        canvas.restoreToCount(save)
    }

    private fun islandWidthPx(): Int {
        val maxWidth = screenWidthPx() - dp(RuntimeIslandStyle.SIDE_MIN_MARGIN_DP) * 2
        return dp(RuntimeIslandStyle.WIDTH_DP).coerceAtMost(maxWidth)
    }

    private fun drawChip(
        canvas: Canvas,
        left: Int,
        centerY: Float,
        size: Int,
        fill: Int,
        stroke: Boolean,
        glyph: (Float, Float, Float) -> Unit
    ) {
        chipBounds.set(left.toFloat(), centerY - size / 2f, (left + size).toFloat(), centerY + size / 2f)
        chipFillPaint.color = fill
        val r = size / 2f
        canvas.drawRoundRect(chipBounds, r, r, chipFillPaint)
        if (stroke) {
            val inset = stopStrokePaint.strokeWidth / 2f
            chipBounds.inset(inset, inset)
            canvas.drawRoundRect(chipBounds, r - inset, r - inset, stopStrokePaint)
        }
        glyph(left + r, centerY, density)
    }

    private fun drawActionGlyph(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        unit: Float,
        action: IslandAction,
        tint: Int
    ) {
        glyphStrokePaint.color = tint
        glyphStrokePaint.strokeWidth = unit * 1.7f
        when (action) {
            IslandAction.NONE -> Unit
            IslandAction.OPEN -> {
                val arm = unit * 4.8f
                val tip = unit * 2.4f
                canvas.drawLine(cx - arm, cy + arm, cx + arm, cy - arm, glyphStrokePaint)
                glyphPath.rewind()
                glyphPath.moveTo(cx + arm - tip, cy - arm)
                glyphPath.lineTo(cx + arm, cy - arm)
                glyphPath.lineTo(cx + arm, cy - arm + tip)
                canvas.drawPath(glyphPath, glyphStrokePaint)
                glyphPath.rewind()
                glyphPath.moveTo(cx - arm + tip, cy + arm)
                glyphPath.lineTo(cx - arm, cy + arm)
                glyphPath.lineTo(cx - arm, cy + arm - tip)
                canvas.drawPath(glyphPath, glyphStrokePaint)
            }
            IslandAction.TAKEOVER -> {
                val half = unit * 5.2f
                val gap = unit * 2.5f
                glyphStrokePaint.strokeWidth = unit * 2.2f
                canvas.drawLine(cx - gap, cy - half, cx - gap, cy + half, glyphStrokePaint)
                canvas.drawLine(cx + gap, cy - half, cx + gap, cy + half, glyphStrokePaint)
            }
            IslandAction.RESUME -> {
                glyphFillPaint.color = tint
                val half = unit * 5.2f
                glyphPath.rewind()
                glyphPath.moveTo(cx - half * 0.58f, cy - half)
                glyphPath.lineTo(cx + half * 0.92f, cy)
                glyphPath.lineTo(cx - half * 0.58f, cy + half)
                glyphPath.close()
                canvas.drawPath(glyphPath, glyphFillPaint)
            }
        }
    }

    private fun drawStopGlyph(canvas: Canvas, cx: Float, cy: Float, unit: Float) {
        val half = unit * RuntimeIslandStyle.STOP_GLYPH_SIZE_DP / 2f
        glyphFillPaint.color = RuntimeIslandStyle.STOP_GLYPH
        chipBounds.set(cx - half, cy - half, cx + half, cy + half)
        val r = unit * RuntimeIslandStyle.STOP_GLYPH_RADIUS_DP
        canvas.drawRoundRect(chipBounds, r, r, glyphFillPaint)
    }

    fun pointerBitmapPng(): ByteArray = pointerPng

    private fun renderPointerBitmap(): ByteArray =
        HandCursorBitmap.of(context, dp(POINTER_SIZE_DP)).toPng()

    internal fun screenBounds(): android.graphics.Rect {
        val display = context.getSystemService(android.hardware.display.DisplayManager::class.java)
            .getDisplay(android.view.Display.DEFAULT_DISPLAY)
        val size = android.util.DisplayMetrics()
        display.getRealMetrics(size)
        return android.graphics.Rect(0, 0, size.widthPixels, size.heightPixels)
    }

    private fun screenWidthPx(): Int = screenBounds().width()
    private fun screenHeightPx(): Int = screenBounds().height()

    private fun Bitmap.toPng(): ByteArray = ByteArrayOutputStream().use { output ->
        check(compress(Bitmap.CompressFormat.PNG, 100, output))
        output.toByteArray()
    }

    private fun dp(value: Float): Int = max(1, (value * density).toInt())
    private fun dpFloat(value: Float): Float = value * density

    private companion object {
        const val POINTER_SIZE_DP = 36f
        const val ISLAND_SHADOW_PADDING_DP = 12f
    }
}
