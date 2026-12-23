// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.content.Context
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.*
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import com.droidance.core.device.agent.device.RuntimeUnavailableException
import com.droidance.runtime.RuntimeProcessClient
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlin.math.roundToInt

/** The app keeps the actual controls, touch handlers and secrets. Shell places only this small surface. */
@Suppress("DEPRECATION")
internal class ShellControlIsland(
    private val context: Context,
    private val client: RuntimeProcessClient,
    private val panel: View,
    private val onLost: () -> Unit
) {
    private val token = Binder()
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private val displays = context.getSystemService(DisplayManager::class.java)
    private val display = displays.getDisplay(Display.DEFAULT_DISPLAY)
    private val listener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = Unit
        override fun onDisplayChanged(id: Int) {
            if (id == Display.DEFAULT_DISPLAY) resize()
        }
        override fun onDisplayRemoved(id: Int) {
            if (!closed && id == Display.DEFAULT_DISPLAY) onLost()
        }
    }
    var paused = false
        set(value) { if (field != value) { field = value; resize() } }
    private val prefs = context.getSharedPreferences("main_island_position", Context.MODE_PRIVATE)
    private var position = IslandPosition(prefs.getFloat("x", .5f),
        prefs.getFloat("y", if ((panel as? SubtitleIsland)?.live == true) 0f else 1f))
    private val travel = Rect()
    @Volatile private var touching = false
    private var closed = false
    private var job: Job? = null
    @Volatile private var owner: IBinder? = null
    // SurfaceControl switches position atomically. Only the two endpoints can intercept a tap.
    private data class Placement(val current: Rect, val pending: Rect? = null)
    @Volatile private var placement: Placement? = null
    val bounds: Rect? get() = placement?.current
    val visible get() = bounds != null && owner?.isBinderAlive == true

    private fun rememberPosition() {
        prefs.edit().putFloat("x", position.x).putFloat("y", position.y).apply()
    }

    fun move() {
        position = position.copy(y = if (position.y < .5f) 1f else 0f)
        rememberPosition()
        resize()
    }

    // Move the floating island out of the way before injecting a tap, waiting briefly on
    // background Binder threads so top/bottom controls (e.g. Share) aren't falsely blocked.
    fun avoid(x: Int, y: Int): Boolean {
        val snapshot = placement ?: return false
        if (touching) return false
        if (!snapshot.current.contains(x, y) && snapshot.pending?.contains(x, y) != true) {
            return true
        }
        if (snapshot.pending == null) {
            panel.post {
                if (!closed && !touching && snapshot === placement) {
                    position = position.awayFrom(x - travel.left, y - travel.top, travel.width(),
                        travel.height(), snapshot.current.width(), snapshot.current.height())
                    resize()
                }
            }
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            return false
        }
        val deadline = System.currentTimeMillis() + 500L
        while (!closed && !touching && System.currentTimeMillis() < deadline) {
            val latest = placement ?: return false
            if (!latest.current.contains(x, y) && latest.pending?.contains(x, y) != true) {
                return true
            }
            try {
                Thread.sleep(16L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        val finalPlacement = placement
        val cleared = finalPlacement != null &&
            !finalPlacement.current.contains(x, y) &&
            finalPlacement.pending?.contains(x, y) != true
        if (!cleared) {
            android.util.Log.w("DroidanceIsland", "avoid($x,$y) did not clear (touching=$touching closed=$closed placement=$finalPlacement)")
        }
        return cleared
    }

    fun resize() { changes.trySend(Unit) }

    // The shell binder broadcast can arrive just after the app returns to the foreground.
    // Both callers bound the initial attachment wait. Never reconnect an active session.
    private suspend fun awaitOwner(): IBinder = withContext(Dispatchers.IO) {
        var binder: IBinder? = null
        while (binder == null) {
            ensureActive()
            try {
                binder = client.owner().asBinder()
            } catch (_: RuntimeUnavailableException) {
                delay(100)
            }
        }
        binder
    }

    fun show(scope: CoroutineScope) {
        check(job == null && !closed)
        job = scope.launch {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                android.util.Log.w("DroidanceIsland", "Shell control island requires Android 11+")
                if (!closed) onLost()
                return@launch
            }
            attachHost(scope)
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun attachHost(scope: CoroutineScope) {
            var host: SurfaceControlViewHost? = null
            val death = IBinder.DeathRecipient { scope.launch { if (!closed) onLost() } }
            try {
                val binder = awaitOwner()
                binder.linkToDeath(death, 0)
                owner = binder
                val root = object : FrameLayout(context) {
                    private val slop = ViewConfiguration.get(context).scaledTouchSlop
                    private var startX = 0f
                    private var startY = 0f
                    private var origin = position
                    private var dragging = false
                    private var scrollingPlan = false

                    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                        val action = event.actionMasked
                        if (action == MotionEvent.ACTION_DOWN) {
                            touching = true
                            dragging = false
                            scrollingPlan = (panel as? SubtitleIsland)?.acceptsPlanScroll(event.x, event.y) == true
                            origin = position
                            startX = event.rawX
                            startY = event.rawY
                        }
                        val dx = event.rawX - startX
                        val dy = event.rawY - startY
                        if (action == MotionEvent.ACTION_MOVE && !dragging && !scrollingPlan &&
                            dx * dx + dy * dy > slop * slop) {
                            dragging = true
                            val cancel = MotionEvent.obtain(event)
                            cancel.action = MotionEvent.ACTION_CANCEL
                            try { super.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
                        }
                        if (dragging) {
                            position = if (action == MotionEvent.ACTION_CANCEL) origin else
                                origin.moved(dx, dy, travel.width(), travel.height())
                            if (action == MotionEvent.ACTION_UP) rememberPosition()
                            resize()
                        } else super.dispatchTouchEvent(event)
                        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) touching = false
                        return true
                    }

                    override fun setLayoutParams(params: ViewGroup.LayoutParams?) {
                        if (params is WindowManager.LayoutParams) {
                            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_SECURE
                            params.title = "Droidance Control Island Input"
                        }
                        super.setLayoutParams(params)
                    }
                    override fun onDetachedFromWindow() {
                        super.onDetachedFromWindow()
                        if (!closed) onLost()
                    }
                }
                root.addView(panel, -2, -2)
                val viewHost = SurfaceControlViewHost(context, display, Binder())
                host = viewHost
                displays.registerDisplayListener(listener, null)
                resize()
                var lastPaused: Boolean? = null
                var layoutRetries = 0
                var attached = false
                for (change in changes) {
                    val size = android.graphics.Point()
                    display.getRealSize(size)
                    val density = context.resources.displayMetrics.density
                    val inset = if (android.os.Build.VERSION.SDK_INT >= 30) runCatching {
                        context.getSystemService(WindowManager::class.java).currentWindowMetrics.windowInsets
                            .getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    }.getOrNull() else null
                    val margin = (6 * density).roundToInt()
                    val left = (inset?.left ?: 0) + margin
                    val right = (inset?.right ?: 0) + margin
                    val upper = maxOf((36 * density).roundToInt(), (inset?.top ?: 0) + margin)
                    val lower = maxOf((26 * density).roundToInt(), (inset?.bottom ?: (48 * density).toInt()) + margin)
                    panel.measure(View.MeasureSpec.makeMeasureSpec((size.x - left - right).coerceAtLeast(1), View.MeasureSpec.AT_MOST),
                        View.MeasureSpec.makeMeasureSpec((size.y - upper - lower).coerceAtLeast(1), View.MeasureSpec.AT_MOST))
                    val w = panel.measuredWidth
                    val h = panel.measuredHeight
                    travel.set(left, upper, size.x - right - w, size.y - lower - h)
                    val x = left + (travel.width() * position.x).roundToInt()
                    val y = upper + (travel.height() * position.y).roundToInt()
                    val next = Rect(x, y, x + w, y + h)
                    val previous = bounds
                    val inactive = paused
                    if (layoutRetries == 0 && previous == next && lastPaused == inactive) continue
                    lastPaused = inactive
                    val corners = com.droidance.ui.overlay.DeviceCornerRadius.resolve(context).toPathRadii()
                    if (previous != null) placement = Placement(previous, next)
                    if (!attached) {
                        viewHost.setView(root, w, h)
                        attached = true
                    } else if (layoutRetries > 0 || previous?.width() != w || previous.height() != h) {
                        viewHost.relayout(w, h)
                    }
                    val child = checkNotNull(viewHost.surfacePackage)
                    try {
                        withContext(Dispatchers.IO) {
                            binderCommand(binder, Bundle().apply {
                                putParcelable("child", child)
                                putParcelable("bounds", next)
                                putFloat("density", density)
                                putFloatArray("corners", corners)
                                putBoolean("motion", android.animation.ValueAnimator.areAnimatorsEnabled())
                                putBoolean("paused", inactive)
                            })
                        }
                    } catch (invalid: IllegalArgumentException) {
                        // Rotation can reach the two display listeners on different frames.
                        // Re-measure only the overlay, never retry the underlying input.
                        if (++layoutRetries > 3) throw invalid
                        delay(48)
                        resize()
                        continue
                    } finally { child.release() }
                    layoutRetries = 0
                    if (!closed) placement = Placement(next)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                android.util.Log.w("DroidanceIsland", "Cannot attach shell controls", error)
                if (!closed) onLost()
            } finally {
                placement = null
                displays.unregisterDisplayListener(listener)
                host?.release()
                val binder = owner
                owner = null
                if (binder != null) withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { binder.unlinkToDeath(death, 0) }
                    if (binder.isBinderAlive) runCatching { binderCommand(binder, Bundle()) }
                }
            }
    }

    private fun binderCommand(binder: IBinder, args: Bundle) {
        args.putBinder("owner", token)
        com.droidance.core.device.agent.device.IAgentRuntimeOwner.Stub.asInterface(binder)
            .command("controlIsland", args).close()
    }

    fun close() {
        closed = true
        placement = null
        changes.close()
        job?.cancel()
    }
}
