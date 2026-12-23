// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.widget.Toast
import androidx.compose.runtime.mutableStateOf
import com.droidance.DroidanceApp
import com.droidance.R
import com.droidance.core.agent.LiveInput
import com.droidance.core.agent.device.ExecutionSpace
import com.droidance.core.device.agent.device.IMainScreenControl
import com.droidance.ui.viewmodel.ComposerModelOption
import com.droidance.ui.viewmodel.ComposerPreferences
import com.droidance.ui.viewmodel.composerModelPlan
import com.droidance.voice.skydive.SkydivePhase
import com.droidance.voice.skydive.SkydiveSession
import com.droidance.voice.skydive.SkydiveUiState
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
    @Volatile private var skydiveMode = false
    @Volatile private var skydiveSession: SkydiveSession? = null
    @Volatile private var skydiveState = SkydiveUiState()
    private var skydiveSpeakerJob: Job? = null
    private var skydiveTts: SystemSpeaker? = null
    private var lastSpokenLabel = ""
    private fun stopSkydiveSpeech() {
        skydiveSpeakerJob?.cancel()
        skydiveSpeakerJob = null
    }
    private fun speakSkydiveFallback(settings: VoiceSettings, text: String) {
        val clean = text.trim()
        if (!controls.speaker.value || clean.isEmpty() || !visible()) return
        if (clean == lastSpokenLabel) return
        scope.launch {
            stopSkydiveSpeech()
            skydiveSpeakerJob = launch(Dispatchers.IO) {
                // Coalesce rapid label updates so TTS doesn't cancel before speaking the first word.
                delay(150L)
                if (!controls.speaker.value || !visible()) return@launch
                try {
                    lastSpokenLabel = clean
                    if (settings.systemPlayback) {
                        val speaker = skydiveTts ?: SystemSpeaker(
                            this@LiveService,
                            settings.skydiveSystemSpeed,
                            communicationUsage = true
                        ).also { skydiveTts = it }
                        speaker.speak(clean)
                    } else if (settings.outputReady(this@LiveService)) {
                        speakReply(this@LiveService, settings.copy(systemSpeed = settings.skydiveSystemSpeed), clean)
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // Keep visual caption running even if local/cloud TTS fails.
                }
            }
        }
    }
    private fun syncStage() {
        if (showStats) return
        if (skydiveMode) {
            val state = skydiveState
            val (text, primary, secondary) = when {
                state.paused -> Triple(getString(R.string.island_hint_paused), false, true)
                !connectedOnce || state.phase == SkydivePhase.CONNECTING ->
                    Triple(getString(R.string.island_hint_skydive_connecting), false, true)
                state.touching || state.phase == SkydivePhase.WAITING_TOUCH ->
                    Triple(getString(R.string.island_hint_touching), false, true)
                state.caption.isNotBlank() -> Triple(state.caption, true, false)
                state.phase == SkydivePhase.OPERATING && state.actionLabel.isNotBlank() ->
                    Triple(state.actionLabel, false, false)
                !controls.microphone.value -> Triple(getString(R.string.island_hint_muted), false, true)
                state.transcript.isNotBlank() -> Triple(state.transcript, false, false)
                else -> Triple(getString(R.string.island_hint_listening), false, true)
            }
            panel.showStage(text, primary = primary, secondary = secondary)
            return
        }
        val active = authorizedRequest != null && client.currentTaskExecutionSpace.value == ExecutionSpace.MAIN_SCREEN
        val paused = active && client.isPaused.value
        val holdReason = client.liveHoldReason.value
        val (text, primary, secondary) = when {
            paused -> Triple(getString(R.string.island_hint_paused), false, true)
            !connectedOnce -> Triple(getString(R.string.island_hint_connecting), false, true)
            active && holdReason == LiveInput.HoldReason.TOUCH.name ->
                Triple(getString(R.string.island_hint_touching), false, true)
            active && holdReason == LiveInput.HoldReason.VOICE.name && transcript.isNotBlank() ->
                Triple(transcript, false, false)
            caption.isNotBlank() -> Triple(caption, true, false)
            active -> Triple(getString(R.string.island_hint_working), false, true)
            !controls.microphone.value -> Triple(getString(R.string.island_hint_muted), false, true)
            transcript.isNotBlank() -> Triple(transcript, false, false)
            else -> Triple(getString(R.string.island_hint_listening), false, true)
        }
        panel.showStage(text, primary = primary, secondary = secondary)
    }

    private fun updateCaption(value: String) {
        scope.launch {
            caption = value
            syncStage()
        }
    }

    private fun updateTranscript(value: String) {
        scope.launch {
            transcript = value
            syncStage()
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
        val isSkydive = intent.getStringExtra("route") == "skydive"
        skydiveMode = isSkydive
        val title = getString(
            R.string.live_active,
            getString(if (isSkydive) R.string.live_mode_skydive else R.string.voice_main)
        )
        scope.launch {
            try {
                foreground(title)
                client.stopSpeech()
                registerReceiver(off, IntentFilter(Intent.ACTION_SCREEN_OFF))
                val settings = withContext(Dispatchers.IO) {
                    VoiceSettings.read(this@LiveService).also { check(it.ready(this@LiveService)) }
                }
                check(settings.route == intent.getStringExtra("route"))
                if (isSkydive) {
                    controls.microphone.value = true
                    controls.speaker.value = settings.skydiveReadReplies
                }
                showControls()
                withTimeout(2500) { while (!island.visible) delay(16) }
                check(visible())
                withContext(Dispatchers.IO) {
                    val connected: suspend () -> Unit = {
                        withContext(Dispatchers.Main) main@{
                            if (connectedOnce) return@main
                            MainControlIsland.started.emit(Unit)
                            if (!isSkydive) {
                                val foreground = (application as DroidanceApp).foregroundState.foreground
                                check(withTimeoutOrNull(3000) { foreground.first { !it } } == false)
                                delay(350)
                                check(!foreground.value)
                            }
                            connectedOnce = true
                            render()
                            updateCaption("")
                        }
                    }
                    if (isSkydive) {
                        val thread = requireNotNull(intent.getStringExtra("thread")).also { require(it.isNotBlank()) }
                        val session = SkydiveSession(
                            context = this@LiveService,
                            client = client,
                            threadId = thread,
                            control = control,
                            bindRequest = { authorizedRequest = it; scope.launch { render() } },
                            showPointer = true,
                            controls = controls,
                            settings = settings,
                            onState = { next ->
                                scope.launch {
                                    val warnMonitor = skydiveState.touchMonitorAvailable && !next.touchMonitorAvailable
                                    skydiveState = next
                                    if (warnMonitor) {
                                        Toast.makeText(this@LiveService, R.string.skydive_touch_monitor_unavailable, Toast.LENGTH_LONG).show()
                                    }
                                    render()
                                    updateTranscript(next.transcript)
                                    updateCaption(next.caption)
                                }
                            },
                            onToast = { resId ->
                                scope.launch {
                                    Toast.makeText(this@LiveService, resId, Toast.LENGTH_LONG).show()
                                }
                            },
                            onSpeakFallback = { text -> speakSkydiveFallback(settings, text) },
                            onStopSpeakFallback = { scope.launch { stopSkydiveSpeech() } }
                        )
                        skydiveSession = session
                        try {
                            withTimeoutOrNull(15 * 60_000L) { session.run(connected) }
                        } finally {
                            skydiveSession = null
                        }
                    } else {
                        withTimeoutOrNull(15 * 60_000L) {
                            val thread = requireNotNull(intent.getStringExtra("thread")).also { require(it.isNotBlank()) }
                            val current = if (settings.customProviderId.isNotBlank() && settings.customModelId.isNotBlank()) {
                                ComposerModelOption(settings.customProviderId, settings.customProviderId, settings.customModelId)
                            } else intent.getStringExtra("provider")?.let {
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
        val notification = Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_live_mic)
            .setContentTitle(title).setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.live_stop), stop).build()).build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(8037, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(8037, notification)
        }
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
        if (skydiveMode) {
            val state = skydiveState
            val paused = state.paused
            island.paused = paused
            val statusRes = when {
                paused -> R.string.voice_paused
                !connectedOnce || state.phase == SkydivePhase.CONNECTING -> R.string.live_connecting
                state.touching || state.phase == SkydivePhase.WAITING_TOUCH -> R.string.island_state_takeover
                state.phase == SkydivePhase.OPERATING -> R.string.island_working
                !mic -> R.string.island_muted
                else -> R.string.island_listening
            }
            panel.render(
                listening = mic,
                reading = controls.speaker.value,
                paused = paused,
                state = statusRes,
                manualControl = true,
                liveTaskTitle = "",
                showSound = true
            )
            panel.resume.isEnabled = state.connected
            panel.showPlan(emptyList())
            syncStage()
            island.resize()
            return
        }
        val active = authorizedRequest != null && client.currentTaskExecutionSpace.value == ExecutionSpace.MAIN_SCREEN
        val paused = active && client.isPaused.value
        island.paused = paused
        panel.render(mic, controls.speaker.value, paused, when {
            paused -> R.string.voice_paused
            !connectedOnce -> R.string.live_connecting
            active && client.liveHoldReason.value == LiveInput.HoldReason.TOUCH.name -> R.string.island_state_takeover
            active && client.liveHoldReason.value == LiveInput.HoldReason.VOICE.name -> R.string.island_listening
            active -> R.string.island_working
            !mic -> R.string.island_muted
            else -> R.string.island_listening
        }, manualControl = controllableTurn() != null,
            liveTaskTitle = "")
        panel.resume.isEnabled = !controlPending
        panel.showPlan(emptyList())
        syncStage()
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
                client.currentTaskTitle, client.liveHoldReason) { _, _, _, _, _ -> Unit }.collect { render() }
        }
        scope.launch {
            client.taskPlan.collect { render() }
        }
        panel.resume.setOnClickListener {
            if (skydiveMode) {
                skydiveSession?.togglePause(scope)
                return@setOnClickListener
            }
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
                if (showStats) {
                    val m = timing.values()
                    panel.showCaption(getString(R.string.combo_metrics, m[0], m[1], m[2], m[3]))
                }
                delay(500)
            }
        }
        label.setOnClickListener { island.move() }
        island.show(scope)
    }

    override fun onDestroy() {
        stopped = true
        running.value = false
        stopSkydiveSpeech()
        runCatching { skydiveTts?.close() }
        skydiveTts = null
        scope.cancel()
        runCatching { unregisterReceiver(off) }
        island.close()
        super.onDestroy()
    }
}
