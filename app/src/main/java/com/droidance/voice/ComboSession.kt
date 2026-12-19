// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.os.Bundle
import com.droidance.core.agent.MessageSource
import com.droidance.core.agent.TurnRequest
import com.droidance.core.agent.device.ExecutionSpace
import com.droidance.core.device.agent.device.IMainScreenControl
import com.droidance.core.model.llm.ModelStreamPlan
import com.droidance.runtime.RuntimeProcessClient
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** One microphone session, with the conversation runtime owning all model and device work. */
internal class ComboSession(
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
    private val failed: String
) {
    suspend fun run(ready: suspend () -> Unit) = coroutineScope {
        val audio = LiveAudio()
        val speaker = StreamSpeaker(checkNotNull(settings.playback), audio)
        val turns = ComboTurns(
            plan = plan,
            run = { request, started ->
                check(visible())
                bind(request.requestId)
                try {
                    val result = client.conversation(thread, request, {}, started, control)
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
            speak = { reply ->
                check(visible())
                caption(reply)
                try {
                    speaker.speak(flowOf(reply))
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // Keep the agent available when just the voice service fails.
                    caption(synthesisFailed)
                }
            }
        )
        val input = StreamSpeech(AsrProvider.DOUBAO, checkNotNull(settings.recognition),
            onPartial = { text -> if (text.isNotBlank()) { turns.cut(); caption(text) } },
            onFinal = { text -> caption(text); turns.final(text) })
        input.run {
            ready()
            launch { audio.play() }
            launch { turns.process() }
            launch {
                audio.record(16000, { if (it) turns.cut() }) {
                    check(visible())
                    input.send(it)
                }
            }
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
    private val speak: suspend (String) -> Unit
) {
    private sealed interface Event {
        data object Cut : Event
        data class Final(val text: String) : Event
        data class Finished(val reply: String?) : Event
    }
    private val events = Channel<Event>(64)

    fun cut() { check(events.trySend(Event.Cut).isSuccess) }
    fun final(text: String) {
        if (text.isNotBlank()) check(events.trySend(Event.Final(text.trim())).isSuccess)
    }

    suspend fun process(): Unit = coroutineScope {
        var playback: Job? = null
        var active: String? = null
        var started = CompletableDeferred<Boolean>()
        var interrupted = false
        for (event in events) {
            if (event !is Event.Finished) {
                if (playback != null) {
                    playback.cancel()
                    playback = null
                    interrupt()
                }
            }
            when (event) {
                Event.Cut -> interrupted = true
                is Event.Final -> {
                    val target = active
                    if (target != null) {
                        if (!started.await() || !steer(target, event.text)) rejected()
                        else interrupted = false
                        continue
                    }
                    interrupted = false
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
                    if (!interrupted && !event.reply.isNullOrBlank()) playback = launch { speak(event.reply) }
                }
            }
        }
    }
}
