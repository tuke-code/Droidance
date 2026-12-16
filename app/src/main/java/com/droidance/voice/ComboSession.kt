// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.content.Context
import android.os.SystemClock
import com.droidance.runtime.RuntimeProcessClient
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

internal class ComboSession(
    context: Context,
    private val settings: ComboSettings,
    output: SpeechEndpoint?,
    client: RuntimeProcessClient,
    id: String,
    private val visible: () -> Boolean,
    confirm: suspend (LiveEvent.Call, ByteArray) -> Boolean,
    private val stats: LiveStats,
    private val caption: (String) -> Unit
) {
    private val execution = LiveExecution(client, id, visible, confirm, stats)
    private val speaker = StreamSpeaker(context, output, execution.audio)

    suspend fun run(instructions: String, ready: suspend () -> Unit) = coroutineScope {
        val model = ComboModel(settings.chat, instructions)
        val turns = ComboTurns(execution, model::decide) { reply ->
            caption(reply)
            speaker.speak(reply)
        }
        val input = StreamSpeech(settings.provider, settings.asr,
            onPartial = { text ->
                if (text.isNotBlank()) {
                    execution.frames.speaking()
                    turns.partial()
                    caption(text)
                }
            },
            onFinal = { caption(it); turns.final(it) },
            onStable = turns::stable)
        input.run {
            ready()
            launch { execution.frames.monitor() }
            launch { execution.audio.play() }
            launch { turns.process() }
            launch {
                execution.audio.record(16000, { active ->
                    execution.speech(active)
                    if (active) turns.cut()
                }) {
                    check(visible())
                    input.send(it)
                }
            }
        }
    }
}

/** Only finalized speech may commit an action. Partial speech can issue one read-only
 * decision request at a time, and its result is bound to both transcript and frame. */
internal class ComboTurns(
    private val execution: LiveExecution,
    private val decide: suspend (String, ByteArray, List<Pair<String, String>>) -> ComboDecision,
    private val speak: suspend (String) -> Unit
) {
    private sealed interface Input {
        data object Cut : Input
        data class Prefix(val text: String) : Input
        data class Final(val text: String, val epoch: Long) : Input
    }
    private data class Plan(val text: String, val frame: ByteArray, val decision: ComboDecision)
    private val inbox = Channel<Input>(64)
    private val history = mutableListOf<Pair<String, String>>()
    @Volatile private var finishedAt = 0L
    private var partialStarted = false
    private val stats get() = execution.stats
    private val frames get() = execution.frames

    fun cut() { check(inbox.trySend(Input.Cut).isSuccess) }
    fun partial() {
        if (!partialStarted) {
            partialStarted = true
            execution.interrupt()
            cut()
        }
    }
    fun stable(text: String) {
        if (text.isNotBlank()) check(inbox.trySend(Input.Prefix(text)).isSuccess)
    }
    fun final(text: String) {
        partialStarted = false
        if (text.isNotBlank()) check(inbox.trySend(Input.Final(text, execution.epoch)).isSuccess)
    }

    suspend fun process(): Unit = coroutineScope {
        var task: Job? = null
        var draft: Deferred<Plan?>? = null
        val earlyCalls = java.util.concurrent.atomic.AtomicInteger()
        var draftText = ""
        var started = false
        suspend fun begin() {
            if (started) return
            val continuing = task?.isActive == true
            task?.cancelAndJoin()
            execution.audio.interrupt()
            if (!continuing && SystemClock.elapsedRealtime() - finishedAt > 5000) history.clear()
            started = true
            earlyCalls.set(0)
        }
        for (input in inbox) {
            when (input) {
                Input.Cut -> {
                    draft?.cancel()
                    draft = null
                    begin()
                }
                is Input.Prefix -> {
                    begin()
                    draft?.cancel()
                    draft = null
                    if (input.text.length < 3 || earlyCalls.get() >= 2) continue
                    draftText = input.text
                    val context = history.toList()
                    draft = async {
                        delay(180)
                        earlyCalls.incrementAndGet()
                        val frame = frames.latest()
                        try {
                            Plan(input.text, frame, request(input.text, frame, context, true))
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { null }
                    }
                }
                is Input.Final -> {
                    begin()
                    if (draftText != input.text) draft?.cancel()
                    val pending = draft.takeIf { draftText == input.text }
                    draft = null
                    started = false
                    val token = input.epoch
                    task = launch {
                        try {
                            if (withTimeoutOrNull(900) {
                                    while (execution.hearing && token == execution.epoch) delay(25)
                                    true
                                } != true || !execution.valid(token)) return@launch
                            runTurn(input.text, token, pending)
                        } finally {
                            pending?.cancel()
                            finishedAt = SystemClock.elapsedRealtime()
                        }
                    }
                }
            }
        }
    }

    private suspend fun request(text: String, frame: ByteArray, context: List<Pair<String, String>>, early: Boolean): ComboDecision {
        stats.images.incrementAndGet()
        if (early) stats.speculative.incrementAndGet()
        return decide(text, frame, context)
    }

    private suspend fun runTurn(text: String, token: Long, pending: Deferred<Plan?>?) {
        val plan = pending?.await()
        val seen = mutableSetOf<String>()
        repeat(24) { step ->
            if (!execution.valid(token)) return
            val frame = frames.latest()
            val decision = if (step == 0 && plan != null && plan.text == text && frame.contentEquals(plan.frame)) {
                stats.reused.incrementAndGet()
                plan.decision
            } else request(text, frame, history.toList(), false)
            if (!execution.valid(token)) return
            if (decision.calls.isEmpty()) {
                remember(text, decision.reply)
                speak(decision.reply)
                return
            }
            check(decision.calls.all { seen.add(it.id) })
            val receipts = execution.execute(decision.calls, frame, token)
            if (!execution.valid(token)) return
            remember(text, decision.calls.zip(receipts).joinToString { (call, receipt) -> "${call.name} $receipt" })
            if (receipts.any { it == "rejected" || it == "input failed" } || receipts.all { it == "withheld" }) return
        }
        error("Live step limit")
    }

    private fun remember(text: String, receipt: String) {
        history.add(text to receipt)
        if (history.size > 8) history.removeAt(0)
    }
}
