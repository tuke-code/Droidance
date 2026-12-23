// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.device.tools.observe

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Base64
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

object VisionFrameScaler {
    data class Config(
        val maxLongEdge: Int,
        val maxPixels: Int,
        val jpegQuality: Int,
        val lastTapNormalized: Pair<Int, Int>? = null
    )

    data class ScaledFrame(
        val base64Jpeg: String,
        val width: Int,
        val height: Int,
        val scale: Float,
        val physicalWidth: Int,
        val physicalHeight: Int,
        val byteCount: Int,
        val jpegBytes: ByteArray? = null
    ) {
        val modelSize: Pair<Int, Int> get() = width to height
        val physicalSize: Pair<Int, Int> get() = physicalWidth to physicalHeight

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ScaledFrame) return false
            return base64Jpeg == other.base64Jpeg &&
                width == other.width &&
                height == other.height &&
                scale == other.scale &&
                physicalWidth == other.physicalWidth &&
                physicalHeight == other.physicalHeight &&
                byteCount == other.byteCount
        }

        override fun hashCode(): Int {
            var result = base64Jpeg.hashCode()
            result = 31 * result + width
            result = 31 * result + height
            result = 31 * result + scale.hashCode()
            result = 31 * result + physicalWidth
            result = 31 * result + physicalHeight
            result = 31 * result + byteCount
            return result
        }
    }

    fun scale(bytes: ByteArray, config: Config): ScaledFrame? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val physicalWidth = bounds.outWidth
            val physicalHeight = bounds.outHeight
            if (physicalWidth <= 0 || physicalHeight <= 0) return null
            val scale = computeScale(physicalWidth, physicalHeight, config)
            val (targetWidth, targetHeight) = targetSize(physicalWidth, physicalHeight, scale)
            val decodeOptions = BitmapFactory.Options().apply {
                inSampleSize = computeInSampleSize(physicalWidth, physicalHeight, targetWidth, targetHeight)
            }
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions) ?: return null
            val scaled = if (decoded.width == targetWidth && decoded.height == targetHeight) {
                decoded
            } else {
                Bitmap.createScaledBitmap(decoded, targetWidth, targetHeight, true).also {
                    decoded.recycle()
                }
            }
            val rendered = config.lastTapNormalized?.let { tap ->
                drawTapCrosshair(scaled, tap).also { if (it !== scaled) scaled.recycle() }
            } ?: scaled
            val output = ByteArrayOutputStream(65536)
            // Keep upload payload compact without changing the coordinate transform;
            // native originals are always retained losslessly for crop and tap_detail.
            try {
                val quality = config.jpegQuality.coerceIn(1, 100)
                check(rendered.compress(Bitmap.CompressFormat.JPEG, quality, output))
                if (output.size() > 200_000 && quality > 54) {
                    val reduced = (quality * 200_000L / output.size()).toInt().coerceIn(54, quality - 1)
                    output.reset()
                    check(rendered.compress(Bitmap.CompressFormat.JPEG, reduced, output))
                }
            } finally { rendered.recycle() }
            val jpeg = output.toByteArray()
            ScaledFrame(
                base64Jpeg = Base64.encodeToString(jpeg, Base64.NO_WRAP),
                width = targetWidth,
                height = targetHeight,
                scale = scale,
                physicalWidth = physicalWidth,
                physicalHeight = physicalHeight,
                byteCount = jpeg.size,
                jpegBytes = jpeg
            )
        } catch (_: Exception) {
            null
        }
    }

    /** Largest power-of-two subsampling factor that never undershoots the target dimensions. */
    fun computeInSampleSize(physicalWidth: Int, physicalHeight: Int, targetWidth: Int, targetHeight: Int): Int {
        if (physicalWidth <= 0 || physicalHeight <= 0 || targetWidth <= 0 || targetHeight <= 0) return 1
        var sampleSize = 1
        while (physicalWidth / (sampleSize * 2) >= targetWidth &&
            physicalHeight / (sampleSize * 2) >= targetHeight) {
            sampleSize *= 2
        }
        return sampleSize
    }

    fun computeScale(width: Int, height: Int, config: Config): Float {
        if (width <= 0 || height <= 0) return 1f
        if (config.maxLongEdge <= 0 || config.maxPixels <= 0) return 1f
        val longEdge = max(width, height).toDouble()
        val pixels = width.toDouble() * height.toDouble()
        val longEdgeScale = config.maxLongEdge.toDouble() / longEdge
        val pixelScale = sqrt(config.maxPixels.toDouble() / pixels)
        return minOf(1.0, longEdgeScale, pixelScale).coerceAtLeast(0.01).toFloat()
    }

    fun targetSize(width: Int, height: Int, scale: Float): Pair<Int, Int> {
        val effectiveScale = scale.takeIf { it > 0f } ?: 1f
        return max(1, (width * effectiveScale).roundToInt()) to
            max(1, (height * effectiveScale).roundToInt())
    }

    /**
     * Draws a crisp hollow white-halo red crosshair directly on the full-bleed screenshot
     * at the normalized landing coordinate (0..1000) without adding any outer border or
     * altering the image dimensions.
     */
    fun drawTapCrosshair(source: Bitmap, tapNormalized: Pair<Int, Int>): Bitmap {
        val w = source.width
        val h = source.height
        if (w < 16 || h < 16) return source
        val out = source.copy(Bitmap.Config.ARGB_8888, true) ?: return source
        val canvas = Canvas(out)
        val cx = (tapNormalized.first.coerceIn(0, 1000) * (w - 1) / 1000f).coerceIn(0f, (w - 1).toFloat())
        val cy = (tapNormalized.second.coerceIn(0, 1000) * (h - 1) / 1000f).coerceIn(0f, (h - 1).toFloat())
        val shortEdge = minOf(w, h).toFloat()
        val ringRadius = (shortEdge * 0.018f).coerceIn(10f, 22f)
        val armInner = ringRadius + (shortEdge * 0.004f).coerceIn(2f, 5f)
        val armOuter = ringRadius + (shortEdge * 0.016f).coerceIn(9f, 18f)
        val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.WHITE
            strokeWidth = (shortEdge * 0.007f).coerceIn(4.5f, 8f)
            strokeCap = Paint.Cap.ROUND
        }
        val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.rgb(235, 32, 48)
            strokeWidth = (shortEdge * 0.0035f).coerceIn(2.2f, 4f)
            strokeCap = Paint.Cap.ROUND
        }
        listOf(haloPaint, corePaint).forEach { paint ->
            canvas.drawCircle(cx, cy, ringRadius, paint)
            canvas.drawLine(cx - armOuter, cy, cx - armInner, cy, paint)
            canvas.drawLine(cx + armInner, cy, cx + armOuter, cy, paint)
            canvas.drawLine(cx, cy - armOuter, cx, cy - armInner, paint)
            canvas.drawLine(cx, cy + armInner, cx, cy + armOuter, paint)
        }
        return out
    }
}
