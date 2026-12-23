// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.agent.tools

import com.droidance.core.agent.event.DetailAttachmentAddedEventPayload
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/**
 * Target coordinates use unified 0..1000 normalized space on the full-bleed image (or named crop),
 * where (0,0) is top-left and (1000,1000) is bottom-right.
 */
class ScreenTargetPixels(
    private val frame: Pair<Int, Int>?,
    private val images: List<DetailAttachmentAddedEventPayload> = emptyList()
) {
    val frameSize: Pair<Int, Int>? get() = frame

    data class Target(val x: Int, val y: Int, val size: Pair<Int, Int>) {
        val normalized = ModelCoordinateMapper.Point(x, y)
    }

    fun point(action: JsonObject): Target? {
        if ("x" !in action && "y" !in action) return null
        val ref = (action["coordinate_ref"] as? JsonPrimitive)?.content
        val size = if (ref == null) frame else {
            images.filter { it.observationId == ref && it.sourceRegion != null }
                .map { it.width to it.height }.distinct().singleOrNull()?.let {
                    (it.first ?: return@let null) to (it.second ?: return@let null)
                }
        }
        require(size != null && size.first > 0 && size.second > 0) {
            "Missing target image dimensions. Read the current screen or use the exact crop_ref."
        }
        fun coord(field: String): Int {
            val value = (action[field] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
            require(value != null && value in 0..ModelCoordinateMapper.NORMALIZED_MAX) {
                "$field must be an integer in 0..${ModelCoordinateMapper.NORMALIZED_MAX} (normalized image coordinates)"
            }
            return value
        }
        return Target(coord("x"), coord("y"), size)
    }
}
