// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.core.device.agent.device

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** One non-interactive cursor per main-screen lease. Rendering never blocks injection. */
internal class MainScreenHand(context: Context, png: () -> ByteArray) : AutoCloseable {
    private data class CoalescedFrame(
        val type: Int,
        val x: Int,
        val y: Int,
        val toX: Int,
        val toY: Int,
        val duration: Int,
        val started: Long
    )

    private val handler = Handler(Looper.getMainLooper())
    private val surface = lazy { SidecarRuntimeSurface(context, {}, {}) }
    private val bitmap by lazy(png)
    private val pendingFrame = AtomicReference<CoalescedFrame?>(null)
    private val drainScheduled = AtomicBoolean(false)
    @Volatile private var closed = false

    fun show(x: Int, y: Int, toX: Int, toY: Int, duration: Int, swipe: Boolean) {
        if (closed) return
        val started = CursorMotion.nowMs()
        val type = if (swipe) SidecarRuntimeSurface.ACTION_SWIPE else SidecarRuntimeSurface.ACTION_TAP
        // Coalesce rapid ACTION_MOVE drag samples so the hand never lags behind stale queued frames.
        if (swipe && duration <= 1 && x == toX && y == toY) {
            scheduleCoalesced(CoalescedFrame(type, x, y, toX, toY, duration, started))
            return
        }
        pendingFrame.set(null)
        handler.post {
            if (closed) return@post
            renderFrame(type, x, y, toX, toY, duration, started)
        }
    }

    /** Moves the non-interactive pointer without injecting any touch event. */
    fun move(x: Int, y: Int) {
        if (closed) return
        scheduleCoalesced(
            CoalescedFrame(SidecarRuntimeSurface.ACTION_NONE, x, y, x, y, 0, CursorMotion.nowMs())
        )
    }

    fun hide() {
        if (closed) return
        pendingFrame.set(null)
        handler.post {
            if (surface.isInitialized()) surface.value.updateCursor(false, 0, 0, 0, 0, 0, 0)
        }
    }

    override fun close() {
        closed = true
        pendingFrame.set(null)
        handler.post {
            if (surface.isInitialized()) surface.value.destroy()
        }
    }

    private fun scheduleCoalesced(frame: CoalescedFrame) {
        pendingFrame.set(frame)
        if (!drainScheduled.compareAndSet(false, true)) return
        handler.post {
            drainScheduled.set(false)
            if (closed) return@post
            val latest = pendingFrame.getAndSet(null) ?: return@post
            renderFrame(latest.type, latest.x, latest.y, latest.toX, latest.toY, latest.duration, latest.started)
        }
    }

    private fun renderFrame(type: Int, x: Int, y: Int, toX: Int, toY: Int, duration: Int, started: Long) {
        try {
            surface.value.updateCursorBitmap(
                0, true, type, x, y, toX, toY, duration,
                started, 0L, android.animation.ValueAnimator.areAnimatorsEnabled(), bitmap
            )
        } catch (error: Exception) {
            Log.w("DroidanceRuntimeSurface", "Cannot render main hand", error)
        }
    }
}
