// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.core.device.agent.device

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log

/** One non-interactive cursor per main-screen lease. Rendering never blocks injection. */
internal class MainScreenHand(context: Context, png: () -> ByteArray) : AutoCloseable {
    private val handler = Handler(Looper.getMainLooper())
    private val surface = lazy { SidecarRuntimeSurface(context, {}, {}) }
    private val bitmap by lazy(png)
    @Volatile private var closed = false
    private val hide = Runnable { if (surface.isInitialized()) surface.value.updateCursor(false, 0, 0, 0, 0, 0, 0) }

    fun show(x: Int, y: Int, toX: Int, toY: Int, duration: Int, swipe: Boolean) {
        if (closed) return
        val started = CursorMotion.nowMs()
        handler.post {
            if (closed) return@post
            handler.removeCallbacks(hide)
            try {
                val type = if (swipe) SidecarRuntimeSurface.ACTION_SWIPE else SidecarRuntimeSurface.ACTION_TAP
                surface.value.updateCursorBitmap(0, true, type, x, y, toX, toY, duration,
                    started, 0L, android.animation.ValueAnimator.areAnimatorsEnabled(), bitmap)
                handler.postDelayed(hide, duration.toLong() + 650L)
            } catch (error: Exception) {
                Log.w("DroidanceRuntimeSurface", "Cannot render main hand", error)
            }
        }
    }

    override fun close() {
        closed = true
        handler.post {
            handler.removeCallbacks(hide)
            if (surface.isInitialized()) surface.value.destroy()
        }
    }
}
