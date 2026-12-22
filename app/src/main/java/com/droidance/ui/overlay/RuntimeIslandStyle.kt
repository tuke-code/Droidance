// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.ui.overlay

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable

/**
 * Shared obsidian capsule tokens and lightweight Canvas painters used across all
 * Droidance floating islands: Live voice island, main-screen progress island,
 * external virtual-space island, and virtual-space viewer control island.
 */
object RuntimeIslandStyle {
    const val PILL_FILL = "#111216"
    const val HAIRLINE = "#26FFFFFF"
    const val LABEL = "#F5F7FA"
    const val LABEL_SECONDARY = "#B8FFFFFF"
    const val PAUSED_TINT = "#0B0C0E"
    const val STOP_TINT = "#FF4D42"
    const val NEUTRAL_CHIP_FILL = "#18FFFFFF"
    const val PAUSED_CHIP_FILL = "#FFFFFFFF"

    // ── Obsidian capsule palette ──────────────────────────────────────────
    const val OBSIDIAN_TOP = 0xFF1B1D23.toInt()
    const val OBSIDIAN_MID = 0xFF111216.toInt()
    const val OBSIDIAN_BOTTOM = 0xFF0B0C0E.toInt()
    const val RIM_TOP = 0x33FFFFFF
    const val RIM_MID = 0x16FFFFFF
    const val RIM_BOTTOM = 0x0AFFFFFF
    const val MASCOT_DISC = 0x10FFFFFF
    const val ORBIT_CYAN = 0x665AC8FA
    const val AMBER = 0xFFFFB340.toInt()
    const val AMBER_RING = 0xB3FFB340.toInt()
    const val MUTED_RING = 0x2EFFFFFF
    const val TEXT_PRIMARY = 0xFFF5F7FA.toInt()
    const val TEXT_SUBTITLE = 0xE6FFFFFF.toInt()
    const val TEXT_SECONDARY = 0xB8FFFFFF.toInt()
    const val TEXT_PROGRESS = 0xC2FFFFFF.toInt()
    const val TEXT_MUTED = 0x99FFFFFF.toInt()
    const val DIVIDER = 0x17FFFFFF
    const val CHIP_NEUTRAL = 0x18FFFFFF
    const val CHIP_MUTED = 0x0CFFFFFF
    const val ICON_ACTIVE = 0xEBFFFFFF.toInt()
    const val ICON_MUTED = 0x6BFFFFFF
    const val RIPPLE_LIGHT = 0x33FFFFFF
    const val RIPPLE_DARK = 0x26000000
    const val STOP_FILL = 0x2EFF453A
    const val STOP_STROKE = 0x47FF453A
    const val STOP_GLYPH = 0xFFFF4D42.toInt()

    // ── Shared obsidian capsule geometry ──────────────────────────────────
    const val SCALE = 1f
    const val WIDTH_DP = 304f
    const val HEIGHT_DP = 82f
    const val HEADER_HEIGHT_DP = 48f
    const val PROGRESS_ROW_HEIGHT_DP = 33.5f
    const val CAPSULE_RADIUS_DP = 24f
    const val VIEWER_WIDTH_DP = 304f
    const val VIEWER_HEIGHT_DP = 82f
    const val VIEWER_CONTROL_TARGET_DP = 44f
    const val CHIP_SIZE_DP = 36f
    const val STOP_GLYPH_SIZE_DP = 11f
    const val STOP_GLYPH_RADIUS_DP = 2.8f
    const val CHIP_GAP_DP = 8f
    const val EDGE_PADDING_DP = 6f
    const val SPACE_TOGGLE_WIDTH_DP = 0f
    const val SPACE_TOGGLE_ARROW_OFFSET_DP = 12f
    const val MASCOT_LEFT_DP = 6f
    const val MASCOT_SIZE_DP = 36f
    const val MASCOT_LABEL_GAP_DP = 9f
    const val LABEL_INSET_DP = MASCOT_LEFT_DP + MASCOT_SIZE_DP + MASCOT_LABEL_GAP_DP
    const val LABEL_TEXT_SP = 13f
    const val PROGRESS_TEXT_SP = 12.5f
    const val PROGRESS_HORIZONTAL_PADDING_DP = 14f
    const val STATUS_DOT_DP = 6f
    const val STATUS_DOT_GAP_DP = 5f
    const val SIDE_MIN_MARGIN_DP = 16f
    const val BOTTOM_POSITION_FRACTION = .2f

