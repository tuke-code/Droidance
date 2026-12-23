// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.agent

/**
 * Downsampled luminance of one frame. The 64-bit visual fingerprint identifies an approximate
 * viewport; it cannot see a localized content change such as a digit appearing in a display.
 * This signature measures how much of the frame changed so a visible effect is not mistaken
 * for a stationary repeat.
 */
class ScreenChangeSignature(val width: Int, val height: Int, private val luminance: ByteArray) {
    init {
        require(width > 0 && height > 0 && luminance.size == width * height)
    }

    /** Check every sample near a tap independently of motion elsewhere in the viewport. */
    fun unchangedAround(other: ScreenChangeSignature, x: Int, y: Int, radius: Int, delta: Int): Boolean {
        if (width != other.width || height != other.height || x !in 0..1000 || y !in 0..1000) return false
        fun range(center: Int, size: Int) =
            (center - radius).coerceAtLeast(0) * (size-1) / 1000..
                ((center + radius).coerceAtMost(1000) * (size-1) + 999) / 1000
        for (row in range(y, height)) for (column in range(x, width)) {
            val i = row * width + column
            if (kotlin.math.abs((luminance[i].toInt() and 255) -
                    (other.luminance[i].toInt() and 255)) > delta) return false
        }
        return true
    }

    /**
     * Require a consistent boundary between the two taps in both frames. A single high-contrast
     * sample (a glyph, noise or caret) is insufficient. Coordinates are normalized to 0..1000.
     */
    internal fun crossesStableEdge(other: ScreenChangeSignature, x: Int, y: Int, nextX: Int, nextY: Int,
                                   delta: Int): Boolean {
        if (width != other.width || height != other.height ||
            x !in 0..1000 || y !in 0..1000 || nextX !in 0..1000 || nextY !in 0..1000) return false
        fun cell(value: Int, size: Int) = (value * (size - 1) + 500) / 1000
        val x0 = cell(x, width)
        val x1 = cell(nextX, width)
        val y0 = cell(y, height)
        val y1 = cell(nextY, height)
        val dx = kotlin.math.abs(x1 - x0)
        val dy = kotlin.math.abs(y1 - y0)
        if (maxOf(dx, dy) < 2) return false
        val vertical = dy >= dx
        val contrast = maxOf(48, 2 * delta)
        var support = 0
        for (offset in -3..3) {
            val ox = if (vertical) offset else 0
            val oy = if (vertical) 0 else offset
            if (x0 + ox !in 0 until width || x1 + ox !in 0 until width ||
                y0 + oy !in 0 until height || y1 + oy !in 0 until height) continue
            val first = (y0 + oy) * width + x0 + ox
            val last = (y1 + oy) * width + x1 + ox
            fun difference(samples: ByteArray) = (samples[last].toInt() and 255) - (samples[first].toInt() and 255)
            val before = difference(luminance)
            val after = difference(other.luminance)
            if (before >= contrast && after >= contrast) support++
            if (before <= -contrast && after <= -contrast) support--
        }
        return kotlin.math.abs(support) >= 5
    }

    /** Fraction of samples whose luminance moved by more than [channelDelta]; null for another geometry. */
    fun changedFraction(other: ScreenChangeSignature, channelDelta: Int): Double? {
        if (other.width != width || other.height != height) return null
        var changed = 0
        for (index in luminance.indices) {
            val delta = (luminance[index].toInt() and 0xff) - (other.luminance[index].toInt() and 0xff)
            if (kotlin.math.abs(delta) > channelDelta) changed++
        }
        return changed.toDouble() / luminance.size
    }

    /**
     * Lines along one axis whose samples inside the band [crossStart, crossEnd] changed by more
     * than [stillDelta] on average. Content outside the band, such as a blinking caret in another
     * field, is not counted. Null for another geometry or an empty band.
     */
    fun changedLinesInBand(after: ScreenChangeSignature, vertical: Boolean, crossStart: Int, crossEnd: Int,
                           stillDelta: Double, alongStart: Int = 0,
                           alongEnd: Int = (if (vertical) height else width) - 1): Int? {
        if (after.width != width || after.height != height) return null
        val alongSize = if (vertical) height else width
        val crossSize = if (vertical) width else height
        val cross = crossStart.coerceIn(0, crossSize - 1)..crossEnd.coerceIn(0, crossSize - 1)
        if (cross.isEmpty()) return null
        fun at(frame: ByteArray, a: Int, c: Int) = frame[if (vertical) a * width + c else c * width + a].toInt() and 0xff
        return (alongStart.coerceIn(0, alongSize - 1)..alongEnd.coerceIn(0, alongSize - 1)).count { a ->
            cross.sumOf { c -> kotlin.math.abs(at(after.luminance, a, c) - at(luminance, a, c)) }.toDouble() /
                (cross.last - cross.first + 1) > stillDelta
        }
    }
}
