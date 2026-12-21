// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.app.*
import android.content.*
import android.graphics.*
import android.os.*
import android.view.*
import android.widget.*
import androidx.compose.runtime.mutableStateOf
import com.droidance.DroidanceApp
import com.droidance.core.model.llm.models.ProviderConfig
import com.droidance.R
import com.droidance.ui.viewmodel.ComposerModelOption
import com.droidance.ui.viewmodel.ComposerPreferences
import com.droidance.ui.viewmodel.composerModelPlan
import com.droidance.core.device.agent.device.IMainScreenControl
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.util.UUID

internal fun VoiceSettings.comboPlan(current: ComposerModelOption?, configs: List<ProviderConfig>) =
    composerModelPlan(ComposerPreferences(when (liveMode) {
        LiveMode.COMBO -> current
        LiveMode.FIXED -> ComposerModelOption(fixedProviderId, fixedProviderId, fixedModelId)
        LiveMode.REALTIME -> error("Full duplex uses a voice model")
    }), configs)

/** Started only after per-session consent from a visible activity. Never restored by Android. */
class LiveService : Service() {
    companion object {
        internal val moveIsland = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        internal val running = mutableStateOf(false)
        private const val CHANNEL = "live_voice"
        private const val STOP = "com.droidance.live.STOP"
    }

    private val id = UUID.randomUUID().toString()
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val power by lazy { getSystemService(PowerManager::class.java) }
    private val keyguard by lazy { getSystemService(KeyguardManager::class.java) }
    private val client get() = (application as DroidanceApp).runtimeProcessClient
    private val panel by lazy { SubtitleIsland(this, live = true) }
    private val controls = LiveControls()
    private var connectedOnce = false
    private val stats = LiveStats()
    private val timing = ComboTiming()
    private var showStats = false
    private var caption = ""
    private fun updateCaption(value: String) {
        scope.launch {
            caption = value.takeLast(90)
            if (!showStats) panel.showCaption(caption)
        }
    }

    private val label get() = panel.caption
    private val island by lazy { ShellControlIsland(this, client, panel, ::end) }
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

    private fun visible() = !stopped && island.visible && power.isInteractive &&
        !keyguard.isKeyguardLocked

    @Volatile private var authorizedRequest: String? = null
    private val control = object : IMainScreenControl.Stub() {
        override fun active(requestId: String) = authorizedRequest == requestId && visible()
        override fun clearTarget(requestId: String, x: Int, y: Int): Boolean {
            return active(requestId) && island.avoid(x, y)
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == STOP || stopped) {
            end()
            return START_NOT_STICKY
        }
        if (running.value) return START_NOT_STICKY
        running.value = true
        val title = getString(R.string.live_active, getString(R.string.voice_main))
        scope.launch {
            try {
                foreground(title)
                client.stopSpeech()
                registerReceiver(off, IntentFilter(Intent.ACTION_SCREEN_OFF))
                val settings = withContext(Dispatchers.IO) { VoiceSettings.read(this@LiveService) }
                check(settings.configured)
                check(settings.route == intent.getStringExtra("route"))
                val combo = settings.liveMode != LiveMode.REALTIME
                showControls(combo)
                withTimeout(2500) { while (!island.visible) delay(16) }
                check(visible())
                withContext(Dispatchers.IO) {
                    val connected: suspend () -> Unit = {
                        withContext(Dispatchers.Main) {
                            if (connectedOnce) return@withContext
                            MainControlIsland.started.emit(Unit)
                            val foreground = (application as DroidanceApp).foregroundState.foreground
                            check(withTimeoutOrNull(3000) { foreground.first { !it } } == false)
                            delay(350)
                            check(!foreground.value)
                            connectedOnce = true
                            render()
                            updateCaption("")
                        }
                    }
                    withTimeoutOrNull(15 * 60_000L) {
                        if (combo) {
                            val thread = requireNotNull(intent.getStringExtra("thread")).also { require(it.isNotBlank()) }
                            val current = intent.getStringExtra("provider")?.let {
                                ComposerModelOption(it, it, requireNotNull(intent.getStringExtra("model")))
                            }
                            val configs = voiceProviders(this@LiveService).getEnabledConfigs()
                            check(configs.isNotEmpty())
                            val plan = settings.comboPlan(current, configs)
                            ComboSession(this@LiveService, settings, client, thread, plan, control, { authorizedRequest = it },
                                ::visible, ::updateCaption, getString(R.string.voice_stale),
                                getString(R.string.voice_synthesis_failed), getString(R.string.live_agent_failed), controls, timing).run(connected)
                        } else {
                            authorizedRequest = id
                            val args = Bundle().apply {
                                putBinder("control", control)
                                putBoolean("main", true)
                                putString("id", id)
                            }
                            check(client.transfer("liveStart", args).getBoolean("ready"))
                            try {
                                val instructions = assets.open("rules/live_voice.md").bufferedReader().use { it.readText() }
                                LiveSession(checkNotNull(settings.realtime), client, id,
                                    ::visible, ::confirm, stats = stats, caption = ::updateCaption,
                                    controls = controls).run(instructions, connected)
                            } finally {
                                authorizedRequest = null
                                runCatching { client.transfer("liveEnd", Bundle().apply { putString("id", id) }) }
                            }
                        }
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

    private fun render() {
        val mic = controls.microphone.value
        panel.render(mic, controls.speaker.value, false, when {
            !connectedOnce -> R.string.live_connecting
            !mic -> R.string.island_muted
            else -> R.string.island_listening
        })
        island.resize()
    }

    private fun showControls(combo: Boolean) {
        panel.changed = island::resize
        scope.launch { moveIsland.collect { island.move() } }
        panel.mic.setOnClickListener {
            controls.microphone.value = !controls.microphone.value
            render()
        }
        panel.sound.setOnClickListener {
            controls.speaker.value = !controls.speaker.value
            render()
        }
        panel.end.setOnClickListener { end() }
        render()
        panel.showCaption(getString(R.string.live_connecting))
        label.setOnLongClickListener {
            showStats = !showStats
            if (!showStats) panel.showCaption(caption)
            true
        }
        scope.launch {
            while (isActive) {
                if (showStats) {
                    val frames = stats.frames
                    panel.showCaption(if (combo) getString(R.string.combo_metrics, *timing.values())
                        else getString(R.string.live_metrics, frames?.samples ?: 0, stats.images.get(),
                        stats.actions.get(), stats.actionMs))
                }
                delay(500)
            }
        }
        label.setOnClickListener { island.move() }
        island.show(scope)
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
            island.resize()
            answer.await()
        } finally {
            panel.removeView(prompt)
            island.resize()
            preview.recycle()
        }
    }

    override fun onDestroy() {
        stopped = true
        running.value = false
        scope.cancel()
        runCatching { unregisterReceiver(off) }
        island.close()
        super.onDestroy()
    }
}
