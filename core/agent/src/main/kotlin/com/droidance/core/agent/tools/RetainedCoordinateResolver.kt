// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.agent.tools

import com.droidance.core.agent.tools.*

import com.droidance.core.agent.event.DetailAttachmentAddedEventPayload
import kotlin.math.roundToInt

/** Maps an explicitly selected retained view back to its still-current original. No device access. */
object RetainedCoordinateResolver {
    // Keep the unrounded projection until dispatch. A normalized full-screen point
    // is suitable for the repetition guard but loses precision on small crops.
    data class Projection(val x: Double, val y: Double, val localX: Int, val localY: Int) {
        val normalized get() = ModelCoordinateMapper.Point(x.roundToInt(), y.roundToInt())

        fun physical(size: Pair<Int, Int>): ModelCoordinateMapper.Point {
            fun axis(value: Double, local: Int, length: Int): Int {
                // The crop occupies [start, end) in the original. Adjust its edge
                // interpolation once to span pixel centers [start, end - 1].
                return ((value * length - local) / 1000.0).roundToInt().coerceIn(0, length - 1)
            }
            return ModelCoordinateMapper.Point(axis(x, localX, size.first), axis(y, localY, size.second))
        }
    }

    fun resolve(
        reference: String, x: Int, y: Int, currentObservationId: String, currentContentRef: String,
        images: List<DetailAttachmentAddedEventPayload>
    ): Projection? {
        if (x !in 0..1000 || y !in 0..1000) return null
        var ref = reference
        var nx = x.toDouble(); var ny = y.toDouble()
        var parentObservationId: String? = null
        val visited = mutableSetOf<String>()
        while (visited.add(ref)) {
            val matches = images.filter { (it.observationId == ref || it.contentRef == ref) &&
                (parentObservationId == null || it.observationId == parentObservationId) }
            if (matches.isEmpty() || matches.map { listOf(it.contentRef, it.sourceContentRef, it.sourceRegion) }.distinct().size != 1) return null
            val image = matches.lastOrNull { it.sourceRegion == null && it.observationId == currentObservationId }
                ?: matches.last()
            val region = image.sourceRegion
            if (region == null) {
                if (image.sourceContentRef != null || image.contentRef != currentContentRef ||
                    matches.none { it.observationId == currentObservationId } ||
                    parentObservationId != null && parentObservationId != currentObservationId) return null
                return Projection(nx, ny, x, y)
            }
            nx = (region.x + nx * region.width / 1000.0) * 1000.0 / region.sourceWidth
            ny = (region.y + ny * region.height / 1000.0) * 1000.0 / region.sourceHeight
            // Content identities validate every link, including nested crops.
            ref = image.sourceContentRef ?: return null
            parentObservationId = image.sourceObservationId
        }
        return null
    }
}