    /** Coral-red rounded square glyph inside the translucent wine-red stop chip. */
    fun stopIcon(density: Float): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(STOP_GLYPH)
        cornerRadius = STOP_GLYPH_RADIUS_DP * density
        val size = (STOP_GLYPH_SIZE_DP * density).toInt()
        setSize(size, size)
    }

    /** Translucent wine-red circular backdrop with a soft border for the stop button. */
    fun stopChip(density: Float): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(STOP_FILL)
        setStroke(maxOf(1, (0.6f * density).toInt()), STOP_STROKE)
    }

    /** Direct Canvas painter for the obsidian gradient body and machined specular rim. */
    class ObsidianSurfacePainter(private val density: Float, private val radiusDp: Float = CAPSULE_RADIUS_DP) {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 0.8f * density
        }
        private val boundsF = RectF()
        private var lastW = -1f
        private var lastH = -1f

        fun draw(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float) {
            val w = right - left
            val h = bottom - top
            if (w <= 0f || h <= 0f) return
            if (w != lastW || h != lastH) {
                lastW = w
                lastH = h
                fillPaint.shader = LinearGradient(
                    0f, top, 0f, bottom,
                    intArrayOf(OBSIDIAN_TOP, OBSIDIAN_MID, OBSIDIAN_BOTTOM),
                    floatArrayOf(0f, 0.54f, 1f),
                    Shader.TileMode.CLAMP
                )
                rimPaint.shader = LinearGradient(
                    0f, top, 0f, bottom,
                    intArrayOf(RIM_TOP, RIM_MID, RIM_BOTTOM),
                    floatArrayOf(0f, 0.48f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
            val radius = minOf(radiusDp * density, minOf(w, h) / 2f)
            boundsF.set(left, top, right, bottom)
            canvas.drawRoundRect(boundsF, radius, radius, fillPaint)
            val inset = rimPaint.strokeWidth / 2f
            boundsF.inset(inset, inset)
            canvas.drawRoundRect(boundsF, (radius - inset).coerceAtLeast(0f), (radius - inset).coerceAtLeast(0f), rimPaint)
        }

        fun setAlpha(alpha: Int) {
            fillPaint.alpha = alpha
            rimPaint.alpha = alpha
        }

        fun setColorFilter(colorFilter: ColorFilter?) {
            fillPaint.colorFilter = colorFilter
            rimPaint.colorFilter = colorFilter
        }
    }

    /** Drawable wrapper over [ObsidianSurfacePainter] for native Android Views. */
    class ObsidianSurfaceDrawable(density: Float, radiusDp: Float = CAPSULE_RADIUS_DP) : Drawable() {
        private val painter = ObsidianSurfacePainter(density, radiusDp)

        override fun draw(canvas: Canvas) {
            painter.draw(canvas, bounds.left.toFloat(), bounds.top.toFloat(), bounds.right.toFloat(), bounds.bottom.toFloat())
        }

        override fun setAlpha(alpha: Int) = painter.setAlpha(alpha)
        override fun setColorFilter(colorFilter: ColorFilter?) = painter.setColorFilter(colorFilter)

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /** Subtle directional indicator kept tiny and clear inside the viewer collapse zone. */
    class SpaceTogglePainter {
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = TEXT_MUTED
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val chevron = Path()
        private var previousDensity = Float.NaN
        private var previousCenterX = Float.NaN
        private var previousCenterY = Float.NaN
        private var previousExpanded = false

        fun draw(canvas: Canvas, density: Float, centerX: Float, centerY: Float, expanded: Boolean) {
            if (density != previousDensity || centerX != previousCenterX ||
                centerY != previousCenterY || expanded != previousExpanded) {
                previousDensity = density
                previousCenterX = centerX
                previousCenterY = centerY
                previousExpanded = expanded
                stroke.strokeWidth = 1.4f * density
                chevron.rewind()
                val dir = if (expanded) -1f else 1f
                val w = 2.6f * density
                val h = 3.2f * density
                chevron.moveTo(centerX - dir * w * 0.5f, centerY - h)
                chevron.lineTo(centerX + dir * w * 0.5f, centerY)
                chevron.lineTo(centerX - dir * w * 0.5f, centerY + h)
            }
            canvas.drawPath(chevron, stroke)
        }
    }

    fun fillColor(): Int = OBSIDIAN_MID

    /** Neutral circular chip for island controls. */
    fun chip(density: Float, fill: String, radiusDp: Float = CHIP_SIZE_DP / 2f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor(fill))
            cornerRadius = density * radiusDp
        }

    fun chipFill(paused: Boolean): String = if (paused) PAUSED_CHIP_FILL else NEUTRAL_CHIP_FILL

    fun chipTint(paused: Boolean): Int =
        if (paused) OBSIDIAN_BOTTOM else ICON_ACTIVE
}
