// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.runtime

import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.view.Display
import android.view.MotionEvent
import android.view.Surface
import com.droidance.core.device.agent.device.ILiveDeviceSession
import com.droidance.core.device.agent.device.IMainScreenControl
import com.droidance.core.device.agent.device.LiveActionChain
import com.droidance.core.device.agent.device.PhysicalTouchMonitor
import com.droidance.core.device.agent.device.SidecarSessionBinding
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Resident-side owner of one restricted real-time main-screen control session.
 * Owns the session-level mainLease, physical touch override monitor, input window counter,
 * and continuous drag gesture lifecycle. Never exposes arbitrary shell execution.
 */
internal class LiveDeviceSession(
    val id: String,
    private val controlBinder: IBinder,
    private val appContext: android.content.Context,
    private val entry: RuntimeOwnerEntryPoint,
    private val onClosed: (LiveDeviceSession) -> Unit
) : ILiveDeviceSession.Stub(), AutoCloseable {
    companion object {
        const val PHASE_DOWN = 1
        const val PHASE_MOVE = 2
        const val PHASE_UP = 3
        const val PHASE_CANCEL = 4
        private const val DRAG_TIMEOUT_MS = 10_000L
    }

    private val control = IMainScreenControl.Stub.asInterface(controlBinder)
    private val bridge = entry.sidecarBridge()
    private val closed = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private val touching = AtomicBoolean(false)
    private val windowEpoch = AtomicInteger(0)
    private val authorityEpoch = AtomicInteger(0)
    private val stateLock = Any()

    private var binding: SidecarSessionBinding? = null
    private var touchMonitor: PhysicalTouchMonitor? = null
    private var touchMonitorAvailable = false
    private var activeChain: LiveActionChain.State? = null
    private var activeGestureId: Long = -1L
    private var dragAuthorityEpoch: Int = -1
    private var dragDownTimeMs: Long = 0L
    private var dragLastX: Int = 0
    private var dragLastY: Int = 0
    private var dragTimeout: ScheduledFuture<*>? = null
    private var lastRotation: Int = -1
    private var lastWidth: Int = 0
    private var lastHeight: Int = 0

    private val watchdog = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "droidance-live-drag-watchdog").apply { isDaemon = true }
    }
    private val deathRecipient = IBinder.DeathRecipient { close() }

    fun open() {
        bridge.authorizeMain(id, control) { entry.handRenderer().pointerBitmapPng() }
        try {
            binding = bridge.mainBinding() ?: error("Main screen lease unavailable")
            controlBinder.linkToDeath(deathRecipient, 0)
            touchMonitor = PhysicalTouchMonitor(
                { onPhysicalTouchDown() },
                { onPhysicalTouchSettled() }
            ).also { monitor ->
                touchMonitorAvailable = monitor.start()
            }
            refreshDisplayMetricsLocked()
        } catch (failure: Exception) {
            close()
            throw failure
        }
    }

    private fun bumpAuthorityLocked() {
        activeChain = null
        authorityEpoch.incrementAndGet()
        windowEpoch.incrementAndGet()
    }

    private fun onPhysicalTouchDown() {
        touching.set(true)
        synchronized(stateLock) {
            bumpAuthorityLocked()
            cancelDragLocked()
        }
    }

    private fun onPhysicalTouchSettled() {
        touching.set(false)
        synchronized(stateLock) {
            bumpAuthorityLocked()
        }
    }

    private fun isAuthorized(): Boolean =
        !closed.get() && runCatching { control.active(id) }.getOrDefault(false)

    private fun stillReadyLocked(expectedAuthority: Int): Boolean {
        if (paused.get() || touching.get() || activeGestureId >= 0L) {
            activeChain = null
            return false
        }
        if (expectedAuthority >= 0 && expectedAuthority != authorityEpoch.get()) {
            activeChain = null
            return false
        }
        return true
    }

    private fun stillAuthorizedLocked(expectedAuthority: Int): Boolean {
        if (!stillReadyLocked(expectedAuthority)) {
            android.util.Log.w(
                "LiveDeviceSession",
                "blocked: paused=${paused.get()} touching=${touching.get()} drag=$activeGestureId expAuth=$expectedAuthority curAuth=${authorityEpoch.get()}"
            )
            activeChain = null
            return false
        }
        if (!isAuthorized()) {
            android.util.Log.w("LiveDeviceSession", "blocked: control.active($id) returned false (closed=${closed.get()})")
            activeChain = null
            return false
        }
        return true
    }

    private fun canInjectLocked(
        @Suppress("UNUSED_PARAMETER") lease: SidecarSessionBinding,
        @Suppress("UNUSED_PARAMETER") expectedWindow: Int,
        expectedAuthority: Int,
        @Suppress("UNUSED_PARAMETER") continuationKind: Int,
        @Suppress("UNUSED_PARAMETER") tapX: Int = 0,
        @Suppress("UNUSED_PARAMETER") tapY: Int = 0,
        @Suppress("UNUSED_PARAMETER") rightClick: Boolean = false
    ): Boolean = stillAuthorizedLocked(expectedAuthority)

    private fun displayMetrics(): Triple<Int, Int, Int> {
        val display = appContext.getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY)
        val size = Point()
        @Suppress("DEPRECATION")
        display?.getRealSize(size)
        val rotation = display?.rotation ?: 0
        return Triple(size.x, size.y, rotation)
    }

    private fun refreshDisplayMetricsLocked() {
        val (w, h, r) = displayMetrics()
        if (lastRotation != -1 && (w != lastWidth || h != lastHeight || r != lastRotation)) {
            bumpAuthorityLocked()
            cancelDragLocked()
        }
        lastWidth = w
        lastHeight = h
        lastRotation = r
    }

    private fun cancelDragLocked() {
        dragTimeout?.cancel(false)
        dragTimeout = null
        val gesture = activeGestureId
        if (gesture < 0L) return
        val lease = binding
        val downTime = dragDownTimeMs
        val x = dragLastX
        val y = dragLastY
        activeGestureId = -1L
        dragAuthorityEpoch = -1
        if (lease != null) {
            runCatching {
                bridge.injectTouch(
                    lease,
                    MotionEvent.ACTION_CANCEL,
                    x,
                    y,
                    downTime,
                    SystemClock.uptimeMillis()
                )
            }
        }
    }

    override fun state(): Bundle = synchronized(stateLock) {
        refreshDisplayMetricsLocked()
        Bundle().apply {
            putBoolean("alive", isAuthorized())
            putBoolean("paused", paused.get())
            putBoolean("touching", touching.get())
            putBoolean("touchMonitorAvailable", touchMonitorAvailable)
            putInt("inputWindow", windowEpoch.get())
            putInt("authorityEpoch", authorityEpoch.get())
            putInt("width", lastWidth)
            putInt("height", lastHeight)
            putInt("rotation", lastRotation)
        }
    }

    override fun startVideoStream(surface: Surface, width: Int, height: Int, fps: Int): Boolean {
        if (!isAuthorized()) return false
        val lease = binding ?: return false
        return bridge.startMainSurfaceStream(lease, surface, width, height, fps)
    }

    override fun stopVideoStream() {
        val lease = binding ?: return
        bridge.stopMainSurfaceStream(lease)
    }

    override fun movePointer(x: Int, y: Int, showHand: Boolean): Boolean {
        if (!isAuthorized() || paused.get()) return false
        val lease = binding ?: return false
        return if (showHand) bridge.moveMainHand(lease, x, y) else {
            bridge.hideMainHand(lease)
            true
        }
    }

    override fun tap(
        x: Int,
        y: Int,
        rightClick: Boolean,
        expectedWindow: Int,
        expectedAuthority: Int,
        continuationKind: Int,
        showHand: Boolean
    ): Boolean = synchronized(stateLock) {
        refreshDisplayMetricsLocked()
        val lease = binding ?: return false
        if (continuationKind != LiveActionChain.CONT_NONE && continuationKind != LiveActionChain.CONT_DOUBLE_TAP) {
            activeChain = null
            return false
        }
        if (!canInjectLocked(lease, expectedWindow, expectedAuthority, continuationKind, tapX = x, tapY = y, rightClick = rightClick)) {
            return false
        }
        if (!showHand) bridge.hideMainHand(lease)
        val result = if (rightClick) {
            bridge.injectNative(lease, "longpress $x $y 550")
        } else {
            bridge.injectNative(lease, "tap $x $y")
        }
        if (!result.ok) {
            android.util.Log.w("LiveDeviceSession", "tap($x,$y right=$rightClick) rejected: ${result.detail}")
            activeChain = null
        } else {
            windowEpoch.incrementAndGet()
            activeChain = if (!rightClick && continuationKind == LiveActionChain.CONT_NONE) {
                LiveActionChain.afterTap(
                    rightClick = rightClick,
                    continuationKind = continuationKind,
                    authorityEpoch = authorityEpoch.get(),
                    foreground = null,
                    x = x,
                    y = y,
                    nowMs = SystemClock.uptimeMillis(),
                    focusTarget = null
                )
            } else null
        }
        result.ok
    }

    override fun scroll(
        fromX: Int,
        fromY: Int,
        toX: Int,
        toY: Int,
        durationMs: Int,
        expectedWindow: Int,
        expectedAuthority: Int,
        showHand: Boolean
    ): Boolean = synchronized(stateLock) {
        refreshDisplayMetricsLocked()
        val lease = binding ?: return false
        if (!canInjectLocked(lease, expectedWindow, expectedAuthority, LiveActionChain.CONT_NONE)) return false
        activeChain = null
        if (!showHand) bridge.hideMainHand(lease)
        val clampedDuration = durationMs.coerceIn(120, 1200)
        // Use straight-line precision swipe for picker wheels and sliders (no lateral arc jitter).
        val result = bridge.injectNative(lease, "linearswipe $fromX $fromY $toX $toY $clampedDuration")
        if (result.ok) {
            windowEpoch.incrementAndGet()
        }
        result.ok
    }

    private fun scheduleDragWatchdogLocked(gestureId: Long) {
        dragTimeout?.cancel(false)
        dragTimeout = watchdog.schedule({
            synchronized(stateLock) {
                if (activeGestureId == gestureId) {
                    bumpAuthorityLocked()
                    cancelDragLocked()
                }
            }
        }, DRAG_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    override fun touchPhase(
        phase: Int,
        gestureId: Long,
        x: Int,
        y: Int,
        expectedWindow: Int,
        expectedAuthority: Int,
        showHand: Boolean
    ): Boolean = synchronized(stateLock) {
        val lease = binding ?: return false
        if (phase == PHASE_CANCEL) {
            if (activeGestureId == gestureId || gestureId < 0L) cancelDragLocked()
            return true
        }
        refreshDisplayMetricsLocked()
        if (!showHand) bridge.hideMainHand(lease)
        return when (phase) {
            PHASE_DOWN -> {
                if (activeGestureId >= 0L || !canInjectLocked(lease, expectedWindow, expectedAuthority, LiveActionChain.CONT_NONE)) {
                    return false
                }
                activeChain = null
                val now = SystemClock.uptimeMillis()
                val result = bridge.injectTouch(lease, MotionEvent.ACTION_DOWN, x, y, now, now)
                if (result.ok) {
                    activeGestureId = gestureId
                    dragAuthorityEpoch = authorityEpoch.get()
                    dragDownTimeMs = now
                    dragLastX = x
                    dragLastY = y
                    scheduleDragWatchdogLocked(gestureId)
                }
                result.ok
            }
            PHASE_MOVE -> {
                if (activeGestureId != gestureId || !isAuthorized() || paused.get() || touching.get() ||
                    dragAuthorityEpoch != authorityEpoch.get()
                ) {
                    cancelDragLocked()
                    return false
                }
                val now = SystemClock.uptimeMillis()
                val result = bridge.injectTouch(lease, MotionEvent.ACTION_MOVE, x, y, dragDownTimeMs, now)
                if (result.ok) {
                    dragLastX = x
                    dragLastY = y
                    // Refresh idle watchdog on active movement so careful slider/wheel drags don't cancel.
                    scheduleDragWatchdogLocked(gestureId)
                } else {
                    cancelDragLocked()
                }
                result.ok
            }
            PHASE_UP -> {
                if (activeGestureId != gestureId) return false
                if (!isAuthorized() || paused.get() || touching.get() || dragAuthorityEpoch != authorityEpoch.get()) {
                    cancelDragLocked()
                    return false
                }
                dragTimeout?.cancel(false)
                dragTimeout = null
                activeGestureId = -1L
                dragAuthorityEpoch = -1
                val now = SystemClock.uptimeMillis()
                val result = bridge.injectTouch(lease, MotionEvent.ACTION_UP, x, y, dragDownTimeMs, now)
                if (result.ok) {
                    windowEpoch.incrementAndGet()
                }
                result.ok
            }
            else -> false
        }
    }

    override fun pressKey(
        keyCode: Int,
        expectedWindow: Int,
        expectedAuthority: Int,
        continuationKind: Int
    ): Boolean = synchronized(stateLock) {
        refreshDisplayMetricsLocked()
        val lease = binding ?: return false
        if (continuationKind != LiveActionChain.CONT_NONE &&
            (continuationKind != LiveActionChain.CONT_DELETE || !LiveActionChain.isDeleteKey(keyCode))
        ) {
            activeChain = null
            return false
        }
        if (!canInjectLocked(lease, expectedWindow, expectedAuthority, continuationKind)) return false
        val opensChain = LiveActionChain.isDeleteKey(keyCode)
        val result = bridge.injectKey(lease, keyCode)
        if (result.ok) {
            windowEpoch.incrementAndGet()
            activeChain = if (opensChain) {
                LiveActionChain.afterKey(
                    keyCode = keyCode,
                    authorityEpoch = authorityEpoch.get(),
                    foreground = null,
                    nowMs = SystemClock.uptimeMillis(),
                    focusTarget = null
                )
            } else null
        } else {
            activeChain = null
        }
        result.ok
    }

    override fun pressKeyCombo(
        keyCodes: IntArray,
        expectedWindow: Int,
        expectedAuthority: Int,
        continuationKind: Int
    ): Boolean = synchronized(stateLock) {
        refreshDisplayMetricsLocked()
        val lease = binding ?: return false
        if (keyCodes.isEmpty() || keyCodes.size > 4) {
            activeChain = null
            return false
        }
        if (continuationKind != LiveActionChain.CONT_NONE &&
            (continuationKind != LiveActionChain.CONT_SELECT_ALL || !LiveActionChain.isSelectAllCombo(keyCodes))
        ) {
            activeChain = null
            return false
        }
        if (!canInjectLocked(lease, expectedWindow, expectedAuthority, continuationKind)) return false
        val opensChain = LiveActionChain.isSelectAllCombo(keyCodes)
        val result = bridge.injectKeyCombo(lease, keyCodes.toList())
        if (result.ok) {
            windowEpoch.incrementAndGet()
            activeChain = if (opensChain) {
                LiveActionChain.afterKeyCombo(
                    keyCodes = keyCodes,
                    authorityEpoch = authorityEpoch.get(),
                    foreground = null,
                    nowMs = SystemClock.uptimeMillis(),
                    focusTarget = null
                )
            } else null
        } else {
            activeChain = null
        }
        result.ok
    }

    override fun typeText(
        text: String,
        expectedWindow: Int,
        expectedAuthority: Int,
        continuationKind: Int
    ): Boolean = synchronized(stateLock) {
        refreshDisplayMetricsLocked()
        val lease = binding ?: return false
        if (text.isEmpty() || text.length > 8192) {
            activeChain = null
            return false
        }
        if (continuationKind != LiveActionChain.CONT_NONE && continuationKind != LiveActionChain.CONT_TYPE_TEXT) {
            activeChain = null
            return false
        }
        if (!canInjectLocked(lease, expectedWindow, expectedAuthority, continuationKind)) return false
        val expectedFocus = if (continuationKind != LiveActionChain.CONT_NONE) activeChain?.focusTarget else null
        if (!stillReadyLocked(expectedAuthority)) return false
        val result = bridge.injectText(lease, text, clearExisting = false, expectedFocusTarget = expectedFocus)
        activeChain = null
        if (result.ok) {
            windowEpoch.incrementAndGet()
        }
        result.ok
    }

    override fun endContinuation() = synchronized(stateLock) {
        activeChain = null
    }

    override fun setPaused(value: Boolean): Boolean = synchronized(stateLock) {
        val was = paused.getAndSet(value)
        if (value && !was) {
            cancelDragLocked()
            bumpAuthorityLocked()
        } else if (!value && was) {
            bumpAuthorityLocked()
        }
        true
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val monitor: PhysicalTouchMonitor?
        synchronized(stateLock) {
            cancelDragLocked()
            binding?.let { runCatching { bridge.stopMainSurfaceStream(it) } }
            monitor = touchMonitor
            touchMonitor = null
            runCatching { controlBinder.unlinkToDeath(deathRecipient, 0) }
            bridge.releaseMain(id)
            binding = null
        }
        runCatching { monitor?.close() }
        watchdog.shutdownNow()
        onClosed(this)
    }
}
