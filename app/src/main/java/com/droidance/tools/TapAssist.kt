// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.tools

import android.graphics.Bitmap
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.util.Base64
import com.droidance.core.agent.tools.ModelCoordinateMapper
import com.droidance.core.agent.tools.ObservationEnvelope
import com.droidance.core.agent.tools.TapDetail
import java.io.ByteArrayOutputStream
import kotlin.math.abs

/** Turn-local inspection only. A candidate can never change the point sent to input. */
internal class TapAssist {
    private data class Request(
        val execution: String, val backend: String, val display: Int, val rotation: Int, val component: String?,
        val size: Pair<Int, Int>, val sequence: Long, val x: Int, val y: Int
    )

    private var pending: Request? = null
    private var remaining = 2

    fun request(frame: ObservationEnvelope, x: Int, y: Int): Boolean {
        val size = frame.physicalFrameSize ?: return false
        if (remaining == 0 || !eligible(frame, size, x, y)) return false
        pending = Request(frame.executionId, frame.backendSessionId, frame.displayId,
            frame.rotationDegrees, frame.foregroundComponent, size, frame.sequence, x, y)
        return true
    }

    private fun eligible(frame: ObservationEnvelope, size: Pair<Int, Int>, x: Int, y: Int) =
        frame.nativeImagePng != null && frame.frameOrigin == (0 to 0) && frame.frameScale <= 1f &&
            frame.frameSize != null && minOf(size.first, size.second) in 320..2560 &&
            x in 0 until size.first && y in 0 until size.second

    // Never retain a bitmap or reuse a suggestion across captures. Re-detect on the new clean frame.
    fun consume(frame: ObservationEnvelope, sequence: Long): TapDetail? {
        val r = pending ?: return null
        pending = null
        val size = r.size
        if (sequence != r.sequence || frame.sequence <= sequence || frame.executionId != r.execution ||
            frame.backendSessionId != r.backend || frame.displayId != r.display || frame.rotationDegrees != r.rotation ||
            frame.foregroundComponent != r.component || frame.physicalFrameSize != size || !eligible(frame, size, r.x, r.y)) return null
        val model = frame.frameSize ?: return null
        fun point(x: Int, y: Int): String {
            val (px, py) = ModelCoordinateMapper.tapPoint(x, y, size, model)
            return "($px,$py)"
        }
        return region(frame, size, r.x, r.y) { image, bounds ->
            val label = labelAboveGap(image, r.x - bounds.left, r.y - bounds.top, minOf(size.first, size.second))
            val facts = buildString {
                append("point=${point(r.x, r.y)}")
                append(" detail_bounds=${point(bounds.left, bounds.top)}..${point(bounds.right - 1, bounds.bottom - 1)}")
                if (label != null) append(" possible_label_center=${point(bounds.left + label.first, bounds.top + label.second)}")
            }
            val width = image.width.coerceIn(480, 672)
            val scaled = Bitmap.createScaledBitmap(image, width, (image.height * width / image.width).coerceAtLeast(1), true)
            try {
                val out = ByteArrayOutputStream()
                if (!scaled.compress(Bitmap.CompressFormat.JPEG, 86, out) || out.size() > 96 * 1024) return@region null
                TapDetail(facts, Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))
            } finally {
                if (scaled !== image) scaled.recycle()
            }
        }?.also { remaining-- }
    }

    @Suppress("DEPRECATION")
    private fun <T> region(frame: ObservationEnvelope, size: Pair<Int, Int>, x: Int, y: Int,
                           inspect: (Bitmap, Rect) -> T?): T? {
        val bytes = frame.nativeImagePng ?: return null
        val unit = minOf(size.first, size.second)
        val w = minOf(960, unit * 64 / 100)
        val h = minOf(512, unit * 34 / 100)
        val left = (x - w / 2).coerceIn(0, size.first - w)
        val top = (y - h * 2 / 3).coerceIn(0, size.second - h)
        val bounds = Rect(left, top, left + w, top + h)
        return try {
            val decoder = BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false) ?: return null
            val image = try {
                if (decoder.width != size.first || decoder.height != size.second) return null
                decoder.decodeRegion(bounds, null) ?: return null
            } finally { decoder.recycle() }
            try { inspect(image, bounds) } finally { image.recycle() }
        } catch (_: Exception) {
            null // Optional evidence must not change delivery on decode failure.
        }
    }

    // Conservative geometry: a neutral, empty gap directly under a wide, solid colored band
    // containing a compact centered group of contrasting strokes. This does not read the label.
    private fun labelAboveGap(image: Bitmap, x: Int, y: Int, unit: Int): Pair<Int, Int>? {
        val w = image.width
        val half = unit / 13
        val pad = unit / 100
        if (x !in half until w - half || y !in pad until image.height - pad) return null
        val pixels = IntArray(w * image.height)
        image.getPixels(pixels, 0, w, 0, 0, w, image.height)
        fun pixel(i: Int, j: Int) = pixels[j * w + i]
        fun red(c: Int) = (c shr 16) and 255
        fun green(c: Int) = (c shr 8) and 255
        fun blue(c: Int) = c and 255
        fun spread(c: Int) = maxOf(red(c), green(c), blue(c)) - minOf(red(c), green(c), blue(c))
        fun distance(a: Int, b: Int) = maxOf(abs(red(a) - red(b)), abs(green(a) - green(b)), abs(blue(a) - blue(b)))
        val gap = pixel(x, y)
        if (spread(gap) > 24) return null
        for (j in y - pad..y + pad step 2) for (i in x - 2 * pad..x + 2 * pad step 2)
            if (distance(pixel(i, j), gap) > 28) return null
        fun band(j: Int): Boolean {
            val left = pixel(x - half, j)
            return spread(left) > 72 && distance(left, pixel(x + half, j)) < 58
        }
        val bottom = (y - pad downTo maxOf(1, y - unit / 16)).firstOrNull(::band) ?: return null
        var top = bottom
        while (top > 0 && band(top - 1)) top--
        val height = bottom - top + 1
        if (top == 0 || height !in unit / 20..unit / 7) return null
        val line = bottom - height / 8
        val fill = pixel(x, line)
        if (spread(fill) < 72 || distance(fill, gap) < 95) return null
        var left = x
        var right = x
        while (left > 0 && distance(fill, pixel(left - 1, line)) < 65) left--
        while (right < w - 1 && distance(fill, pixel(right + 1, line)) < 65) right++
        val width = right - left + 1
        if (left == 0 || right == w - 1 || width < 2 * height || abs(left + right - 2 * x) > height) return null
        val ink = Rect()
        var count = 0
        for (j in top + height / 6..bottom - height / 6) for (i in left + width / 8..right - width / 8) {
            if (distance(pixel(i, j), fill) > 112) {
                ink.union(i, j, i + 1, j + 1)
                count++
            }
        }
        if (count < height * height / 50 || ink.width() !in height / 4..width * 2 / 3 ||
            ink.height() !in height / 6..height * 2 / 3 || abs(ink.centerY() - (top + bottom) / 2) > height / 8 ||
            abs(ink.centerX() - (left + right) / 2) > height / 4) return null
        return ink.centerX() to ink.centerY()
    }
}
