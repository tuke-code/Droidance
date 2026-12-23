// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice.skydive

import android.content.Context
import android.os.Bundle
import com.droidance.R
import com.droidance.core.device.agent.device.ILiveDeviceSession
import com.droidance.core.device.agent.device.IMainScreenControl
import com.droidance.runtime.RuntimeProcessClient
import com.droidance.voice.LiveControls
import com.droidance.voice.VoiceSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

internal enum class SkydivePhase {
    CONNECTING,
    LISTENING,
    OPERATING,
    WAITING_TOUCH,
    PAUSED
}

internal data class SkydiveUiState(
    val phase: SkydivePhase = SkydivePhase.CONNECTING,
    val transcript: String = "",
    val caption: String = "",
    val actionLabel: String = "",
    val paused: Boolean = false,
    val touching: Boolean = false,
    val touchMonitorAvailable: Boolean = true,
    val connected: Boolean = false
)

/**
 * Coordinates one live Skydive session:
 * - Shell sidecar video stream + restricted device lease (zero MediaProjection)
 * - Full-duplex WebRTC peer (mic + native GPT Live voice playout)
 * - Pure-Kotlin protocol + persistent Droidance conversation history records
 */
internal class SkydiveSession(
    private val context: Context,
    private val client: RuntimeProcessClient,
    private val threadId: String,
    private val control: IMainScreenControl,
    private val bindRequest: (String?) -> Unit,
    private val showPointer: Boolean,
    private val controls: LiveControls,
    private val settings: VoiceSettings = VoiceSettings(),
    private val onState: (SkydiveUiState) -> Unit,
    private val onToast: (Int) -> Unit,
    private val onSpeakFallback: (String) -> Unit = {},
    private val onStopSpeakFallback: () -> Unit = {}
) {
    private val sessionId = "skydive-${UUID.randomUUID()}"
    private val turnId = "turn:$sessionId"
    private val frames = SkydiveFrameRegistry()
    private val windowEpoch = AtomicInteger(0)
    private val authorityEpoch = AtomicInteger(0)
    private val pauseLock = Mutex()
    @Volatile private var pauseRequested = false
    @Volatile private var activeProtocol: SkydiveProtocol? = null
    private data class QueuedLog(
        val atMs: Long,
        val kind: String,
        val text: String,
        val code: String? = null
    )

    private val historyLock = Mutex()
    private val historyQueue = ConcurrentLinkedQueue<QueuedLog>()
    private val timelineEntries = mutableListOf<Pair<String, String>>()
    private val startedAtMs = System.currentTimeMillis()
    private val actionCount = AtomicInteger(0)
    private val assistantLog = mutableListOf<String>()
    private val timeFormat = ThreadLocal.withInitial { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    @Volatile private var historyStarted = false
    @Volatile private var lastUserTranscript = ""
    @Volatile private var lastUserTranscriptAt = 0L
    @Volatile private var captionClearJob: Job? = null
    @Volatile private var deviceWidth = context.resources.displayMetrics.widthPixels
    @Volatile private var deviceHeight = context.resources.displayMetrics.heightPixels
    @Volatile private var device: ILiveDeviceSession? = null
    @Volatile private var peer: SkydivePeer? = null
    @Volatile private var uiState = SkydiveUiState()
    private var lastOperatingAt = 0L

    private fun updateState(transform: (SkydiveUiState) -> SkydiveUiState) {
        val next = transform(uiState)
        uiState = next
        onState(next)
    }

    private suspend fun sendHistory(event: String, text: String, status: String? = null, durationMs: Long = -1L, code: String? = null) {
        historyLock.withLock {
            withContext(Dispatchers.IO) {
                runCatching {
                    client.command(
                        "liveHistory",
                        Bundle().apply {
                            putString("threadId", threadId)
                            putString("turnId", turnId)
                            putString("event", event)
                            putString("text", text)
                            if (status != null) putString("status", status)
                            if (durationMs >= 0L) putLong("durationMs", durationMs)
                            if (code != null) putString("code", code)
                        }
                    )
                }.onFailure { err ->
                    android.util.Log.w("SkydiveSession", "liveHistory($event) failed: ${err.message}")
                }
            }
        }
    }

    private fun recordHistory(
        @Suppress("UNUSED_PARAMETER") scope: CoroutineScope,
        event: String,
        text: String,
        @Suppress("UNUSED_PARAMETER") status: String? = null,
        @Suppress("UNUSED_PARAMETER") durationMs: Long = -1L,
        code: String? = null
    ) {
        if (!historyStarted && event != "start") return
        val clean = text.trim()
        if (clean.isEmpty()) return
        val stamp = timeFormat.get()?.format(Date()).orEmpty()
        synchronized(timelineEntries) {
            val tag = when {
                event == "user" -> context.getString(R.string.skydive_history_user)
                code == "skydive_action" -> context.getString(R.string.skydive_history_action)
                else -> context.getString(R.string.skydive_history_live)
            }
            val key = "$tag|$clean"
            // Coalesce consecutive identical actions into a compact counter (e.g. 点击 ×4).
            if (code == "skydive_action" && timelineEntries.lastOrNull()?.first == key) {
                val prev = timelineEntries.removeAt(timelineEntries.lastIndex).second
                val base = prev.substringBeforeLast(" ×")
                val count = prev.substringAfterLast(" ×", "1").toIntOrNull()?.plus(1) ?: 2
                timelineEntries += key to "$base ×$count"
            } else {
                timelineEntries += key to "$stamp  $tag  $clean"
                if (timelineEntries.size > 200) timelineEntries.removeAt(0)
            }
        }
        // Hot path: lock-free memory enqueue only (<0.01ms). Never block Skydive actions with Binder IPC.
        historyQueue.offer(QueuedLog(System.currentTimeMillis(), event, clean, code))
        while (historyQueue.size > 256) historyQueue.poll()
    }

    private suspend fun flushHistoryQueue() {
        if (!historyStarted || historyQueue.isEmpty()) return
        val batch = mutableListOf<QueuedLog>()
        while (true) {
            val item = historyQueue.poll() ?: break
            batch += item
        }
        if (batch.isEmpty()) return
        // Coalesce consecutive identical action logs before flushing over Binder IPC.
        val compact = mutableListOf<QueuedLog>()
        for (entry in batch) {
            val last = compact.lastOrNull()
            if (entry.code == "skydive_action" && last != null &&
                last.code == "skydive_action" && last.text.substringBeforeLast(" ×") == entry.text
            ) {
                val count = last.text.substringAfterLast(" ×", "1").toIntOrNull()?.plus(1) ?: 2
                compact[compact.lastIndex] = last.copy(text = "${entry.text} ×$count")
            } else {
                compact += entry
            }
        }
        for (entry in compact) {
            sendHistory(entry.kind, entry.text, code = entry.code)
        }
    }

    private fun recordAssistantLine(scope: CoroutineScope, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val isNew = synchronized(assistantLog) {
            if (assistantLog.lastOrNull() == clean) {
                false
            } else {
                assistantLog += clean
                if (assistantLog.size > 40) assistantLog.removeAt(0)
                true
            }
        }
        if (isNew) {
            recordHistory(scope, "notice", clean, code = "skydive_reply")
        }
    }

    private fun showTransientCaption(scope: CoroutineScope, text: String, speak: Boolean) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        captionClearJob?.cancel()
        updateState { it.copy(caption = clean) }
        recordAssistantLine(scope, clean)
        if (speak && controls.speaker.value && peer?.hasRemoteAudio != true) {
            onSpeakFallback(clean)
        }
        captionClearJob = scope.launch {
            delay(5_000L)
            updateState { it.copy(caption = "", transcript = "", actionLabel = "") }
        }
    }

    private fun recordUserUtterance(scope: CoroutineScope, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val now = System.currentTimeMillis()
        if (clean == lastUserTranscript && now - lastUserTranscriptAt in 0L..2_500L) return
        lastUserTranscript = clean
        lastUserTranscriptAt = now
        updateState { it.copy(transcript = clean) }
        recordHistory(scope, "user", clean)
    }

    private fun tryFastLabelBypass(scope: CoroutineScope, raw: String): Boolean {
        val typeHint = if ("\"computer.label.updated\"" in raw) "computer.label.updated"
        else if ("\"input_audio_transcription.completed\"" in raw) "conversation.item.input_audio_transcription.completed"
        else if ("\"response.audio_transcript.done\"" in raw) "response.audio_transcript.done"
        else return false
        val obj = runCatching { org.json.JSONObject(raw) }.getOrNull() ?: return false
        if (obj.optString("type") != typeHint) return false
        return when (typeHint) {
            "computer.label.updated" -> {
                val label = obj.optJSONObject("label")?.optString("text")?.ifBlank { null }
                    ?: (obj.opt("label") as? String)
                    ?: obj.optString("text")
                if (label.isNotBlank() && label.length <= 8192) {
                    showTransientCaption(scope, label, speak = true)
                }
                true
            }
            "conversation.item.input_audio_transcription.completed" -> {
                val t = obj.optString("transcript").trim()
                if (t.isNotEmpty()) {
                    recordUserUtterance(scope, t)
                }
                true
            }
            "response.audio_transcript.done" -> {
                val t = obj.optString("transcript").trim()
                if (t.isNotEmpty()) showTransientCaption(scope, t, speak = true)
                true
            }
            else -> false
        }
    }

    private fun syncEpochsFromDevice(session: ILiveDeviceSession): Boolean {
        val bundle = runCatching { session.state() }.getOrNull() ?: return false
        if (!bundle.getBoolean("alive", false)) return false
        val nextWindow = bundle.getInt("inputWindow", windowEpoch.get())
        val nextAuthority = bundle.getInt("authorityEpoch", authorityEpoch.get())
        val prevAuthority = authorityEpoch.getAndUpdate { maxOf(it, nextAuthority) }
        windowEpoch.updateAndGet { maxOf(it, nextWindow) }
        if (nextAuthority > prevAuthority) {
            frames.clear()
            activeProtocol?.interrupt(cleanVoiceStop = false, reason = "sync_authority:$prevAuthority->$nextAuthority")
        }
        return true
    }

    private fun refreshDeviceSnapshot(session: ILiveDeviceSession): Boolean {
        val bundle = runCatching { session.state() }.getOrNull() ?: return false
        if (!bundle.getBoolean("alive", false)) return false
        val w = bundle.getInt("width", deviceWidth)
        val h = bundle.getInt("height", deviceHeight)
        val nextEpoch = bundle.getInt("inputWindow", windowEpoch.get())
        val nextAuthority = bundle.getInt("authorityEpoch", authorityEpoch.get())
        val touching = bundle.getBoolean("touching", false)
        val paused = bundle.getBoolean("paused", false)
        val monitorOk = bundle.getBoolean("touchMonitorAvailable", true)

        val sizeChanged = w > 0 && h > 0 && (w != deviceWidth || h != deviceHeight)
        if (sizeChanged) {
            deviceWidth = w
            deviceHeight = h
            frames.clear()
            peer?.resize(SkydiveVideoEncoderFactory.captureSize(w, h))
        }
        val prevAuthority = authorityEpoch.getAndUpdate { maxOf(it, nextAuthority) }
        windowEpoch.updateAndGet { maxOf(it, nextEpoch) }
        if (nextAuthority > prevAuthority || (touching && !uiState.touching) || (paused && !uiState.paused)) {
            frames.clear()
            activeProtocol?.interrupt(
                cleanVoiceStop = false,
                reason = "snapshot_auth:${prevAuthority}->$nextAuthority touch=$touching pause=$paused"
            )
        }
        val effectivePaused = paused || pauseRequested
        val phase = when {
            !uiState.connected -> SkydivePhase.CONNECTING
            effectivePaused -> SkydivePhase.PAUSED
            touching -> SkydivePhase.WAITING_TOUCH
            System.currentTimeMillis() - lastOperatingAt < 1_400L -> SkydivePhase.OPERATING
            else -> SkydivePhase.LISTENING
        }
        updateState {
            it.copy(
                phase = phase,
                actionLabel = if (phase == SkydivePhase.OPERATING) it.actionLabel else "",
                paused = effectivePaused,
                touching = touching,
                touchMonitorAvailable = monitorOk
            )
        }
        return true
    }

    fun togglePause(scope: CoroutineScope) {
        val session = device ?: return
        val nextPaused = !pauseRequested && !uiState.paused
        if (nextPaused) {
            // Stop A/V emission, bump atomic interrupt flag, and update UI before any blocking IPC.
            pauseRequested = true
            peer?.setMicrophoneEnabled(false)
            onStopSpeakFallback()
            activeProtocol?.preemptAtomically(cleanVoiceStop = false)
            updateState {
                it.copy(
                    paused = true,
                    phase = if (it.connected) SkydivePhase.PAUSED else SkydivePhase.CONNECTING,
                    actionLabel = ""
                )
            }
        }
        scope.launch(Dispatchers.IO) {
            pauseLock.withLock {
                if (nextPaused) {
                    activeProtocol?.interrupt(cleanVoiceStop = false)
                    frames.clear()
                    runCatching { session.setPaused(true) }
                } else {
                    val ok = runCatching { session.setPaused(false) }.getOrDefault(false)
                    frames.clear()
                    if (ok) {
                        pauseRequested = false
                    }
                    peer?.setMicrophoneEnabled(!pauseRequested && controls.microphone.value)
                }
                refreshDeviceSnapshot(session)
                recordHistory(
                    scope,
                    "notice",
                    context.getString(if (nextPaused) R.string.skydive_history_paused else R.string.skydive_history_resumed)
                )
            }
        }
    }

    suspend fun run(onConnected: suspend () -> Unit) = coroutineScope {
        val ended = CompletableDeferred<Unit>()
        var endStatus = "completed"
        bindRequest(sessionId)
        val liveDevice = withContext(Dispatchers.IO) {
            client.openLiveDevice(sessionId, control)
        }
        device = liveDevice
        refreshDeviceSnapshot(liveDevice)
        sendHistory("start", "Skydive Live")
        historyStarted = true

        val adapter = object : SkydiveProtocol.Adapter {
            private fun markOperating(actionRes: Int) {
                lastOperatingAt = System.currentTimeMillis()
                val label = context.getString(actionRes)
                if (uiState.connected && !uiState.paused && !uiState.touching) {
                    updateState { it.copy(phase = SkydivePhase.OPERATING, actionLabel = label) }
                }
            }

            override fun movePointer(frame: SkydiveFrame, x: Int, y: Int): Boolean {
                val (dx, dy) = frame.toDevicePoint(x, y)
                markOperating(R.string.island_action_move)
                return runCatching { liveDevice.movePointer(dx, dy, showPointer) }.getOrDefault(false)
            }

            override fun click(frame: SkydiveFrame, x: Int, y: Int, rightClick: Boolean, continuationKind: Int): Boolean {
                val (dx, dy) = frame.toDevicePoint(x, y)
                markOperating(if (rightClick) R.string.island_action_long_press else R.string.island_action_tap)
                val ok = runCatching {
                    liveDevice.tap(dx, dy, rightClick, frame.inputWindow, frame.authorityEpoch, continuationKind, showPointer)
                }.getOrDefault(false)
                if (ok) {
                    syncEpochsFromDevice(liveDevice)
                    actionCount.incrementAndGet()
                    recordHistory(
                        this@coroutineScope,
                        "notice",
                        context.getString(if (rightClick) R.string.island_action_long_press else R.string.island_action_tap),
                        code = "skydive_action"
                    )
                }
                return ok
            }

            override fun scroll(
                frame: SkydiveFrame,
                fromX: Int,
                fromY: Int,
                toX: Int,
                toY: Int,
                durationMs: Int
            ): Boolean {
                val (fx, fy) = frame.toDevicePoint(fromX, fromY)
                val (tx, ty) = frame.toDevicePoint(toX, toY)
                markOperating(R.string.island_action_scroll)
                val ok = runCatching {
                    liveDevice.scroll(fx, fy, tx, ty, durationMs, frame.inputWindow, frame.authorityEpoch, showPointer)
                }.getOrDefault(false)
                if (ok) {
                    syncEpochsFromDevice(liveDevice)
                    actionCount.incrementAndGet()
                    recordHistory(
                        this@coroutineScope,
                        "notice",
                        context.getString(R.string.island_action_scroll),
                        code = "skydive_action"
                    )
                }
                return ok
            }

            override fun dragDown(frame: SkydiveFrame, gestureId: Long, x: Int, y: Int): Boolean {
                val (dx, dy) = frame.toDevicePoint(x, y)
                markOperating(R.string.island_action_drag)
                return runCatching {
                    liveDevice.touchPhase(1, gestureId, dx, dy, frame.inputWindow, frame.authorityEpoch, showPointer)
                }.getOrDefault(false)
            }

            override fun dragMove(frame: SkydiveFrame, gestureId: Long, x: Int, y: Int): Boolean {
                val (dx, dy) = frame.toDevicePoint(x, y)
                markOperating(R.string.island_action_drag)
                return runCatching {
                    liveDevice.touchPhase(2, gestureId, dx, dy, frame.inputWindow, frame.authorityEpoch, showPointer)
                }.getOrDefault(false)
            }

            override fun dragUp(frame: SkydiveFrame, gestureId: Long, x: Int, y: Int): Boolean {
                val (dx, dy) = frame.toDevicePoint(x, y)
                markOperating(R.string.island_action_drag)
                val ok = runCatching {
                    liveDevice.touchPhase(3, gestureId, dx, dy, frame.inputWindow, frame.authorityEpoch, showPointer)
                }.getOrDefault(false)
                if (ok) {
                    syncEpochsFromDevice(liveDevice)
                    actionCount.incrementAndGet()
                }
                return ok
            }

            override fun dragCancel(gestureId: Long) {
                runCatching { liveDevice.touchPhase(4, gestureId, 0, 0, -1, -1, showPointer) }
            }

            override fun pressKey(frame: SkydiveFrame, keyCode: Int, continuationKind: Int): Boolean {
                markOperating(R.string.island_action_key)
                val ok = runCatching {
                    liveDevice.pressKey(keyCode, frame.inputWindow, frame.authorityEpoch, continuationKind)
                }.getOrDefault(false)
                if (ok) {
                    syncEpochsFromDevice(liveDevice)
                    actionCount.incrementAndGet()
                }
                return ok
            }

            override fun pressKeyCombo(frame: SkydiveFrame, keyCodes: IntArray, continuationKind: Int): Boolean {
                markOperating(R.string.island_action_key)
                val ok = runCatching {
                    liveDevice.pressKeyCombo(keyCodes, frame.inputWindow, frame.authorityEpoch, continuationKind)
                }.getOrDefault(false)
                if (ok) {
                    syncEpochsFromDevice(liveDevice)
                    actionCount.incrementAndGet()
                }
                return ok
            }

            override fun typeText(frame: SkydiveFrame, text: String, continuationKind: Int): Boolean {
                markOperating(R.string.island_action_type)
                val ok = runCatching {
                    liveDevice.typeText(text, frame.inputWindow, frame.authorityEpoch, continuationKind)
                }.getOrDefault(false)
                if (ok) {
                    syncEpochsFromDevice(liveDevice)
                    actionCount.incrementAndGet()
                }
                return ok
            }

            override fun endContinuation() {
                runCatching { liveDevice.endContinuation() }
            }

            override fun currentWindowEpoch(): Int = windowEpoch.get()

            override fun currentAuthorityEpoch(): Int = authorityEpoch.get()
        }

        lateinit var rtc: SkydivePeer
        val protocol = SkydiveProtocol(
            frames = frames,
            adapter = adapter,
            send = { rtc.send(it) },
            onReady = { rtc.activateCapture() },
            onLabel = { label ->
                showTransientCaption(this@coroutineScope, label, speak = true)
            },
            onTurnStopped = {
                lastOperatingAt = 0L
                onStopSpeakFallback()
                updateState { it.copy(phase = if (it.paused) SkydivePhase.PAUSED else SkydivePhase.LISTENING) }
            },
            onEnd = { outcome ->
                endStatus = if (outcome == SkydiveProtocol.Outcome.FINISHED) "completed" else "error"
                onStopSpeakFallback()
                when (outcome) {
                    SkydiveProtocol.Outcome.ACCESS_DENIED -> onToast(R.string.skydive_error_access_denied)
                    SkydiveProtocol.Outcome.USAGE_LIMITED -> onToast(R.string.skydive_error_usage_limit)
                    SkydiveProtocol.Outcome.FAILED -> onToast(R.string.skydive_error_connection)
                    SkydiveProtocol.Outcome.FINISHED -> Unit
                }
                ended.complete(Unit)
            },
            onTranscript = { isUser, text ->
                if (isUser) {
                    recordUserUtterance(this@coroutineScope, text)
                } else {
                    showTransientCaption(this@coroutineScope, text, speak = true)
                }
            }
        )

        activeProtocol = protocol

        // Skydive already streams full-duplex WebRTC audio and receives server transcripts.
        // Avoid loading the 239 MB offline SenseVoice ONNX model in parallel with WebRTC + H.264.
        val mailbox = SkydiveMailbox(
            maxRegular = 128,
            onOverflow = { protocol.notifyQueueOverflow() },
            onDrop = { count -> protocol.recordQueueDrop(count) }
        )
        val protocolWorkerJob = launch(Dispatchers.IO) {
            while (isActive) {
                val entry = mailbox.receiveEntry() ?: break
                protocol.receive(entry.raw, entry.enqueuedRevision)
            }
        }

        rtc = SkydivePeer(
            context = context,
            initialSize = SkydiveVideoEncoderFactory.captureSize(deviceWidth, deviceHeight),
            frameEpochs = {
                if (uiState.paused || pauseRequested || uiState.touching) -1 to -1
                else windowEpoch.get() to authorityEpoch.get()
            },
            startShellStream = { surface, w, h, fps ->
                runCatching { liveDevice.startVideoStream(surface, w, h, fps) }.getOrDefault(false)
            },
            stopShellStream = {
                runCatching { liveDevice.stopVideoStream() }
            },
            onEncodedFrame = { epoch, authority, stampMs, w, h ->
                frames.record(
                    SkydiveFrame(
                        stampMs = stampMs,
                        inputWindow = epoch,
                        authorityEpoch = authority,
                        videoWidth = w,
                        videoHeight = h,
                        deviceWidth = deviceWidth,
                        deviceHeight = deviceHeight
                    )
                )
            },
            onAnswer = { id -> protocol.bindSession(id) },
            onMessage = { raw ->
                // Handle labels/transcripts immediately without waiting behind action execution,
                // preempt immediately on stop/hangup/safety.started, and enqueue strictly FIFO
                // bound to the interrupt revision observed on arrival.
                if (!tryFastLabelBypass(this@coroutineScope, raw)) {
                    val classification = SkydiveMailbox.classifyEvent(raw)
                    val rev = if (classification.immediatePreempt) {
                        protocol.preemptForEvent(classification)
                    } else {
                        protocol.currentRevision()
                    }
                    mailbox.enqueue(raw, rev, classification)
                }
            },
            onCaptureStarted = {
                launch {
                    runCatching { onConnected() }
                        .onSuccess {
                            val isPaused = uiState.paused || pauseRequested
                            updateState {
                                it.copy(
                                    connected = true,
                                    phase = if (isPaused) SkydivePhase.PAUSED else SkydivePhase.LISTENING,
                                    caption = ""
                                )
                            }
                            rtc.setMicrophoneEnabled(controls.microphone.value && !isPaused)
                            rtc.setSpeakerEnabled(controls.speaker.value)
                        }
                        .onFailure { ended.complete(Unit) }
                }
            },
            onEnded = { failure ->
                if (failure != null) endStatus = "error"
                when (failure) {
                    SkydivePeer.Failure.SIGN_IN_REQUIRED -> onToast(R.string.skydive_error_sign_in)
                    SkydivePeer.Failure.ACCESS_DENIED -> onToast(R.string.skydive_error_access_denied)
                    SkydivePeer.Failure.USAGE_LIMITED -> onToast(R.string.skydive_error_usage_limit)
                    SkydivePeer.Failure.ENCODING_FAILED -> onToast(R.string.skydive_error_encoding)
                    SkydivePeer.Failure.CAPTURE_FAILED -> onToast(R.string.skydive_error_capture)
                    SkydivePeer.Failure.CONNECTION_LOST,
                    SkydivePeer.Failure.SIGNALING_FAILED -> onToast(R.string.skydive_error_connection)
                    null -> Unit
                }
                ended.complete(Unit)
            },
            onMicPcm16k = null
        )
        peer = rtc

        val micJob: Job = launch {
            controls.microphone.collect { enabled ->
                rtc.setMicrophoneEnabled(enabled && !uiState.paused && !pauseRequested)
            }
        }
        val speakerJob: Job = launch {
            controls.speaker.collect { enabled ->
                rtc.setSpeakerEnabled(enabled)
                if (!enabled) onStopSpeakFallback()
            }
        }
        val historyFlushJob: Job = launch(Dispatchers.IO) {
            while (isActive && !ended.isCompleted) {
                delay(1_500L)
                flushHistoryQueue()
            }
        }

        val pollJob: Job = launch(Dispatchers.IO) {
            var interruptedForTouch = false
            while (isActive && !ended.isCompleted) {
                val alive = refreshDeviceSnapshot(liveDevice)
                if (!alive) {
                    ended.complete(Unit)
                    break
                }
                if (uiState.touching) {
                    onStopSpeakFallback()
                    if (!interruptedForTouch || protocol.hasActiveWork()) {
                        // Thread-safe atomic interrupt preempts active sleeps/batches immediately
                        // without touching worker-owned collections.
                        protocol.interrupt(cleanVoiceStop = false, reason = "poll_touch")
                        interruptedForTouch = true
                    }
                } else {
                    interruptedForTouch = false
                }
                delay(150L)
            }
        }

        try {
            rtc.start()
            ended.await()
        } catch (cancel: CancellationException) {
            endStatus = "cancelled"
            throw cancel
        } finally {
            historyFlushJob.cancel()
            mailbox.close()
            protocolWorkerJob.cancel()
            micJob.cancel()
            speakerJob.cancel()
            pollJob.cancel()
            captionClearJob?.cancel()
            onStopSpeakFallback()
            runCatching { protocol.sendClose() }
            runCatching { rtc.close() }
            peer = null
            activeProtocol = null
            frames.clear()
            runCatching { liveDevice.close() }
            device = null
            bindRequest(null)
            android.util.Log.i("SkydiveSession", "session stats ($endStatus): ${protocol.metrics.snapshot().summary()}")
            if (historyStarted) {
                val durationMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L)
                val compactLines = synchronized(timelineEntries) { timelineEntries.map { it.second } }
                val summary = if (compactLines.isNotEmpty()) {
                    compactLines.joinToString("\n")
                } else {
                    val lines = synchronized(assistantLog) { assistantLog.toList() }
                    buildString {
                        if (lines.isNotEmpty()) append(lines.joinToString("\n"))
                        val count = actionCount.get()
                        if (count > 0) {
                            if (isNotEmpty()) append("\n")
                            append(context.getString(R.string.skydive_history_actions_count, count))
                        }
                    }
                }
                withContext(kotlinx.coroutines.NonCancellable) {
                    flushHistoryQueue()
                    sendHistory("finish", summary, status = endStatus, durationMs = durationMs)
                }
            }
        }
    }
}
