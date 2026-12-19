// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.content.Context
import android.os.SystemClock
import com.droidance.runtime.RuntimeProcessClient
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

internal class ComboSession(
    private val context: Context,
    private val settings: ComboSettings,
    output: SpeechEndpoint,
    client: RuntimeProcessClient,
    id: String,
    private val visible: () -> Boolean,
    confirm: suspend (LiveEvent.Call, ByteArray) -> Boolean,
    private val stats: LiveStats,
    private val caption: (String) -> Unit
) {
    private val execution = LiveExecution(client, id, visible, confirm, stats, caption)
    private val speaker = StreamSpeaker(output, execution.audio)

    suspend fun run(instructions: String, ready: suspend () -> Unit) = coroutineScope {
        val model = ComboModel(settings.chat, instructions)
        val turns = ComboTurns(execution, model::decide) { reply ->
            val preview = StringBuilder()
            speaker.speak(reply.onEach {
                preview.append(it)
                caption(preview.takeLast(90).toString())
            })
        }
        if (settings.offlineChinese) {
            ready()
            launch { execution.frames.monitor() }
            launch { execution.audio.play() }
            launch { turns.process() }
            launch { localRecognition(turns) }
            return@coroutineScope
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

    // Android owns microphone capture in this mode. Never open a second recorder or ASR socket.
    private suspend fun localRecognition(turns: ComboTurns) = withContext(Dispatchers.Main) {
        val recognizer = VoiceInput(context, localSession = true) {
            execution.speech(true)
            turns.cut()
        }
        try {
            while (isActive && visible()) {
                val complete = CompletableDeferred<String>()
                recognizer.start({ text ->
                    execution.frames.speaking()
                    turns.partial()
                    turns.stable(text)
                    caption(text)
                }, { complete.complete(it) }, { error ->
                    if (error == com.droidance.R.string.voice_no_match) complete.complete("")
                    else complete.completeExceptionally(IllegalStateException("Local recognition unavailable"))
                }, {})
                val text = complete.await()
                execution.speech(false)
                if (text.isNotBlank()) caption(text)
                turns.final(text)
                delay(if (text.isEmpty()) 300 else 80)
            }
            check(!isActive)
        } finally { recognizer.close() }
    }
}

/** Only finalized speech may commit an action. Partial speech can issue one read-only
 * decision request at a time, and its result is bound to both transcript and frame. */
internal class ComboTurns(
    private val execution: LiveExecution,
    private val decide: suspend (String, ByteArray, List<Pair<String, String>>, (String) -> Unit) -> ComboDecision,
    private val speak: suspend (Flow<String>) -> Unit
) {
    private sealed interface Input {
        data object Cut : Input
        data class Prefix(val text: String) : Input
        data class Final(val text: String, val epoch: Long) : Input
    }
    // No consumer is attached to speculative text until the transcript and frame match.
    private class Plan {
        val frame = CompletableDeferred<ByteArray?>()
        val parts = Channel<String>(16384)
        lateinit var result: Deferred<ComboDecision?>
    }
    private val inbox = Channel<Input>(64)
    private val history = ComboHistory()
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
        var draft: Plan? = null
        val earlyCalls = java.util.concurrent.atomic.AtomicInteger()
        var draftText = ""
        var started = false
        suspend fun begin() {
            if (started) return
            task?.cancelAndJoin()
            execution.audio.interrupt()
            started = true
            earlyCalls.set(0)
        }
        for (input in inbox) {
            when (input) {
                Input.Cut -> {
                    draft?.result?.cancel()
                    draft = null
                    begin()
                }
                is Input.Prefix -> {
                    if (draft != null && input.text == draftText) continue
                    begin()
                    draft?.result?.cancel()
                    draft = null
                    if (input.text.length < 3 || earlyCalls.get() >= 2) continue
                    draftText = input.text
                    val context = history.snapshot()
                    draft = startPlan(input.text, context, early = true) {
                        // Prepare the screen locally during the speech stability window.
                        val startedAt = SystemClock.elapsedRealtime()
                        frames.latest()
                        delay((150L - (SystemClock.elapsedRealtime() - startedAt)).coerceAtLeast(0))
                        earlyCalls.incrementAndGet()
                        frames.latest()
                    }
                }
                is Input.Final -> {
                    begin()
                    if (draftText != input.text) draft?.result?.cancel()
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
                            pending?.result?.cancel()
                        }
                    }
                }
            }
        }
    }

    private fun CoroutineScope.startPlan(
        text: String, context: List<Pair<String, String>>, early: Boolean, capture: suspend () -> ByteArray
    ): Plan {
        val plan = Plan()
        plan.result = async {
            try {
                val frame = capture()
                plan.frame.complete(frame)
                stats.images.incrementAndGet()
                if (early) stats.speculative.incrementAndGet()
                decide(text, frame, context) { check(plan.parts.trySend(it).isSuccess) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!early) throw e
                null
            } finally {
                plan.parts.close()
                plan.frame.complete(null)
            }
        }
        return plan
    }

    private suspend fun respond(plan: Plan, token: Long): ComboDecision? = coroutineScope {
        val first = plan.parts.receiveCatching().getOrNull() ?: return@coroutineScope plan.result.await()
        val committed = CompletableDeferred<Unit>()
        val playback = launch {
            if (!execution.valid(token)) return@launch
            speak(flow {
                emit(first)
                for (part in plan.parts) emit(part)
                committed.await()
            }.onEach { if (!execution.valid(token)) throw CancellationException() })
        }
        val decision = plan.result.await()
        if (decision == null || decision.calls.isNotEmpty()) {
            playback.cancelAndJoin()
            execution.audio.interrupt()
            // Never replay a partially spoken answer on a failed speculative connection.
            checkNotNull(decision)
        } else {
            // Keep completed replies in context even when the next turn cuts off playback.
            history.reply(decision.reply)
            committed.complete(Unit)
        }
        decision
    }

    private suspend fun runTurn(text: String, token: Long, pending: Plan?) {
        history.begin(text)
        val seen = mutableSetOf<String>()
        repeat(24) { step ->
            if (!execution.valid(token)) return
            val early = pending.takeIf { step == 0 }
            val expected = early?.frame?.await()
            val frame = frames.latest()
            if (!execution.valid(token)) return
            val reused = if (early != null && frame.contentEquals(expected)) {
                respond(early, token)?.also { stats.reused.incrementAndGet() }
            } else {
                early?.result?.cancel()
                null
            }
            val decision = reused ?: coroutineScope {
                checkNotNull(respond(startPlan(text, history.snapshot(), early = false) { frame }, token))
            }
            if (!execution.valid(token)) return
            if (decision.calls.isEmpty()) return
            check(decision.calls.all { seen.add(it.id) })
            val receipts = execution.execute(decision.calls, frame, token)
            if (!execution.valid(token)) return
            history.receipts(decision.calls.zip(receipts).map { (call, receipt) ->
                val stage = call.arguments.optString("reason").takeIf { it.isNotBlank() }
                listOfNotNull(stage, call.name, receipt).joinToString(" · ")
            })
            if (receipts.any { it == "rejected" || it == "input failed" } || receipts.all { it == "withheld" }) return
        }
        error("Live step limit")
    }
}

/** In-memory only. Each finalized utterance occupies one slot, even across a long action sequence. */
internal class ComboHistory {
    private val past = ArrayDeque<Pair<String, String>>()
    private var request: String? = null
    private val steps = ArrayDeque<String>()
    private var answer: String? = null

    fun begin(text: String) {
        current()?.let {
            past.addLast(it)
            if (past.size > MAX_TURNS) past.removeFirst()
        }
        request = text
        steps.clear()
        answer = null
    }

    fun receipts(items: List<String>) {
        items.forEach {
            steps.addLast(it)
            if (steps.size > MAX_STEPS) steps.removeFirst()
        }
    }

    fun reply(text: String) {
        answer = text
    }

    private fun current(): Pair<String, String>? {
        val spoken = request ?: return null
        val summary = answer ?: steps.takeIf { it.isNotEmpty() }?.joinToString("\n") ?: return null
        return spoken.take(2048) to summary.take(2048)
    }

    fun snapshot() = (past + listOfNotNull(current())).takeLast(MAX_TURNS)

    companion object {
        const val MAX_TURNS = 8
        private const val MAX_STEPS = 8
    }
}
