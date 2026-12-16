// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.voice

import android.app.KeyguardManager
import android.content.*
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.*
import android.widget.*
import com.droidance.R
import com.droidance.core.agent.MessageSource
import com.droidance.core.agent.TurnRequest
import com.droidance.core.device.agent.device.IMainScreenControl
import com.droidance.runtime.RuntimeProcessClient
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Owned by the submitting app, not the resident shell. Losing this window revokes the lease. */
internal class MainControlIsland(
    private val context: Context,
    private val client: RuntimeProcessClient,
    private val thread: String,
    val id: String,
    var speech: Boolean
) {
    companion object {
        val started = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        @Volatile var current: MainControlIsland? = null
            private set
    }
    private val turn = "turn:$id"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val wm = context.getSystemService(WindowManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val lock = context.getSystemService(KeyguardManager::class.java)
    private val row = LinearLayout(context)
    private val label = TextView(context)
    private val pause = ImageButton(context)
    private val audio = ImageButton(context)
    private fun dp(n: Int) = (n * context.resources.displayMetrics.density).toInt()
    @Volatile private var attached = false
    @Volatile private var bounds: android.graphics.Rect? = null
    private var paused = false
    private var pending = false
    var dismissVoice: (() -> Unit)? = null
    private var voiceActive = false
    private var title = ""
    fun voiceVisible(visible: Boolean) {
        voiceActive = visible
        pause.isEnabled = !visible
        pause.alpha = if (visible) 0.4f else 1f
    }
    private val layout = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_SECURE,
        PixelFormat.TRANSLUCENT
    ).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y = dp(78) }

    val control = object : IMainScreenControl.Stub() {
        override fun active(requestId: String): Boolean = requestId == id && current === this@MainControlIsland &&
            attached && power.isInteractive && !lock.isKeyguardLocked && Settings.canDrawOverlays(context)
        override fun clearTarget(requestId: String, x: Int, y: Int): Boolean {
            if (!active(requestId)) return false
            val area = bounds ?: return false
            if (!area.contains(x, y)) return true
            row.post { if (attached && bounds === area) label.performClick() }
            return false
        }
    }

    private val off = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) { stop() }
    }

    fun show() {
        check(current == null && Settings.canDrawOverlays(context) && power.isInteractive && !lock.isKeyguardLocked)
        row.viewTreeObserver.addOnGlobalLayoutListener {
            val pos = IntArray(2)
            row.getLocationOnScreen(pos)
            bounds = android.graphics.Rect(pos[0], pos[1], pos[0] + row.width, pos[1] + row.height)
        }
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(dp(12), dp(2), dp(5), dp(2))
        row.background = GradientDrawable().apply { setColor(Color.rgb(19,20,22)); cornerRadius = dp(26).toFloat() }
        label.setTextColor(Color.WHITE)
        label.textSize = 13f
        label.setSingleLine()
        label.maxWidth = dp(92)
        label.ellipsize = android.text.TextUtils.TruncateAt.END
        label.setText(R.string.voice_main)
        label.setOnClickListener {
            layout.gravity = (if (layout.gravity and Gravity.VERTICAL_GRAVITY_MASK == Gravity.BOTTOM)
                Gravity.TOP else Gravity.BOTTOM) or Gravity.CENTER_HORIZONTAL
            bounds = null
            wm.updateViewLayout(row, layout)
        }
        row.addView(label, LinearLayout.LayoutParams(-2, dp(44)).also { label.gravity = Gravity.CENTER })
        fun button(b: ImageButton, icon: Int, title: Int, click: () -> Unit) {
            b.setBackgroundColor(Color.TRANSPARENT)
            b.setImageResource(icon)
            b.setColorFilter(Color.WHITE)
            b.setPadding(dp(11), dp(11), dp(11), dp(11))
            b.contentDescription = context.getString(title)
            b.setOnClickListener { click() }
            row.addView(b, dp(44), dp(44))
        }
        button(audio, R.drawable.ic_live_mute, R.string.voice_read_on) { speech = !speech; render() }
        button(ImageButton(context), R.drawable.ic_live_mic, R.string.voice_input) {
            if (voiceActive) return@button
            change(false) {
                runCatching { context.startActivity(Intent(context, LiveVoiceActivity::class.java)
                    .putExtra("id", id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)) }
                    .onFailure { toast(R.string.voice_failed) }
            }
        }
        button(pause, R.drawable.ic_overlay_pause, R.string.voice_pause) { change(paused) }
        button(ImageButton(context), R.drawable.ic_overlay_stop, R.string.voice_stop, ::stop)
        row.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { attached = true }
            override fun onViewDetachedFromWindow(v: View) { if (attached) stop() }
        })
        wm.addView(row, layout)
        current = this
        context.registerReceiver(off, IntentFilter(Intent.ACTION_SCREEN_OFF))
        render()
        scope.launch {
            client.currentTaskTitle.collect { title = it; render() }
        }
        scope.launch {
            client.isPaused.collect { if (!pending) { paused = it; render() } }
        }
    }

    suspend fun awaitVisible() {
        withTimeout(2500) { while (!attached || bounds == null) delay(16) }
        check(control.active(id))
    }

    private fun render() {
        label.text = if (paused) context.getString(R.string.voice_paused)
            else if (title.isBlank()) context.getString(R.string.voice_main)
            else context.getString(R.string.voice_task, title)
        pause.setImageResource(if (paused) R.drawable.ic_overlay_play else R.drawable.ic_overlay_pause)
        pause.contentDescription = context.getString(if (paused) R.string.voice_continue else R.string.voice_pause)
        audio.setImageResource(if (speech) R.drawable.ic_live_sound else R.drawable.ic_live_mute)
        audio.contentDescription = context.getString(if (speech) R.string.voice_read_off else R.string.voice_read_on)
    }

    private fun toast(message: Int) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()

    private fun change(resume: Boolean, after: () -> Unit = {}) {
        if (pending || !attached) return
        pending = true
        scope.launch {
            val accepted = withContext(Dispatchers.IO) {
                runCatching { client.command("mainControl", Bundle().apply {
                    putString("turnId", turn); putBoolean("resume", resume)
                }).getBoolean("result") }.getOrDefault(false)
            }
            pending = false
            if (!accepted) toast(R.string.voice_stale)
            else { paused = !resume; render(); after() }
        }
    }

    fun steer(text: String) {
        if (!attached || text.isBlank()) return
        scope.launch {
            val accepted = withContext(Dispatchers.IO) {
                runCatching { client.command("steer", Bundle().apply {
                    putString("conversationId", thread)
                    putString("turnId", turn)
                    putString("request", Json.encodeToString(TurnRequest.create(MessageSource.DIRECT, text)))
                }).getBoolean("result") }.getOrDefault(false)
            }
            if (accepted) change(true) else toast(R.string.voice_stale)
        }
    }

    private fun stop() {
        if (current !== this) return
        attached = false
        speech = false
        client.send("cancelTurn", Bundle().apply { putString("turnId", turn) })
        close()
    }

    fun close() {
        if (current !== this) return
        current = null
        dismissVoice?.invoke()
        dismissVoice = null
        attached = false
        scope.cancel()
        runCatching { context.unregisterReceiver(off) }
        runCatching { wm.removeViewImmediate(row) }
    }
}
