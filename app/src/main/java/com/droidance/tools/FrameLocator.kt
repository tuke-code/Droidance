// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.tools

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.util.Base64
import com.droidance.core.agent.tools.FrameTargets
import com.droidance.core.agent.tools.ModelCoordinateMapper.Point
import com.droidance.runtime.LocalVisionClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.roundToInt

internal object FrameLocator {
    suspend fun locate(bytes: ByteArray, miss: Pair<Int, Int>?, timeoutMs: Long): FrameTargets? =
        withContext(Dispatchers.Default) {
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@withContext null
            try {
                val w = bitmap.width
                val h = bitmap.height
                val id = java.util.UUID.randomUUID().toString().take(8)
                val reading = async { LocalVisionClient.read(bytes, timeoutMs) }
                val icons = isolatedShapes(bitmap)
                val labels = reading.await().filter { (text, box) ->
                    text.isNotBlank() && text.length <= 12 && box.width() in 5..w/2 &&
                        box.height() in 7..h/8 && Rect(0,0,w,h).contains(box)
                }
                val shapes = icons.map { box ->
                    val label = labels.firstOrNull { (_, bounds) ->
                        box.contains(bounds.centerX(), bounds.centerY()) && bounds.width() <= box.width() + 4
                    }
                    label?.first.orEmpty() to box
                }
                val candidates = shapes + labels.filter { (_, bounds) ->
                    icons.none { it.contains(bounds.centerX(), bounds.centerY()) }
                }
                fun priority(r: Rect): Int {
                    if (miss != null) return abs(r.centerX() - miss.first * w / 1000) +
                        abs(r.centerY() - miss.second * h / 1000)
                    return minOf(r.top, h - r.bottom, minOf(r.left, w - r.right) * 3) +
                        (if (r in icons) 0 else 64)
                }
                // Repeated rows of identical icons should not crowd out the rest of the view.
                val byCell = mutableMapOf<Pair<Int, Int>, Int>()
                val selected = candidates.sortedBy { priority(it.second) }.filter { (_, box) ->
                    val cell = box.centerX()*4/w to box.centerY()*5/h
                    val count = byCell.getOrDefault(cell, 0)
                    byCell[cell] = count + 1
                    count < (if (miss != null) 4 else 2)
                }.take(if (miss != null) 8 else 10)
                val points = linkedMapOf<String, Point>()
                val description = selected.mapIndexed { index, (label, box) ->
                    val key = "v$id.$index"
                    val x = (box.exactCenterX() * 1000 / w).roundToInt()
                    val y = (box.exactCenterY() * 1000 / h).roundToInt()
                    points[key] = Point(x, y)
                    val caption = if (label.isBlank()) "*" else JsonPrimitive(label).toString()
                    "$key=$caption@$x,$y"
                }.joinToString(" ")
                FrameTargets(points, description, miss?.let { detail(bitmap, it, "zoom-$id") })
            } finally { bitmap.recycle() }
        }

    private fun detail(frame: Bitmap, miss: Pair<Int, Int>, ref: String): FrameTargets.Detail {
        val w = frame.width
        val h = frame.height
        val cw = minOf(256, w)
        val ch = minOf(180, h)
        val left = (miss.first*w/1000 - cw/2).coerceIn(0, w-cw)
        val top = (miss.second*h/1000 - ch/2).coerceIn(0, h-ch)
        val crop = Bitmap.createBitmap(frame, left, top, cw, ch)
        val zoom = Bitmap.createScaledBitmap(crop, cw*2, ch*2, true)
        val bytes = ByteArrayOutputStream()
        try { check(zoom.compress(Bitmap.CompressFormat.JPEG, 90, bytes)) }
        finally { zoom.recycle(); if (crop !== frame) crop.recycle() }
        return FrameTargets.Detail(ref, Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP),
            left, top, cw, ch, w, h)
    }

    // Isolated compact contours are geometric candidates, never inferred actions or labels.
    private fun isolatedShapes(bitmap: Bitmap): List<Rect> {
        val w = bitmap.width
        val h = bitmap.height
        if (w*h > 2_000_000) return emptyList()
        val px = IntArray(w*h)
        bitmap.getPixels(px, 0, w, 0, 0, w, h)
        for (i in px.indices) {
            val c = px[i]
            px[i] = ((c shr 16 and 255) + 2*(c shr 8 and 255) + (c and 255))/4
        }
        val mask = BooleanArray(px.size)
        for (y in 2 until h-2) for (x in 2 until w-2) {
            val i = y*w+x
            mask[i] = abs(px[i-1]-px[i+1]) > 64 || abs(px[i-w]-px[i+w]) > 64
        }
        val queue = IntArray(px.size)
        val neighbors = intArrayOf(-w-1,-w,-w+1,-1,1,w-1,w,w+1)
        val side = minOf(w,h)
        val boxes = mutableListOf<Rect>()
        for (start in mask.indices) {
            if (!mask[start]) continue
            var head = 0
            var tail = 1
            queue[0] = start
            mask[start] = false
            var l=w; var r=0; var t=h; var b=0
            while (head < tail) {
                val i = queue[head++]
                val x=i%w; val y=i/w
                l=minOf(l,x); r=maxOf(r,x); t=minOf(t,y); b=maxOf(b,y)
                for (offset in neighbors) if (mask[i+offset]) {
                    mask[i+offset] = false
                    queue[tail++] = i+offset
                }
            }
            val width=r-l+1; val height=b-t+1
            val button = width in side/12..side/3 && height in side/22..side/8 &&
                width > height && tail >= 2*(width+height)
            if (!button && (minOf(width,height) !in maxOf(10,side/40)..side/9 ||
                maxOf(width,height) > minOf(width,height)*2)) continue
            val gap = maxOf(4,side/100)
            if (l<gap || t<gap || r+gap>=w || b+gap>=h) continue
            var noise=0
            for (y in t-gap..b+gap) for (x in l-gap..r+gap) {
                if (x in l-1..r+1 && y in t-1..b+1) continue
                val i=y*w+x
                if (abs(px[i-1]-px[i+1])>64 || abs(px[i-w]-px[i+w])>64) noise++
            }
            if (noise <= 5 || button && noise < width) boxes.add(Rect(l,t,r+1,b+1))
        }
        return boxes
    }
}
