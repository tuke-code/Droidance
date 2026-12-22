// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.app.*
import android.content.*
import android.os.PowerManager
import android.widget.Toast
import androidx.compose.runtime.mutableStateOf
import com.droidance.DroidanceApp
import com.droidance.R
import com.droidance.core.agent.device.ExecutionSpace
import com.droidance.core.device.agent.device.IMainScreenControl
import com.droidance.ui.viewmodel.ComposerModelOption
import com.droidance.ui.viewmodel.ComposerPreferences
import com.droidance.ui.viewmodel.composerModelPlan
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import com.droidance.core.agent.UserInteractionKind
import com.droidance.core.agent.UserInteractionState

/** Started only after per-session consent from a visible activity. Never restored by Android. */
class LiveService : Service() {
    companion object {
        internal val moveIsland = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        internal val running = mutableStateOf(false)
        private const val CHANNEL = "live_voice"
        private const val STOP = "com.droidance.live.STOP"
    }

    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val power by lazy { getSystemService(PowerManager::class.java) }
    private val keyguard by lazy { getSystemService(KeyguardManager::class.java) }
    private val client get() = (application as DroidanceApp).runtimeProcessClient
    private val panel by lazy { SubtitleIsland(this, live = true) }
    private val controls = LiveControls()
    private var connectedOnce = false
    private val timing = ComboTiming()
    private var showStats = false
    private var caption = ""
    private var transcript = ""
    private var controlPending = false
    private fun updateCaption(value: String) {
        scope.launch {
            caption = value
            if (!showStats) panel.showCaption(caption)
        }
    }

    private fun updateTranscript(value: String) {
        scope.launch {
            transcript = value
            if (!showStats) panel.showTranscript(transcript)
        }
    }

    private val label get() = panel.caption
    private val island by lazy { ShellControlIsland(this, client, panel, ::end) }
    @Volatile private var stopped = false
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
                val settings = withContext(Dispatchers.IO) {
                    VoiceSettings.read(this@LiveService).also { check(it.ready(this@LiveService)) }
                }
                check(settings.route == intent.getStringExtra("route"))
                showControls()
                withTimeout(2500) { while (!island.visible) delay(16) }
                check(visible())
                withContext(Dispatchers.IO) {
                    val connected: suspend () -> Unit = {
                        withContext(Dispatchers.Main) main@{
                            if (connectedOnce) return@main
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
                        val thread = requireNotNull(intent.getStringExtra("thread")).also { require(it.isNotBlank()) }
                        val current = intent.getStringExtra("provider")?.let {
                            ComposerModelOption(it, it, requireNotNull(intent.getStringExtra("model")))
                        }
                        val configs = voiceProviders(this@LiveService).getEnabledConfigs()
                        check(configs.isNotEmpty())
                        val plan = composerModelPlan(ComposerPreferences(current), configs)
                        ComboSession(this@LiveService, settings, client, thread, plan, control, { authorizedRequest = it; scope.launch { render() } },
                            ::visible, ::updateCaption, ::updateTranscript, getString(R.string.voice_stale),
                            getString(R.string.voice_synthesis_failed), getString(R.string.live_agent_failed), controls, timing).run(connected)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (failure: SystemRecognitionFailure) {
                Toast.makeText(this@LiveService, failure.messageId, Toast.LENGTH_LONG).show()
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

    private fun controllableTurn(): String? {
        val turn = authorizedRequest?.let { "turn:$it" } ?: return null
        if (client.currentTaskExecutionSpace.value != ExecutionSpace.MAIN_SCREEN) return null
        val prompt = client.userInteractionRequest.value?.takeIf { it.state == UserInteractionState.PENDING }
        if (prompt != null && (prompt.turnId != turn || prompt.kind != UserInteractionKind.DEVICE_TAKEOVER)) return null
        return turn
    }

    private fun render() {
        val mic = controls.microphone.value
        val active = authorizedRequest != null && client.currentTaskExecutionSpace.value == ExecutionSpace.MAIN_SCREEN
        val paused = active && client.isPaused.value
        island.paused = paused
        panel.render(mic, controls.speaker.value, paused, when {
            paused -> R.string.voice_paused
            !connectedOnce -> R.string.live_connecting
            active -> R.string.island_working
            !mic -> R.string.island_muted
            else -> R.string.island_listening
        }, manualControl = controllableTurn() != null,
            liveTaskTitle = if (active) client.currentTaskTitle.value else "")
        panel.resume.isEnabled = !controlPending
        island.resize()
    }

    private fun showControls() {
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
        scope.launch {
            combine(client.isPaused, client.userInteractionRequest, client.currentTaskExecutionSpace,
                client.currentTaskTitle) { _, _, _, _ -> Unit }.collect { render() }
        }
        panel.resume.setOnClickListener {
            val turn = controllableTurn() ?: return@setOnClickListener
            if (!visible() || controlPending) return@setOnClickListener
            val resume = client.isPaused.value
            controlPending = true
            render()
            scope.launch {
                val accepted = withContext(Dispatchers.IO) {
                    runCatching {
                        visible() && controllableTurn() == turn && client.command("mainControl", android.os.Bundle().apply {
                            putString("turnId", turn)
                            putBoolean("resume", resume)
                        }).getBoolean("result")
                    }.getOrDefault(false)
                }
                controlPending = false
                render()
                if (authorizedRequest?.let { "turn:$it" } == turn) {
                    updateCaption(getString(when {
                        !accepted -> R.string.voice_stale
                        resume -> R.string.manual_takeover_resumed_action
                        else -> R.string.manual_takeover_waiting_action
                    }))
                }
            }
        }
        panel.end.setOnClickListener { end() }
        render()
        panel.showCaption(getString(R.string.live_connecting))
        label.setOnLongClickListener {
            showStats = !showStats
            panel.showTranscript(if (showStats) "" else transcript)
            if (!showStats) panel.showCaption(caption)
            true
        }
        scope.launch {
            while (isActive) {
                if (showStats) panel.showCaption(getString(R.string.combo_metrics, *timing.values()))
                delay(500)
            }
        }
        label.setOnClickListener { island.move() }
        island.show(scope)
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
