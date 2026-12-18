// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.tools.observe

import com.droidance.tools.observe.*

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import kotlinx.serialization.json.*

/** A pure image transform. No device reads, coordinate lease or freshness are produced. */
object RetainedImageCrop {
    data class Image(val bytes: ByteArray, val width: Int, val height: Int,
                     val sourceRegion: com.droidance.core.agent.event.ImageSourceRegion)

    fun crop(
        arguments: String,
        original: ByteArray,
        coordinateSpaceSize: Pair<Int, Int>? = null
    ): Image {
        val args = Json.parseToJsonElement(arguments).jsonObject
        fun bound(name: String, max: Int? = null) = (args[name] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
            ?.also {
                require(it >= 0 && (max == null || it <= max)) { "CROP_BOUND_OUT_OF_RANGE:$name" }
            } ?: error("CROP_INTEGER_REQUIRED:$name")
        val left = bound("left", coordinateSpaceSize?.first)
        val top = bound("top", coordinateSpaceSize?.second)
        val right = bound("right", coordinateSpaceSize?.first)
        val bottom = bound("bottom", coordinateSpaceSize?.second)
        require(right > left && bottom > top) { "CROP_EMPTY_REGION" }
        val zoom = args["zoom"]?.let {
            (it as? JsonPrimitive)?.takeIf { primitive -> !primitive.isString }?.doubleOrNull
                ?.also { value -> require(value.isFinite() && value in 1.0..4.0) { "CROP_ZOOM_OUT_OF_RANGE" } }
                ?: error("CROP_NUMBER_REQUIRED:zoom")
        } ?: 2.0
        val bitmap = BitmapFactory.decodeByteArray(original, 0, original.size) ?: error("CROP_SOURCE_DECODE_FAILED")
        try {
            val spaceW = (coordinateSpaceSize?.first ?: bitmap.width).coerceAtLeast(1)
            val spaceH = (coordinateSpaceSize?.second ?: bitmap.height).coerceAtLeast(1)
            require(right <= spaceW) { "CROP_BOUND_OUT_OF_RANGE:right" }
            require(bottom <= spaceH) { "CROP_BOUND_OUT_OF_RANGE:bottom" }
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
                return Image(output.toByteArray(), zoomed.width, zoomed.height,
                    com.droidance.core.agent.event.ImageSourceRegion(x, y, width, height, bitmap.width, bitmap.height))
            } finally { if (zoomed !== cropped) zoomed.recycle(); cropped.recycle() }
        } finally { bitmap.recycle() }
    }
}
