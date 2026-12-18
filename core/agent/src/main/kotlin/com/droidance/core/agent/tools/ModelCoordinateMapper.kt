// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.agent.tools

import com.droidance.core.agent.tools.*

import com.droidance.core.agent.event.ToolExecutionResult
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.math.roundToInt

enum class CropSourceSpace { FULL_DISPLAY, CURRENT_VIEW }

class ModelCoordinateMapper(
    private val scale: Float,
    private val modelSize: Pair<Int, Int>? = null,
    private val physicalSize: Pair<Int, Int>? = null,
    private val physicalOrigin: Point = Point(0, 0)
) {
    data class Point(val x: Int, val y: Int)
    data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    fun cropBounds(source: CropSourceSpace, bounds: Bounds, fullSize: Pair<Int, Int>): Bounds {
        val mapper = if (source == CropSourceSpace.FULL_DISPLAY)
            ModelCoordinateMapper(1f, fullSize, fullSize) else this
        return mapper.toPhysicalBounds(bounds.left, bounds.top, bounds.right, bounds.bottom)
    }

    sealed class MappingResult {
        data class Valid(val point: Point) : MappingResult()
        data class Invalid(val result: ToolExecutionResult) : MappingResult()
    }

    /** Internal normalized points for gestures and guard checks. Image-pixel taps use projectPixel. */
    fun mapToPhysical(x: Int, y: Int): MappingResult {
        val model = modelSize
        if (model == null) {
            if (x < 0 || y < 0) {
                return MappingResult.Invalid(
                    ToolProtocolResult.notExecuted(
                        code = "COORDINATE_OUT_OF_RANGE",
                        retryable = true,
                        details = buildJsonObject {
                            put("x", JsonPrimitive(x))
                            put("y", JsonPrimitive(y))
                            put("allowed_min", JsonPrimitive(0))
                        }
                    )
                )
            }
            return MappingResult.Valid(toPhysical(x, y))
        }
        if (x in 0..NORMALIZED_MAX && y in 0..NORMALIZED_MAX) {
            return MappingResult.Valid(toPhysical(x, y))
        }
        return MappingResult.Invalid(
            ToolProtocolResult.notExecuted(
                code = "COORDINATE_OUT_OF_RANGE",
                retryable = true,
                details = buildJsonObject {
                    put("x", JsonPrimitive(x))
                    put("y", JsonPrimitive(y))
                    put("allowed_min", JsonPrimitive(0))
                    put("allowed_max", JsonPrimitive(NORMALIZED_MAX))
                    put("frame_width", JsonPrimitive(model.first))
                    put("frame_height", JsonPrimitive(model.second))
                }
            )
        )
    }

    // The JPEG's two integer dimensions may have rounded in different directions.
    // Map normalized edges directly into the source viewport, never via a JPEG pixel.
    private val effectiveScale = scale.takeIf { it.isFinite() && it > 0f }?.toDouble() ?: 1.0
    private val extent = modelSize?.let { model ->
        if (physicalSize != null && physicalOrigin == Point(0, 0) && effectiveScale <= 1.0) {
            physicalSize
        } else {
            // Magnified views cover only a subregion, even when anchored at (0,0).
            (model.first / effectiveScale).roundToInt().coerceAtLeast(1) to
                (model.second / effectiveScale).roundToInt().coerceAtLeast(1)
        }
    }

    private fun project(value: Int, origin: Int, length: Int?, limit: Int?, edge: Boolean): Int {
        // Points span first to last pixel center. Rectangle edges span [0, length].
        val offset = when {
            length == null -> (value / effectiveScale).roundToInt()
            edge -> (value.toDouble() * length / NORMALIZED_MAX).roundToInt().coerceIn(0, length)
            else -> normalizedPointToFrame(value, length)
        }
        val raw = origin + offset
        if (limit == null) return raw
        return raw.coerceIn(0, (if (edge) limit else limit - 1).coerceAtLeast(0))
    }

    /** Project a validated displayed-image pixel target directly into physical display pixels in one step. */
    fun projectPixel(target: ScreenTargetPixels.Target): Point? {
        val viewport = extent ?: return null
        if (target.size != modelSize || viewport.first <= 0 || viewport.second <= 0 ||
            target.x !in 0 until target.size.first || target.y !in 0 until target.size.second ||
            physicalSize?.let { it.first <= 0 || it.second <= 0 } == true) return null
        fun axis(value: Int, source: Int, length: Int, origin: Int, limit: Int?): Int {
            val point = origin + (value.toDouble() * (length - 1) / (source - 1).coerceAtLeast(1)).roundToInt()
            return if (limit == null) point else point.coerceIn(0, limit - 1)
        }
        return Point(
            axis(target.x, target.size.first, viewport.first, physicalOrigin.x, physicalSize?.first),
            axis(target.y, target.size.second, viewport.second, physicalOrigin.y, physicalSize?.second)
        )
    }

    fun toPhysical(x: Int, y: Int): Point = Point(
        project(x, physicalOrigin.x, extent?.first, physicalSize?.first, false),
        project(y, physicalOrigin.y, extent?.second, physicalSize?.second, false)
    )

    fun toModel(x: Int, y: Int): Point {
        fun inverse(offset: Int, length: Int?) = if (length == null) (offset * effectiveScale).roundToInt()
            else frameToNormalized(offset, length)
        return Point(inverse(x - physicalOrigin.x, extent?.first), inverse(y - physicalOrigin.y, extent?.second))
    }

    fun toPhysicalBounds(left: Int, top: Int, right: Int, bottom: Int): Bounds {
        fun axis(start: Int, end: Int, origin: Int, length: Int?, limit: Int?): Pair<Int, Int> {
            val firstEdge = project(start, origin, length, limit, true)
            val lastEdge = project(end, origin, length, limit, true)
            if (end <= start || limit == 0) return firstEdge to lastEdge
            // Preserve a non-empty selection even if both edges round to the outer boundary.
            val maxPixel = if (length != null) project(NORMALIZED_MAX, origin, length, limit, false)
                else limit?.minus(1) ?: Int.MAX_VALUE
            val first = minOf(firstEdge, maxPixel)
            return first to maxOf(first + 1, lastEdge)
        }
        val (x0, x1) = axis(left, right, physicalOrigin.x, extent?.first, physicalSize?.first)
        val (y0, y1) = axis(top, bottom, physicalOrigin.y, extent?.second, physicalSize?.second)
        return Bounds(x0, y0, x1, y1)
    }

    companion object {
        const val NORMALIZED_MAX = 1000

        fun normalizedToFrame(x: Int, y: Int, frameSize: Pair<Int, Int>): Point = Point(
            normalizedPointToFrame(x, frameSize.first),
            normalizedPointToFrame(y, frameSize.second)
        )

        private fun normalizedPointToFrame(value: Int, frameLength: Int): Int {
            if (frameLength <= 1) return 0
            return (value.toDouble() * (frameLength - 1) / NORMALIZED_MAX)
                .roundToInt()
                .coerceIn(0, frameLength - 1)
        }

        fun frameToNormalized(x: Int, y: Int, size: Pair<Int, Int>) =
            Point(frameToNormalized(x, size.first), frameToNormalized(y, size.second))

        private fun frameToNormalized(value: Int, frameLength: Int): Int {
            if (frameLength <= 1) return 0
            return (value.toDouble() * NORMALIZED_MAX / (frameLength - 1))
                .roundToInt()
                .coerceIn(0, NORMALIZED_MAX)
        }

        fun identity(): ModelCoordinateMapper = ModelCoordinateMapper(1f, null)
    }
}
