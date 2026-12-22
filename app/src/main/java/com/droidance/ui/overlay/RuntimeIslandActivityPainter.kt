// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.ui.overlay

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.SweepGradient

/** Shared execution orbit and static state rings for all obsidian islands. */
class RuntimeIslandActivityPainter {
    private val orbitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val staticRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val rotation = Matrix()
    private val shader = SweepGradient(
        0f, 0f,
        intArrayOf(
            Color.TRANSPARENT,
            Color.TRANSPARENT,
            RuntimeIslandStyle.ORBIT_CYAN,
            Color.WHITE,
            Color.TRANSPARENT
        ),
        floatArrayOf(0f, 0.56f, 0.78f, 0.95f, 1f)
    )

    fun drawOrbit(canvas: Canvas, centerX: Float, centerY: Float, density: Float, elapsedMs: Long) {
        val radiusPx = (RuntimeIslandStyle.MASCOT_SIZE_DP / 2f - 1f) * density
        drawOrbit(canvas, centerX, centerY, radiusPx, density, elapsedMs)
    }

    fun drawOrbit(
        canvas: Canvas,
        centerX: Float,
        centerY: Float,
        radiusPx: Float,
        density: Float,
        elapsedMs: Long,
        degreesOverride: Float? = null
    ) {
        val degrees = degreesOverride ?: ((elapsedMs % ORBIT_PERIOD_MS) * 360f / ORBIT_PERIOD_MS)
        rotation.setRotate(degrees)
        rotation.postTranslate(centerX, centerY)
        shader.setLocalMatrix(rotation)
        orbitPaint.shader = shader
        orbitPaint.strokeWidth = 1.6f * density
        canvas.drawCircle(centerX, centerY, radiusPx, orbitPaint)
    }

    fun drawStaticRing(canvas: Canvas, centerX: Float, centerY: Float, radiusPx: Float, density: Float, color: Int) {
        staticRingPaint.color = color
        staticRingPaint.strokeWidth = 1.4f * density
        canvas.drawCircle(centerX, centerY, radiusPx, staticRingPaint)
    }

    companion object {
        // Divides the cached eight-second mascot cycle for seamless loop boundaries.
        const val ORBIT_PERIOD_MS = 2_000L
    }
}
