// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import kotlin.math.roundToInt

/** Fractions of the available travel, so size changes cannot push controls offscreen. */
internal data class IslandPosition(val x: Float, val y: Float) {
    fun moved(dx: Float, dy: Float, travelX: Int, travelY: Int) = IslandPosition(
        if (travelX > 0) (x + dx / travelX).coerceIn(0f, 1f) else x,
        if (travelY > 0) (y + dy / travelY).coerceIn(0f, 1f) else y
    )

    fun awayFrom(px: Int, py: Int, travelX: Int, travelY: Int, width: Int, height: Int): IslandPosition {
        val oppositeY = if (py < (travelY + height) / 2) 1f else 0f
        val top = (oppositeY * travelY).roundToInt()
        if (py !in top until top + height) return copy(y = oppositeY)
        return copy(x = if (px < (travelX + width) / 2) 1f else 0f)
    }
}
