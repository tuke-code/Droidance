// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.content.Context
import android.os.Bundle
import com.droidance.R
import com.droidance.core.agent.UserInteractionKind
import com.droidance.core.agent.UserInteractionState
import com.droidance.core.agent.MessageSource
import com.droidance.core.agent.TurnRequest
import com.droidance.core.agent.device.ExecutionSpace
import com.droidance.core.device.agent.device.IMainScreenControl
import com.droidance.core.model.llm.ModelStreamPlan
import com.droidance.runtime.RuntimeProcessClient
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** One microphone session, with the conversation runtime owning all model and device work. */
internal class ComboSession(
    private val context: Context,
    private val settings: VoiceSettings,
    private val client: RuntimeProcessClient,
    private val thread: String,
    private val plan: ModelStreamPlan?,
    private val control: IMainScreenControl,
    private val bind: (String?) -> Unit,
    private val visible: () -> Boolean,
    private val caption: (String) -> Unit,
    private val transcript: (String) -> Unit,
    private val stale: String,
    private val synthesisFailed: String,
    private val failed: String,
    private val controls: LiveControls = LiveControls(),
    private val timing: ComboTiming = ComboTiming()
) {
    suspend fun run(ready: suspend () -> Unit) {
        val speaker = if (settings.systemPlayback) SystemSpeaker(context, settings.playbackSpeed) else null
        speaker.use { conversation(ready, it) }
    }

    private suspend fun conversation(ready: suspend () -> Unit, speaker: SystemSpeaker?) =
        SynthesisSocket.ConnectionPool().use { ttsPool ->
            conversationWithPool(ready, speaker, ttsPool)
        }

    private suspend fun conversationWithPool(
        ready: suspend () -> Unit,
        speaker: SystemSpeaker?,
        ttsPool: SynthesisSocket.ConnectionPool
    ) = coroutineScope {
        val audio = LiveAudio()
        val playback = audio.takeIf {
            settings.allowInterrupt && !settings.mp3 && !settings.systemPlayback
        }
        val stream = playback?.let {
            ComboPlayback(checkNotNull(settings.playback), it, controls, this, { caption(synthesisFailed) }, timing::firstAudio, ttsPool)
        }
        lateinit var turns: ComboTurns
        turns = ComboTurns(
            plan = plan,
            run = { request, started ->
                check(visible())
                stream?.warmup()
                bind(request.requestId)
                val prompts = launch {
                    client.userInteractionRequest.filterNotNull().filter {
                        it.turnId == "turn:" + request.requestId && it.state == UserInteractionState.PENDING
                    }.distinctUntilChangedBy { it.requestId }.collect { prompt ->
                        val message = when (prompt.kind) {
                            UserInteractionKind.DEVICE_TAKEOVER ->
                                context.getString(R.string.live_takeover_prompt, prompt.reason)
                            UserInteractionKind.HIGH_RISK_CONFIRMATION -> context.getString(R.string.live_approval_prompt)
                            UserInteractionKind.PERMISSION -> context.getString(R.string.live_permission_prompt)
                            UserInteractionKind.CHOICE -> prompt.reason
                        }
                        turns.report(request.requestId, message, prompt.requestId, urgent = true)
                    }
                }
                try {
                    val result = client.conversation(thread, request, { chunk ->
                        if (chunk.liveReport) {
                            val message = if (chunk.liveStage) context.getString(R.string.live_next_stage, chunk.text)
                                else chunk.text
                            turns.report(request.requestId, message, chunk.roundId, stage = chunk.liveStage)
                        } else if (chunk.liveProgress) {
                            turns.progress(request.requestId, chunk.text)
                        }
                    }, started, control, timing::delivered)
                    when {
                        result.modelRequestFailed || result.status == "error" -> { caption(failed); null }
                        result.status == "cancelled" -> null
                        else -> result.response
                    }
                } catch (error: Exception) {
                    client.send("cancelTurn", Bundle().apply { putString("turnId", "turn:" + request.requestId) })
                    throw error
                } finally { prompts.cancel(); timing.finished(); bind(null) }
            },
            steer = { id, text ->
                check(visible())
                client.command("steer", Bundle().apply {
                    putString("conversationId", thread)
                    putString("turnId", "turn:" + id)
                    putString("request", Json.encodeToString(TurnRequest.create(MessageSource.DIRECT, text)))
                }).getBoolean("result")
            },
            rejected = { caption(stale) },
            interrupt = { stream?.interrupt() ?: audio.interrupt() },
            prepare = { id ->
                check(visible())
                bind(id)
                runCatching {
                    client.transfer("prepareLive", Bundle().apply {
                        putString("id", id)
                        putBinder("control", control.asBinder())
                    })
                }
            },
            locate = { id, text ->
                if (visible() && controls.microphone.value && plan != null) runCatching {
                    client.command("locateLive", Bundle().apply {
                        putString("id", id)
                        putString("text", text)
                        putString("plan", Json.encodeToString(plan))
                    })
                }
            },
            abandon = { id ->
                bind(null)
                client.send("dropLive", Bundle().apply { putString("id", id) })
            },
            hold = { id, held ->
                client.transfer("holdLive", Bundle().apply { putString("id", id); putBoolean("hold", held) })
            },
            streamText = stream?.let { sink -> { text ->
                check(visible())
                sink.append(text)
            } },
            finishSpeech = { stream?.finish() },
            submitted = { timing.submitted(); caption(context.getString(R.string.live_received_ack)) },
            onTranscript = transcript,
            onProgress = caption,
            acknowledge = { context.getString(R.string.live_received_ack) },
            allowInterrupt = settings.allowInterrupt,
            speak = { reply ->
                check(visible())
                try {
                    if (controls.speaker.value) coroutineScope {
                        val speaking = launch(Dispatchers.IO) {
                            if (speaker != null) speaker.speak(reply, timing::firstAudio)
                            else speakReply(context, settings, reply)
                        }
                        val watcher = launch {
                            controls.speaker.first { !it }
                            speaking.cancel()
                        }
                        speaking.join()
                        watcher.cancel()
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // Keep the agent available when just the voice service fails.
                    caption(synthesisFailed)
                }
            }
        )
        launch { turns.process() }
        if (playback != null) {
            launch { playback.play(settings.playbackSpeed) }
            launch { controls.speaker.collect { if (!it) stream?.interrupt() } }
        }
        // A mic toggle can cancel the recorder while the activity is moving to the background.
        // Keep this one-time transition in the session scope.
        val connected = async(start = CoroutineStart.LAZY) { ready() }
        controls.microphone.collectLatest { enabled ->
            if (!enabled) {
                turns.muted()
                connected.await()
            }
            if (enabled) listenSpeech(context, settings,
                partial = turns::partial,
                finalText = { text ->
                    if (controls.microphone.value) turns.final(text)
                },
                ready = { connected.await() },
                onSpeech = turns::onset, visible = visible, live = true,
                onQuiet = { timing.quiet(); turns.quiet() },
                onEmpty = turns::emptyResult)
        }
    }
}

/** Only a final transcript can start or steer a turn. A draft can warm the same authorized
 * screen lease and request a disposable, read-only visual estimate. */
internal class ComboTurns(
    private val plan: ModelStreamPlan?,
    private val run: suspend (TurnRequest, () -> Unit) -> String?,
    private val steer: suspend (String, String) -> Boolean,
    private val rejected: () -> Unit,
    private val interrupt: () -> Unit,
    private val speak: suspend (String) -> Unit,
    private val allowInterrupt: Boolean = true,
    private val prepare: (String) -> Unit = {},
    private val locate: (String, String) -> Unit = { _, _ -> },
    private val abandon: (String) -> Unit = {},
    private val hold: (String, Boolean) -> Unit = { _, _ -> },
    private val streamText: ((String) -> Unit)? = null,
    private val finishSpeech: () -> Unit = {},
    private val submitted: (String) -> Unit = {},
    private val onTranscript: (String) -> Unit = {},
    private val onProgress: (String) -> Unit = {},
    private val acknowledge: ((Boolean) -> String)? = null,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val initialEndpointMs: Long = 220L,
    private val steerEndpointMs: Long = 420L
) {
    private sealed interface Event {
        data class Report(val id: String, val text: String, val round: String?, val urgent: Boolean,
                          val stage: Boolean) : Event
        data class Progress(val id: String, val text: String) : Event
        data class Ack(val id: String, val revision: Long, val steer: Boolean) : Event
        data object Cut : Event
        data class Speech(val text: String?) : Event
        data class Stable(val id: String, val text: String) : Event
        data object Quiet : Event
        data object NoMatch : Event
        data object Mute : Event
        data class Final(val text: String) : Event
        data class Submit(val revision: Long) : Event
        data class Registered(val id: String) : Event
        data class Finished(val reply: String?) : Event
    }
    private val events = Channel<Event>(Channel.UNLIMITED)

    fun report(id: String, text: String, round: String? = null, urgent: Boolean = false, stage: Boolean = false) {
        events.trySend(Event.Report(id, text, round, urgent, stage))
    }
    fun progress(id: String, text: String) {
        if (text.isNotBlank()) events.trySend(Event.Progress(id, text.trim()))
    }
    fun onset() { events.trySend(Event.Speech(null)) }
    fun partial(text: String) { if (text.isNotBlank()) events.trySend(Event.Speech(text.trim())) }
    fun quiet() { events.trySend(Event.Quiet) }
    fun muted() { events.trySend(Event.Mute) }
    fun emptyResult() { events.trySend(Event.NoMatch) }
    fun cut() { if (allowInterrupt) check(events.trySend(Event.Cut).isSuccess) }
    fun final(text: String) {
        if (text.isNotBlank()) check(events.trySend(Event.Final(text.trim())).isSuccess)
    }

    suspend fun process(): Unit = coroutineScope {
        val playback = mutableListOf<Job>()
        var lastReport = ""
        var lastRound: String? = null
        var interruptedRound: String? = null
        fun enqueue(text: String) {
            // A completed network upload can still have PCM queued on the device.
            // Keep the last job as an interrupt handle even when the final tail is empty.
            if (text.isBlank()) return
            if (streamText != null) {
                streamText.invoke(text)
                return
            }
            playback.removeAll { it.isCompleted }
            val previous = playback.lastOrNull()
            playback.add(launch {
                previous?.join()
                ensureActive()
                speak(text)
            })
        }
        var active: String? = null
        var started = CompletableDeferred<Boolean>()
        var interrupted = false
        var prepared: String? = null
        var held: String? = null
        var fragment: String? = null
        var stable: Job? = null
        var sentDraft = false
        var acousticSpeech = false
        // Recognition engines can finalize a fragment at a short pause. Keep confirmed
        // fragments together while audio resumes, and send one request after the pause.
        val finals = mutableListOf<String>()
        var endpoint: Job? = null
        var endpointRevision = 0L
        fun cancelEndpoint() {
            endpoint?.cancel()
            endpointRevision++
        }
        fun armEndpoint() {
            cancelEndpoint()
            if (acousticSpeech || finals.isEmpty()) return
            val token = endpointRevision
            val endpointMs = if (active == null) initialEndpointMs else steerEndpointMs
            endpoint = launch {
                delay(endpointMs)
                events.send(Event.Submit(token))
            }
        }
        fun clearDraft() {
            stable?.cancel()
            fragment = null
            sentDraft = false
        }
        fun resetInput() {
            acousticSpeech = false
            finals.clear()
            cancelEndpoint()
            onTranscript("")
            clearDraft()
            prepared?.let(abandon)
            prepared = null
            if (held != null) {
                held?.let { hold(it, false) }
                interrupted = false
                interruptedRound = null
                held = null
            }
        }
        // Some engines deliver the terminal callback twice. A new acoustic onset
        // always wins, including an intentional repetition of the same words.
        var lastFinal: String? = null
        var acceptedAt = 0L
        var revision = 0L
        var ack: Job? = null
        var lastAckAt: Long? = null
        fun scheduleAck(id: String, steer: Boolean) {
            if (acknowledge == null || lastAckAt?.let { nowMs() - it < 4500 } == true) return
            val token = revision
            ack = launch {
                delay(300)
                events.send(Event.Ack(id, token, steer))
            }
        }
        for (event in events) {
            when (event) {
                Event.Quiet -> {
                    acousticSpeech = false
                    armEndpoint()
                    continue
                }
                Event.NoMatch -> {
                    if (!acousticSpeech) {
                        if (finals.isEmpty()) resetInput() else armEndpoint()
                    }
                    continue
                }
                Event.Mute -> {
                    resetInput()
                    continue
                }
                is Event.Final -> {
                    val at = nowMs()
                    if (event.text == lastFinal && at - acceptedAt in 0..1500) continue
                    lastFinal = event.text
                    acceptedAt = at
                    finals.add(event.text)
                    clearDraft()
                    onTranscript(finals.joinToString(" "))
                    armEndpoint()
                }
                is Event.Submit -> if (event.revision != endpointRevision || acousticSpeech || finals.isEmpty()) continue
                else -> Unit
            }
            if (event is Event.Final || event is Event.Speech || event is Event.Cut ||
                event is Event.Finished || (event is Event.Report && event.id == active)) {
                revision++
                ack?.cancel()
            }
            // An acoustic onset can pause device work, but noise alone must never discard a reply.
            if (event is Event.Cut || event is Event.Submit ||
                (allowInterrupt && !interrupted &&
                    (event is Event.Final || (event is Event.Speech && event.text != null)))) {
                if (lastRound != null) interruptedRound = lastRound
                lastReport = ""
                if (streamText != null) interrupt()
                if (playback.isNotEmpty()) {
                    if (allowInterrupt) {
                        playback.asReversed().forEach { it.cancel() }
                        interrupt()
                    } else {
                        playback.joinAll()
                    }
                    playback.clear()
                }
            }
            if (event is Event.Speech) {
                if (event.text == null) {
                    acousticSpeech = true
                    lastFinal = null
                    cancelEndpoint()
                } else {
                    onTranscript((finals + event.text).joinToString(" "))
                }
                if (active == null && prepared == null && held == null) {
                    prepared = java.util.UUID.randomUUID().toString().also(prepare)
                } else if (active != null && held == null && allowInterrupt) {
                    held = active
                    hold(active, true)
                }
                val id = prepared
                val words = event.text?.let { (finals + it).joinToString(" ") }
                if (!sentDraft && id != null && words != null && fragment != words) {
                    stable?.cancel()
                    fragment = words
                    stable = launch {
                        delay(160)
                        events.send(Event.Stable(id, words))
                    }
                }
                if (words == null || !allowInterrupt || interrupted) continue
            }
            if (event is Event.Stable) {
                if (event.id == prepared && event.text == fragment && !sentDraft) {
                    sentDraft = true
                    locate(event.id, event.text)
                }
                continue
            }
            when (event) {
                is Event.Progress -> {
                    if (active == event.id && !interrupted && held == null) {
                        onProgress(event.text)
                    }
                }
                is Event.Ack -> {
                    if (event.id == active && event.revision == revision && !interrupted && held == null) {
                        lastAckAt = nowMs()
                        enqueue(checkNotNull(acknowledge)(event.steer))
                        finishSpeech()
                    }
                }
                is Event.Report -> {
                    if (active != event.id) continue
                    if (event.urgent) {
                        playback.forEach { it.cancel() }
                        playback.clear()
                        interrupt()
                        lastReport = ""
                        lastRound = null
                        interruptedRound = null
                        interrupted = false
                    }
                    if (interrupted) {
                        interruptedRound = event.round
                        continue
                    }
                    if (event.round != null && event.round == interruptedRound) continue
                    val text = event.text.trim()
                    if (text == lastReport) continue
                    val prefix = if (event.round == lastRound) lastReport else ""
                    onProgress(text)
                    enqueue(text.removePrefix(prefix).trim())
                    if (event.urgent || event.stage) finishSpeech()
                    lastReport = text
                    lastRound = event.round
                }
                Event.Cut, is Event.Speech -> interrupted = true
                is Event.Final -> if (allowInterrupt) interrupted = true
                Event.Quiet, Event.NoMatch, Event.Mute, is Event.Stable -> Unit
                is Event.Registered -> if (held == event.id) hold(event.id, true)
                is Event.Submit -> {
                    val text = finals.joinToString(" ")
                    finals.clear()
                    cancelEndpoint()
                    onTranscript("")
                    submitted(text)
                    val target = active
                    if (target != null) {
                        interrupted = !started.await() || !steer(target, text)
                        held?.let { hold(it, false) }
                        held = null
                        if (interrupted) rejected() else scheduleAck(target, true)
                        continue
                    }
                    interrupted = false
                    lastRound = null
                    interruptedRound = null
                    val fresh = TurnRequest.create(MessageSource.DIRECT, text, modelPlan = plan,
                        executionSpace = ExecutionSpace.MAIN_SCREEN)
                    val request = prepared?.let { fresh.copy(requestId = it) } ?: fresh
                    prepared = null
                    active = request.requestId
                    scheduleAck(request.requestId, false)
                    val gate = CompletableDeferred<Boolean>()
                    started = gate
                    launch {
                        val reply = try {
                            run(request) {
                                if (gate.complete(true)) events.trySend(Event.Registered(request.requestId))
                            }
                        } finally { gate.complete(false) }
                        events.send(Event.Finished(reply))
                    }
                }
                is Event.Finished -> {
                    active = null
                    held?.let { hold(it, false) }
                    held = null
                    if (!interrupted && !event.reply.isNullOrBlank()) {
                        val reply = event.reply.trim()
                        onProgress(reply)
                        enqueue(reply.removePrefix(lastReport).trim())
                    }
                    finishSpeech()
                }
            }
        }
    }
}
