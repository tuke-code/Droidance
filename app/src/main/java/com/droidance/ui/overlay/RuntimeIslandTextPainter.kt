// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.ui.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import kotlin.math.ceil
import kotlin.math.max

/** Single-line clipped text painter shared across the external bitmap island and viewer island. */
class RuntimeIslandTextPainter(
    context: Context,
    private val textSizeSp: Float = RuntimeIslandStyle.LABEL_TEXT_SP,
    private val mediumWeight: Boolean = true,
    private val textColor: Int = RuntimeIslandStyle.TEXT_PRIMARY
) {
    private val metrics = context.resources.displayMetrics
    private val actionPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = textColor
        textSize = textSizeSp * metrics.scaledDensity
        letterSpacing = if (mediumWeight) -0.01f else 0f
        typeface = Typeface.create(if (mediumWeight) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
    }
    private val fontMetrics = actionPaint.fontMetrics
    private val baselineOffset = -(fontMetrics.ascent + fontMetrics.descent) / 2f
    private var cachedAction: String? = null
    private var cachedWidth = Float.NaN
    private var displayedAction = ""

    fun heightPx(): Int = ceil(
        max(
            RuntimeIslandStyle.HEADER_HEIGHT_DP * metrics.density,
            fontMetrics.descent - fontMetrics.ascent + 12f * metrics.density
        )
    ).toInt()

    fun draw(canvas: Canvas, bounds: RectF, action: String, colorOverride: Int? = null) {
        if (bounds.width() <= 0f || action.isEmpty()) return
        val save = canvas.save()
        canvas.clipRect(bounds)
        if (cachedAction != action || cachedWidth != bounds.width()) {
            cachedAction = action
            cachedWidth = bounds.width()
            displayedAction = ellipsize(action, actionPaint, cachedWidth)
        }
        val previous = actionPaint.color
        if (colorOverride != null) actionPaint.color = colorOverride
        val baseline = bounds.centerY() + baselineOffset
        canvas.drawText(displayedAction, bounds.left, baseline, actionPaint)
        if (colorOverride != null) actionPaint.color = previous
        canvas.restoreToCount(save)
    }

    private fun ellipsize(text: String, paint: TextPaint, width: Float): String =
        TextUtils.ellipsize(text, paint, width, TextUtils.TruncateAt.END).toString()
}
