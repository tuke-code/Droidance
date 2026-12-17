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
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Color
import com.droidance.core.agent.tools.ModelCoordinateMapper.Bounds
import java.util.concurrent.atomic.AtomicLong
import java.security.MessageDigest
import kotlin.math.max
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.roundToInt

internal object FrameLocator {
    private val nextId = AtomicLong(1)
    // Only geometry is reused. No labels, image bytes, target IDs or permissions cross frames.
    private class Geometry(val digest: ByteArray, val boxes: List<Rect>)
    @Volatile private var last: Geometry? = null

    suspend fun locate(bytes: ByteArray, miss: Pair<Int, Int>?, timeoutMs: Long): FrameTargets? =
        withContext(Dispatchers.Default) {
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
                BitmapFactory.Options().apply { inMutable = true }) ?: return@withContext null
            try {
                val w = bitmap.width
                val h = bitmap.height
                val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
                val boxes = last?.takeIf { it.digest.contentEquals(digest) }?.boxes ?: run {
                    val reading = async { LocalVisionClient.read(bytes, timeoutMs) }
                    val shapes = isolatedShapes(bitmap)
                    val words = reading.await().map { it.second }.filter {
                        it.width() in 5..w/2 && it.height() in 7..h/8 && Rect(0,0,w,h).contains(it)
                    }
                    // Reserve the front of the list for isolated contours. Dense
                    // text must not crowd small, unlabeled controls off the frame.
                    val merged = shapes.sortedBy { minOf(it.left, w - it.right) } + words.filter { word ->
                        shapes.none { it.contains(word.centerX(), word.centerY()) }
                    }
                    if (words.isNotEmpty()) last = Geometry(digest, merged)
                    merged
                }
                // Zoom is always from clean pixels. Mark only the transient model view.
                val zoom = miss?.let { detail(bitmap, it, "zoom-" + nextId.getAndIncrement()) }
                val ordered = if (miss != null) boxes.sortedBy {
                    abs(it.centerX() - miss.first*w/1000) + abs(it.centerY() - miss.second*h/1000)
                } else boxes
                val groups = ordered.groupBy { it.centerX()*4/w to it.centerY()*6/h }
                val candidates = if (miss != null) ordered else (ordered.take(10) +
                    (0..3).flatMap { pass -> groups.values.mapNotNull { it.getOrNull(pass) } }).distinct()
                val points = linkedMapOf<String, Point>()
                val bounds = linkedMapOf<String, Bounds>()
                val canvas = Canvas(bitmap)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    textSize = (w/42f).coerceIn(12f, 22f)
                    isFakeBoldText = true
                    textAlign = Paint.Align.CENTER
                }
                val occupied = mutableListOf<Rect>()
                val limit = if (miss != null) 16 else 28
                fun nx(x: Int) = (x*1000f/w).roundToInt()
                fun ny(y: Int) = (y*1000f/h).roundToInt()
                for (box in candidates) {
                    if (points.size >= limit) break
                    val key = nextId.getAndIncrement().toString()
                    val badge = badge(box, paint, key, w, h, occupied, boxes) ?: continue
                    occupied.add(badge)
                    val cx = box.exactCenterX()
                    val cy = box.exactCenterY()
                    points[key] = Point((cx*1000/w).roundToInt(), (cy*1000/h).roundToInt())
                    bounds[key] = Bounds(nx(box.left), ny(box.top), nx(box.right), ny(box.bottom))
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 1.6f
                    paint.color = Color.rgb(0, 121, 155)
                    canvas.drawRect(box, paint)
                    canvas.drawLine(badge.exactCenterX(), badge.exactCenterY(),
                        badge.centerX().coerceIn(box.left,box.right).toFloat(),
                        badge.centerY().coerceIn(box.top,box.bottom).toFloat(), paint)
                    paint.style = Paint.Style.FILL
                    paint.color = Color.rgb(0, 53, 91)
                    canvas.drawRoundRect(badge.left.toFloat(), badge.top.toFloat(), badge.right.toFloat(),
                        badge.bottom.toFloat(), 4f, 4f, paint)
                    paint.color = Color.WHITE
                    canvas.drawText(key, badge.exactCenterX(),
                        badge.exactCenterY() - (paint.ascent()+paint.descent())/2, paint)
                }
                val marked = if (points.isEmpty()) null else ByteArrayOutputStream().use { output ->
                    check(bitmap.compress(Bitmap.CompressFormat.JPEG, 78, output))
                    Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
                }
                FrameTargets(points, points.keys.joinToString(","), zoom, bounds, marked)
            } finally { bitmap.recycle() }
        }

    private fun badge(box: Rect, paint: Paint, key: String, w: Int, h: Int,
                      occupied: List<Rect>, boxes: List<Rect>): Rect? {
        val bw = max(18, paint.measureText(key).roundToInt()+8)
        val bh = paint.textSize.roundToInt()+6
        val l = box.left
        val t = box.top
        val x = box.centerX()-bw/2
        val y = box.centerY()-bh/2
        val positions = listOf(l-bw-2 to y, box.right+2 to y, x to t-bh-2, x to box.bottom+2,
            l to t-bh-2, l to box.bottom+2, box.right-bw to t-bh-2, box.right-bw to box.bottom+2)
        return positions.asSequence().map { (px,py) -> Rect(px,py,px+bw,py+bh) }.firstOrNull { r ->
            r.left >= 0 && r.top >= 0 && r.right <= w && r.bottom <= h &&
                occupied.none { Rect.intersects(it,r) } && boxes.none { Rect.intersects(it,r) }
        }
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
            // Pale field borders are often much fainter than the glyphs inside.
            mask[i] = abs(px[i-1]-px[i+1]) > 12 || abs(px[i-w]-px[i+w]) > 12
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
            var strong = false
            while (head < tail) {
                val i = queue[head++]
                val x=i%w; val y=i/w
                if (!strong) strong = abs(px[i-1]-px[i+1]) > 64 || abs(px[i-w]-px[i+w]) > 64
                l=minOf(l,x); r=maxOf(r,x); t=minOf(t,y); b=maxOf(b,y)
                for (offset in neighbors) if (mask[i+offset]) {
                    mask[i+offset] = false
                    queue[tail++] = i+offset
                }
            }
            val width=r-l+1; val height=b-t+1
            val button = width in side/12..side/2 && height in side/22..side/8 &&
                width > height && tail >= 2*(width+height)
            if (!button && (!strong || minOf(width,height) !in maxOf(10,side/40)..side/9 ||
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
