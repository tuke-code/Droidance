// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.app.*
import android.content.*
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.os.*
import android.provider.Settings
import android.view.*
import android.widget.*
import androidx.compose.runtime.mutableStateOf
import com.droidance.DroidanceApp
import com.droidance.R
import com.droidance.core.device.agent.device.IMainScreenControl
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.util.UUID

/** Started only after per-session consent from a visible activity. Never restored by Android. */
class LiveService : Service() {
    companion object {
        internal val running = mutableStateOf(false)
        private const val CHANNEL = "live_voice"
        private const val STOP = "com.droidance.live.STOP"
    }

    private val id = UUID.randomUUID().toString()
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val wm by lazy { getSystemService(WindowManager::class.java) }
    private val power by lazy { getSystemService(PowerManager::class.java) }
    private val keyguard by lazy { getSystemService(KeyguardManager::class.java) }
    private val client get() = (application as DroidanceApp).runtimeProcessClient
    private val panel by lazy { LinearLayout(this) }
    private val stats = LiveStats()
    private var showStats = false
    private var caption = ""
    private fun updateCaption(value: String) {
        scope.launch {
            caption = value.takeLast(90)
            if (!showStats) label.text = caption
        }
    }

    private val label by lazy { TextView(this) }
    private lateinit var layout: WindowManager.LayoutParams
    @Volatile private var bounds: Rect? = null
    @Volatile private var stopped = false
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private val off = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = end()
    }
    private fun end() {
        stopped = true
        scope.cancel()
        stopSelf()
    }

    private fun visible() = !stopped && bounds != null && power.isInteractive &&
        !keyguard.isKeyguardLocked && Settings.canDrawOverlays(this)

    private val control = object : IMainScreenControl.Stub() {
        override fun active(requestId: String) = id == requestId && visible()
        override fun clearTarget(requestId: String, x: Int, y: Int): Boolean =
            active(requestId) && bounds?.contains(x, y) == false
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == STOP || stopped) {
            end()
            return START_NOT_STICKY
        }
        if (running.value) return START_NOT_STICKY
        running.value = true
        val main = intent.getBooleanExtra("main", false)
        val title = getString(R.string.live_active, getString(if (main) R.string.voice_main else R.string.voice_virtual))
        scope.launch {
            try {
                foreground(title)
                client.stopSpeech()
                registerReceiver(off, IntentFilter(Intent.ACTION_SCREEN_OFF))
                showControls()
                withTimeout(2500) { while (bounds == null) delay(16) }
                check(visible())
                withContext(Dispatchers.IO) {
                    val settings = VoiceSettings.read(this@LiveService)
                    val combo = intent.getBooleanExtra("combo", false)
                    check(settings.route(combo) == intent.getStringExtra("route"))
                    val args = Bundle().apply {
                        putBinder("control", control)
                        putBoolean("main", main)
                        putString("id", id)
                    }
                    check(client.transfer("liveStart", args).getBoolean("ready"))
                    try {
                        val instructions = assets.open("rules/live_voice.md").bufferedReader().use { it.readText() }
                        withTimeoutOrNull(15 * 60_000L) {
                            val connected: suspend () -> Unit = {
                                withContext(Dispatchers.Main) {
                                    if (main) {
                                        MainControlIsland.started.emit(Unit)
                                        val foreground = (application as DroidanceApp).foregroundState.foreground
                                        check(withTimeoutOrNull(3000) { foreground.first { !it } } == false)
                                        delay(350)
                                        check(!foreground.value)
                                    }
                                    updateCaption(title)
                                }
                            }
                            if (combo) {
                                val extra = assets.open("rules/live_combo.md").bufferedReader().use { it.readText() }
                                ComboSession(this@LiveService, checkNotNull(settings.combo), settings.output, client, id,
                                    ::visible, ::confirm, stats, ::updateCaption).run(instructions + "\n" + extra, connected)
                            } else {
                                LiveSession(checkNotNull(settings.live), client, id, ::visible, ::confirm,
                                    stats = stats, caption = ::updateCaption).run(instructions, connected)
                            }
                        }
                    } finally {
                        stopped = true
                        runCatching { client.transfer("liveEnd", Bundle().apply { putString("id", id) }) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Toast.makeText(this@LiveService, R.string.live_failed, Toast.LENGTH_LONG).show()
            } finally { end() }
        }
        return START_NOT_STICKY
    }

    private fun foreground(title: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.speech_models_live),
            NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0, Intent(this, LiveService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE)
        startForeground(8037, Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_live_mic)
            .setContentTitle(title).setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.live_stop), stop).build()).build())
    }

    private fun button(textId: Int, click: () -> Unit) = TextView(this).apply {
        setText(textId)
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        setPadding(dp(12), 0, dp(12), 0)
        minHeight = dp(48)
        filterTouchesWhenObscured = true
        setOnClickListener { click() }
    }

    private fun showControls() {
        panel.orientation = LinearLayout.VERTICAL
        panel.gravity = Gravity.CENTER
        panel.background = GradientDrawable().apply { setColor(Color.rgb(20, 21, 24)); cornerRadius = dp(24).toFloat() }
        val row = LinearLayout(this)
        label.setText(R.string.live_connecting)
        label.setTextColor(Color.WHITE)
        label.gravity = Gravity.CENTER
        label.setPadding(dp(16), 0, dp(6), 0)
        label.maxLines = 2
        label.maxWidth = minOf(dp(232), resources.displayMetrics.widthPixels - dp(128)).coerceAtLeast(dp(80))
        label.ellipsize = android.text.TextUtils.TruncateAt.END
        label.setOnLongClickListener {
            showStats = !showStats
            if (!showStats) label.text = caption
            true
        }
        scope.launch {
            while (isActive) {
                if (showStats) {
                    val frames = stats.frames
                    label.text = getString(R.string.live_metrics, frames?.samples ?: 0, stats.images.get(),
                        stats.actions.get(), stats.actionMs, stats.reused.get(), stats.speculative.get())
                }
                delay(500)
            }
        }
        label.setOnClickListener {
            layout.gravity = (if (layout.gravity and Gravity.VERTICAL_GRAVITY_MASK == Gravity.BOTTOM)
                Gravity.TOP else Gravity.BOTTOM) or Gravity.CENTER_HORIZONTAL
            wm.updateViewLayout(panel, layout)
        }
        row.addView(label, -2, dp(48))
        row.addView(button(R.string.live_stop, ::end).apply { setTextColor(Color.rgb(255, 166, 158)) })
        panel.addView(row)
        layout = WindowManager.LayoutParams(-2, -2, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_SECURE,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y = dp(60) }
        panel.viewTreeObserver.addOnPreDrawListener {
            val pos = IntArray(2)
            panel.getLocationOnScreen(pos)
            bounds = Rect(pos[0], pos[1], pos[0] + panel.width, pos[1] + panel.height)
            true
        }
        panel.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) { bounds = null; end() }
        })
        wm.addView(panel, layout)
    }

    private suspend fun confirm(call: LiveEvent.Call, jpeg: ByteArray): Boolean = withContext(Dispatchers.Main) {
        val answer = CompletableDeferred<Boolean>()
        val prompt = LinearLayout(this@LiveService).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        val args = call.arguments
        val description = when (call.name) {
            "tap" -> getString(R.string.live_tap)
            "swipe" -> getString(R.string.live_swipe)
            "back" -> getString(R.string.live_back)
            else -> getString(R.string.live_text, args.getString("text"))
        }
        val review = getString(R.string.live_review, description, args.getString("reason"))
        val preview = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inMutable = true })
        try {
            if (args.has("x")) {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.rgb(255, 80, 55)
                    strokeWidth = preview.width / 65f
                }
                val canvas = Canvas(preview)
                fun x(key: String) = args.getInt(key) * preview.width / 1000f
                fun y(key: String) = args.getInt(key) * preview.height / 1000f
                canvas.drawCircle(x("x"), y("y"), preview.width / 30f, paint)
                if (args.has("toX")) canvas.drawLine(x("x"), y("y"), x("toX"), y("toY"), paint)
            }
            prompt.addView(ImageView(this@LiveService).apply { setImageBitmap(preview) },
                dp(240), minOf(dp(250), resources.displayMetrics.heightPixels / 4))
            prompt.addView(ScrollView(this@LiveService).apply {
                addView(TextView(this@LiveService).apply { text = review; setTextColor(Color.WHITE); gravity = Gravity.CENTER })
            }, dp(220), dp(72))
            val buttons = LinearLayout(this@LiveService)
            buttons.addView(button(R.string.live_reject) { answer.complete(false) })
            buttons.addView(button(R.string.live_accept) { answer.complete(true) })
            prompt.addView(buttons)
            panel.addView(prompt)
            answer.await()
        } finally {
            panel.removeView(prompt)
            preview.recycle()
        }
    }

    override fun onDestroy() {
        stopped = true
        running.value = false
        scope.cancel()
        runCatching { unregisterReceiver(off) }
        if (panel.isAttachedToWindow) wm.removeViewImmediate(panel)
        super.onDestroy()
    }
}
