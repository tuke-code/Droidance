// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.device.tools.observe

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Typeface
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
        val drawCoordinateRuler: Boolean = true,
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
            val rendered = if (config.drawCoordinateRuler) {
                drawCoordinateRuler(scaled, config.lastTapNormalized).also { if (it !== scaled) scaled.recycle() }
            } else scaled
            val output = ByteArrayOutputStream(65536)
            // Limit unusually dense frames without changing the coordinate transform.
            // Leave sparse text at its original quality and retain the native source for crops.
            try {
                val quality = config.jpegQuality.coerceIn(1, 100)
                check(rendered.compress(Bitmap.CompressFormat.JPEG, quality, output))
                if (output.size() > 225_000 && quality > 54) {
                    val reduced = (quality * 225_000L / output.size()).toInt().coerceIn(54, quality - 1)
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
     * Wraps a scaled UI screenshot or crop in an external 0..1000 coordinate ruler border so pure-VLM
     * models can read x,y directly off all four edges without occluding any UI pixels. When
     * [lastTapNormalized] is supplied on a same-page post-action frame, also draws a crisp hollow
     * red crosshair at the exact landing coordinate for single-frame visual calibration.
     */
    fun drawCoordinateRuler(source: Bitmap, lastTapNormalized: Pair<Int, Int>? = null): Bitmap {
        val w = source.width
        val h = source.height
        if (w < 32 || h < 32) return source
        val marginX = 36
        val marginY = 26
        val out = Bitmap.createBitmap(w + marginX * 2, h + marginY * 2, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.rgb(22, 26, 34))
        canvas.drawBitmap(source, marginX.toFloat(), marginY.toFloat(), null)

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.rgb(123, 140, 168)
            strokeWidth = 1f
        }
        canvas.drawRect(
            marginX - 0.5f, marginY - 0.5f,
            marginX + w + 0.5f, marginY + h + 0.5f,
            borderPaint
        )

        // Subtle dashed 100-unit alignment hairlines inside the screenshot so mid-screen controls trace cleanly to edge labels.
        val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.argb(46, 235, 70, 40)
            strokeWidth = 1f
            pathEffect = DashPathEffect(floatArrayOf(4f, 10f), 0f)
        }
        val inwardTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.argb(120, 60, 150, 255)
            strokeWidth = 1.2f
        }
        val majorTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(255, 224, 122)
            strokeWidth = 2f
        }
        val midTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(140, 200, 255)
            strokeWidth = 1.5f
        }
        val minorTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(100, 116, 139)
            strokeWidth = 1f
        }
        val majorTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(255, 243, 184)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        val midTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(168, 216, 255)
            textSize = 11f
            typeface = Typeface.DEFAULT
            textAlign = Paint.Align.CENTER
        }
        val cornerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(148, 163, 184)
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }

        val xLabelStep = if (w >= 360) 100 else 200
        val labelY50 = h >= 500
        val yMinorTicks = h >= 600
        val majorBaselineOffset = -(majorTextPaint.descent() + majorTextPaint.ascent()) / 2f
        val midBaselineOffset = -(midTextPaint.descent() + midTextPaint.ascent()) / 2f

        for (v in 100..900 step 100) {
            val px = marginX + v * (w - 1) / 1000f
            val py = marginY + v * (h - 1) / 1000f
            canvas.drawLine(px, marginY.toFloat(), px, (marginY + h - 1).toFloat(), gridPaint)
            canvas.drawLine(marginX.toFloat(), py, (marginX + w - 1).toFloat(), py, gridPaint)
        }

        for (v in 0..1000 step 25) {
            val px = marginX + v * (w - 1) / 1000f
            val py = marginY + v * (h - 1) / 1000f
            when {
                v % 100 == 0 -> {
                    canvas.drawLine(px, (marginY - 7).toFloat(), px, marginY.toFloat(), majorTickPaint)
                    canvas.drawLine(px, (marginY + h).toFloat(), px, (marginY + h + 7).toFloat(), majorTickPaint)
                    canvas.drawLine((marginX - 7).toFloat(), py, marginX.toFloat(), py, majorTickPaint)
                    canvas.drawLine((marginX + w).toFloat(), py, (marginX + w + 7).toFloat(), py, majorTickPaint)
                    if (v in 100..900) {
                        val label = v.toString()
                        if (v % xLabelStep == 0) {
                            canvas.drawText(label, px, (marginY - 9).toFloat(), majorTextPaint)
                            canvas.drawText(label, px, (marginY + h + 20).toFloat(), majorTextPaint)
                        }
                        canvas.drawText(label, (marginX - 21).toFloat(), py + majorBaselineOffset, majorTextPaint)
                        canvas.drawText(label, (marginX + w + 21).toFloat(), py + majorBaselineOffset, majorTextPaint)
                    }
                }
                v % 50 == 0 -> {
                    canvas.drawLine(px, (marginY - 4).toFloat(), px, marginY.toFloat(), midTickPaint)
                    canvas.drawLine(px, (marginY + h).toFloat(), px, (marginY + h + 4).toFloat(), midTickPaint)
                    canvas.drawLine((marginX - 5).toFloat(), py, marginX.toFloat(), py, midTickPaint)
                    canvas.drawLine((marginX + w).toFloat(), py, (marginX + w + 5).toFloat(), py, midTickPaint)
                    canvas.drawLine(marginX.toFloat(), py, (marginX + 8).toFloat(), py, inwardTickPaint)
                    canvas.drawLine((marginX + w - 8).toFloat(), py, (marginX + w).toFloat(), py, inwardTickPaint)
                    if (labelY50) {
                        val label = v.toString()
                        canvas.drawText(label, (marginX - 20).toFloat(), py + midBaselineOffset, midTextPaint)
                        canvas.drawText(label, (marginX + w + 20).toFloat(), py + midBaselineOffset, midTextPaint)
                    }
                }
                yMinorTicks -> {
                    canvas.drawLine((marginX - 3).toFloat(), py, marginX.toFloat(), py, minorTickPaint)
                    canvas.drawLine((marginX + w).toFloat(), py, (marginX + w + 3).toFloat(), py, minorTickPaint)
                }
            }
        }
        canvas.drawText("0", (marginX / 2).toFloat(), (marginY / 2 + 4).toFloat(), cornerTextPaint)
        canvas.drawText("1000", (marginX + w + marginX / 2).toFloat(), (marginY + h + marginY / 2 + 4).toFloat(), cornerTextPaint)
        lastTapNormalized?.let { (rawX, rawY) ->
            val cx = marginX + rawX.coerceIn(0, 1000) * (w - 1) / 1000f
            val cy = marginY + rawY.coerceIn(0, 1000) * (h - 1) / 1000f
            val ringRadius = (minOf(w, h) * 0.019f).coerceIn(8f, 13f)
            val armInner = ringRadius + 2f
            val armOuter = ringRadius + 9f
            val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = Color.WHITE
                strokeWidth = 4.5f
                strokeCap = Paint.Cap.ROUND
            }
            val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = Color.rgb(235, 32, 48)
                strokeWidth = 2.2f
                strokeCap = Paint.Cap.ROUND
            }
            listOf(haloPaint, corePaint).forEach { paint ->
                canvas.drawCircle(cx, cy, ringRadius, paint)
                canvas.drawLine(cx - armOuter, cy, cx - armInner, cy, paint)
                canvas.drawLine(cx + armInner, cy, cx + armOuter, cy, paint)
                canvas.drawLine(cx, cy - armOuter, cx, cy - armInner, paint)
                canvas.drawLine(cx, cy + armInner, cx, cy + armOuter, paint)
            }
            // Matching red alignment notches on the outer ruler edges for instant x/y sighting.
            val edgeNotchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = Color.rgb(255, 64, 80)
                strokeWidth = 2.4f
            }
            canvas.drawLine(cx, (marginY - 6).toFloat(), cx, (marginY + 3).toFloat(), edgeNotchPaint)
            canvas.drawLine(cx, (marginY + h - 3).toFloat(), cx, (marginY + h + 6).toFloat(), edgeNotchPaint)
            canvas.drawLine((marginX - 6).toFloat(), cy, (marginX + 3).toFloat(), cy, edgeNotchPaint)
            canvas.drawLine((marginX + w - 3).toFloat(), cy, (marginX + w + 6).toFloat(), cy, edgeNotchPaint)
        }
        return out
    }
}
