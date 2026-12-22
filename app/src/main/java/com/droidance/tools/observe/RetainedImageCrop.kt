// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.tools.observe

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.droidance.core.agent.tools.ToolProtocolResult
import java.io.ByteArrayOutputStream
import kotlinx.serialization.json.*

/** A pure image transform. No device reads, coordinate lease or freshness are produced. */
object RetainedImageCrop {
    class InvalidArgument(parameter: String, reason: String) : IllegalArgumentException("$parameter: $reason") {
        val result = ToolProtocolResult.invalidArgument(parameter, reason)
    }

    data class Image(
        val bytes: ByteArray,
        val width: Int,
        val height: Int,
        val sourceRegion: com.droidance.core.agent.event.ImageSourceRegion,
        val modelJpegBytes: ByteArray? = null
    )

    fun crop(
        arguments: String,
        original: ByteArray,
        coordinateSpaceSize: Pair<Int, Int>? = null
    ): Image {
        val args = Json.parseToJsonElement(arguments).jsonObject
        fun bound(name: String, max: Int? = null) = (args[name] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
            ?.also {
                if (it < 0 || (max != null && it > max)) throw InvalidArgument(name, "outside_image_bounds")
            } ?: throw InvalidArgument(name, "expected_integer")
        val left = bound("left", coordinateSpaceSize?.first)
        val top = bound("top", coordinateSpaceSize?.second)
        val right = bound("right", coordinateSpaceSize?.first)
        val bottom = bound("bottom", coordinateSpaceSize?.second)
        if (right <= left) throw InvalidArgument("right", "must_exceed_left")
        if (bottom <= top) throw InvalidArgument("bottom", "must_exceed_top")
        val zoom = args["zoom"]?.let {
            (it as? JsonPrimitive)?.takeIf { primitive -> !primitive.isString }?.doubleOrNull
                ?.also { value -> if (value !in 1.0..4.0) throw InvalidArgument("zoom", "outside_1_4") }
                ?: throw InvalidArgument("zoom", "expected_number")
        } ?: 2.0
        val bitmap = BitmapFactory.decodeByteArray(original, 0, original.size) ?: error("CROP_SOURCE_DECODE_FAILED")
        try {
            val spaceW = (coordinateSpaceSize?.first ?: bitmap.width).coerceAtLeast(1)
            val spaceH = (coordinateSpaceSize?.second ?: bitmap.height).coerceAtLeast(1)
            if (right > spaceW) throw InvalidArgument("right", "outside_image_bounds")
            if (bottom > spaceH) throw InvalidArgument("bottom", "outside_image_bounds")
            val x = (left.toLong() * bitmap.width / spaceW).toInt().coerceIn(0, bitmap.width - 1)
            val y = (top.toLong() * bitmap.height / spaceH).toInt().coerceIn(0, bitmap.height - 1)
            val width = ((right.toLong() * bitmap.width / spaceW).toInt() - x).coerceIn(1, bitmap.width - x)
            val height = ((bottom.toLong() * bitmap.height / spaceH).toInt() - y).coerceIn(1, bitmap.height - y)
            val cropped = Bitmap.createBitmap(bitmap, x, y, width, height)
            val zoomed = Bitmap.createScaledBitmap(cropped,
                (width * zoom).toInt().coerceAtLeast(1), (height * zoom).toInt().coerceAtLeast(1), true)
            try {
                val output = ByteArrayOutputStream()
                zoomed.compress(Bitmap.CompressFormat.PNG, 100, output)
                val retained = output.toByteArray()
                // Both encodings use exactly the same pixels for the coordinate transform.
                // Keep small PNGs as-is and retain every original losslessly for later reads.
                val modelJpeg = if (retained.size > 100_000) {
                    output.reset()
                    if (zoomed.compress(Bitmap.CompressFormat.JPEG, 85, output) && output.size() < retained.size)
                        output.toByteArray() else null
                } else null
                return Image(retained, zoomed.width, zoomed.height,
                    com.droidance.core.agent.event.ImageSourceRegion(x, y, width, height, bitmap.width, bitmap.height),
                    modelJpeg)
            } finally { if (zoomed !== cropped) zoomed.recycle(); cropped.recycle() }
        } finally { bitmap.recycle() }
    }
}
