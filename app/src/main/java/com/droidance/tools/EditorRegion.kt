// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.tools

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.droidance.core.agent.tools.ModelCoordinateMapper.Bounds
import com.droidance.core.agent.tools.ModelCoordinateMapper.Point
import com.droidance.runtime.LocalVisionClient
import java.io.ByteArrayOutputStream
import kotlin.math.abs

internal object EditorRegion {
    fun samples(p: Point, box: Bounds?, size: Pair<Int, Int>): List<Pair<Int, Int>> {
        val w = (box?.width ?: (size.first / 5)).coerceIn(1, maxOf(1, size.first / 3))
        val h = (box?.height ?: (size.second / 28)).coerceIn(1, maxOf(1, size.second / 20))
        return (-4..4).flatMap { row -> (-12..12).map { col ->
            (p.x + col * w / 24).coerceIn(0, size.first - 1) to
                (p.y + row * h / 8).coerceIn(0, size.second - 1)
        } }
    }

    fun read(bytes: ByteArray, points: List<Pair<Int, Int>>, size: Pair<Int, Int>): IntArray? {
        val image = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        return try {
            if (image.width != size.first || image.height != size.second) null
            else IntArray(points.size) { image.getPixel(points[it].first, points[it].second) }
        } finally { image.recycle() }
    }

    fun responded(before: IntArray, after: IntArray): Boolean {
        var changed = 0
        for (i in before.indices) {
            if ((0..16 step 8).any { shift ->
                abs(((before[i] shr shift) and 255) - ((after[i] shr shift) and 255)) >= 32
            } && ++changed >= 2) return true
        }
        return false
    }

    suspend fun containsValue(bytes: ByteArray, p: Point, text: String, timeoutMs: Long): Boolean {
        val image = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return false
        val encoded = try {
            if (p.x !in 0 until image.width || p.y !in 0 until image.height) return false
            val x = maxOf(0, p.x - image.width / 6)
            val y = maxOf(0, p.y - image.height / 40)
            val crop = Bitmap.createBitmap(image, x, y,
                minOf(image.width, p.x + image.width / 6) - x, minOf(image.height, p.y + image.height / 40) - y)
            try {
                ByteArrayOutputStream().use {
                    if (!crop.compress(Bitmap.CompressFormat.PNG, 100, it)) return false
                    it.toByteArray()
                }
            } finally { if (crop !== image) crop.recycle() }
        } finally { image.recycle() }
        return LocalVisionClient.read(encoded, timeoutMs).singleOrNull()?.first == text && text.length < 32
    }
}
