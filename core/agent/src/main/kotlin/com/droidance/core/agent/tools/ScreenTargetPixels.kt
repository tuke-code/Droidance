// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.agent.tools

import com.droidance.core.agent.event.DetailAttachmentAddedEventPayload
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlin.math.roundToInt

/**
 * Target coordinates belong to the displayed full-bleed image (or named crop) in exact pixels
 * (x in 0..width-1, y in 0..height-1), never the physical display or a prior frame.
 */
class ScreenTargetPixels(
    private val frame: Pair<Int, Int>?,
    private val images: List<DetailAttachmentAddedEventPayload> = emptyList()
) {
    val frameSize: Pair<Int, Int>? get() = frame

    data class Target(val x: Int, val y: Int, val size: Pair<Int, Int>) {
        val normalized = ModelCoordinateMapper.frameToNormalized(x, y, size)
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
        fun pixel(field: String, length: Int): Int {
            val value = (action[field] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
            require(value != null && value in 0 until length) {
                "$field must be an integer in 0..${length - 1} on the ${size.first}x${size.second} image"
            }
            return value
        }
        return Target(pixel("x", size.first), pixel("y", size.second), size)
    }

    fun requireFrameSize(): Pair<Int, Int> {
        val size = frame
        require(size != null && size.first > 0 && size.second > 0) {
            "Missing target image dimensions. Read the current screen first."
        }
        return size
    }

    fun framePointToNormalized(x: Int, y: Int, xField: String = "x", yField: String = "y"): ModelCoordinateMapper.Point {
        val size = requireFrameSize()
        require(x in 0 until size.first) {
            "$xField=$x must be an integer in 0..${size.first - 1} on the ${size.first}x${size.second} image"
        }
        require(y in 0 until size.second) {
            "$yField=$y must be an integer in 0..${size.second - 1} on the ${size.first}x${size.second} image"
        }
        return ModelCoordinateMapper.frameToNormalized(x, y, size)
    }

    fun frameBoundsToNormalized(left: Int, top: Int, right: Int, bottom: Int): ModelCoordinateMapper.Bounds {
        val size = requireFrameSize()
        require(left in 0..size.first && right in 0..size.first) {
            "region left..right ($left..$right) must be within 0..${size.first} on the ${size.first}x${size.second} image"
        }
        require(top in 0..size.second && bottom in 0..size.second) {
            "region top..bottom ($top..$bottom) must be within 0..${size.second} on the ${size.first}x${size.second} image"
        }
        require(left < right && top < bottom) { "region requires left < right and top < bottom" }
        fun normEdge(v: Int, len: Int): Int =
            ((v.toDouble() * ModelCoordinateMapper.NORMALIZED_MAX) / (len - 1).coerceAtLeast(1))
                .roundToInt().coerceIn(0, ModelCoordinateMapper.NORMALIZED_MAX)
        var nl = normEdge(left, size.first)
        var nr = normEdge(right, size.first)
        if (nr <= nl) {
            if (nl < ModelCoordinateMapper.NORMALIZED_MAX) nr = nl + 1 else nl = (nr - 1).coerceAtLeast(0)
        }
        var nt = normEdge(top, size.second)
        var nb = normEdge(bottom, size.second)
        if (nb <= nt) {
            if (nt < ModelCoordinateMapper.NORMALIZED_MAX) nb = nt + 1 else nt = (nb - 1).coerceAtLeast(0)
        }
        return ModelCoordinateMapper.Bounds(nl, nt, nr, nb)
    }
}
