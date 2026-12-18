// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.agent.tools

import com.droidance.core.agent.event.DetailAttachmentAddedEventPayload
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** Target pixels belong to the attached JPEG or the named crop, never the display or a prior frame. */
class ScreenTargetPixels(
    private val frame: Pair<Int, Int>?,
    private val images: List<DetailAttachmentAddedEventPayload> = emptyList()
) {
    data class Target(val x: Int, val y: Int, val size: Pair<Int, Int>) {
        val normalized = ModelCoordinateMapper.frameToNormalized(x, y, size)
    }

    fun point(action: JsonObject): Target? {
        if ("pixel_x" !in action && "pixel_y" !in action) return null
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
        fun pixel(field: String, length: Int): Int {
            val value = (action[field] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
            require(value != null && value in 0 until length) {
                "$field must be an integer in 0..${length - 1} on the ${size.first}x${size.second} image"
            }
            return value
        }
        return Target(pixel("pixel_x", size.first), pixel("pixel_y", size.second), size)
    }
}
