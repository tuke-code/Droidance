// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.core.agent.tools

import kotlin.math.roundToInt

/** Ephemeral decision aids. Only the source frame is retained as observation evidence. */
data class FrameTargets(
    val points: Map<String, ModelCoordinateMapper.Point>,
    val description: String,
    val detail: Detail? = null,
    val bounds: Map<String, ModelCoordinateMapper.Bounds> = emptyMap(),
    val markedImage: String? = null
) {
    data class Detail(val ref: String, val image: String, val left: Int, val top: Int,
                      val width: Int, val height: Int, val sourceWidth: Int, val sourceHeight: Int) {
        fun resolve(x: Int, y: Int): ModelCoordinateMapper.Point? {
            if (x !in 0..1000 || y !in 0..1000) return null
            return ModelCoordinateMapper.Point(
                ((left * 1000.0 + x * width) / sourceWidth).roundToInt(),
                ((top * 1000.0 + y * height) / sourceHeight).roundToInt()
            )
        }
    }
}
