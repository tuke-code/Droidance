// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.content.Context
import android.os.Bundle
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
    private val stale: String,
    private val synthesisFailed: String,
    private val failed: String,
    private val controls: LiveControls = LiveControls()
) {
    suspend fun run(ready: suspend () -> Unit) = coroutineScope {
        val audio = LiveAudio()
        val playback = audio.takeIf {
            settings.allowInterrupt && settings.outputSource != SpeechSource.CUSTOM && settings.playback != null
        }
        val local = if (settings.outputSource.device) runCatching { SessionSpeaker(context) }.getOrNull() else null
        coroutineContext.job.invokeOnCompletion { local?.close() }
        lateinit var turns: ComboTurns
        turns = ComboTurns(
            plan = plan,
            run = { request, started ->
                check(visible())
                bind(request.requestId)
                try {
                    val result = client.conversation(thread, request, { chunk ->
                        if (chunk.liveReport) turns.report(request.requestId, chunk.text, chunk.roundId)
                    }, started, control)
                    when {
                        result.modelRequestFailed || result.status == "error" -> { caption(failed); null }
                        result.status == "cancelled" -> null
                        else -> result.response
                    }
                } catch (error: Exception) {
                    client.send("cancelTurn", Bundle().apply { putString("turnId", "turn:" + request.requestId) })
                    throw error
                } finally { bind(null) }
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
            interrupt = audio::interrupt,
            allowInterrupt = settings.allowInterrupt,
            speak = { reply ->
                check(visible())
                caption(reply)
                try {
                    if (controls.speaker.value) coroutineScope {
                        val speaking = launch(Dispatchers.IO) {
                            if (local != null) local.speak(reply, settings.outputSource == SpeechSource.LOCAL, settings.speed)
                            else speakReply(context, settings, reply, playback)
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
            launch { playback.play(speed = settings.speed) }
            launch { controls.speaker.collect { if (!it) playback.interrupt() } }
        }
        // A mic toggle can cancel the recorder while the activity is moving to the background.
        // Keep this one-time transition in the session scope.
        val connected = async(start = CoroutineStart.LAZY) { ready() }
        controls.microphone.collectLatest { enabled ->
            if (!enabled) connected.await()
            if (enabled) listenSpeech(context, settings,
                partial = { text -> if (text.isNotBlank()) { turns.cut(); caption(text) } },
                finalText = { text ->
                    if (controls.microphone.value) {
                        caption(text)
                        turns.final(text)
                    }
                },
                ready = { connected.await() },
                onSpeech = turns::cut, visible = visible)
        }
    }
}

/** Partial transcripts only interrupt playback. Never resubmit a rejected correction as a new task. */
internal class ComboTurns(
    private val plan: ModelStreamPlan?,
    private val run: suspend (TurnRequest, () -> Unit) -> String?,
    private val steer: suspend (String, String) -> Boolean,
    private val rejected: () -> Unit,
    private val interrupt: () -> Unit,
    private val speak: suspend (String) -> Unit,
    private val allowInterrupt: Boolean = true
) {
    private sealed interface Event {
        data class Report(val id: String, val text: String, val round: String?) : Event
        data object Cut : Event
        data class Final(val text: String) : Event
        data class Finished(val reply: String?) : Event
    }
    private val events = Channel<Event>(Channel.UNLIMITED)

    fun report(id: String, text: String, round: String? = null) {
        events.trySend(Event.Report(id, text, round))
    }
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
        for (event in events) {
            if (event is Event.Cut || event is Event.Final) {
                if (lastRound != null) interruptedRound = lastRound
                lastReport = ""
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
            when (event) {
                is Event.Report -> {
                    if (active != event.id) continue
                    if (interrupted) {
                        interruptedRound = event.round
                        continue
                    }
                    if (event.round != null && event.round == interruptedRound) continue
                    val text = event.text.trim()
                    val prefix = if (event.round == lastRound) lastReport else ""
                    enqueue(text.removePrefix(prefix).trim())
                    lastReport = text
                    lastRound = event.round
                }
                Event.Cut -> interrupted = true
                is Event.Final -> {
                    val target = active
                    if (target != null) {
                        interrupted = !started.await() || !steer(target, event.text)
                        if (interrupted) rejected()
                        continue
                    }
                    interrupted = false
                    lastRound = null
                    interruptedRound = null
                    val request = TurnRequest.create(MessageSource.DIRECT, event.text, modelPlan = plan,
                        executionSpace = ExecutionSpace.MAIN_SCREEN)
                    active = request.requestId
                    val gate = CompletableDeferred<Boolean>()
                    started = gate
                    launch {
                        val reply = try { run(request) { gate.complete(true) } }
                            finally { gate.complete(false) }
                        events.send(Event.Finished(reply))
                    }
                }
                is Event.Finished -> {
                    active = null
                    if (!interrupted && !event.reply.isNullOrBlank()) {
                        enqueue(event.reply.trim().removePrefix(lastReport).trim())
                    }
                }
            }
        }
    }
}
