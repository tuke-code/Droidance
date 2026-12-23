// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice.skydive

import android.view.KeyEvent
import com.droidance.core.device.agent.device.LiveActionChain
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Lightweight lock-free diagnostics for command latency, frame age, skip reasons, and queue health. */
internal class SkydiveMetrics {
    data class Snapshot(
        val executed: Long,
        val succeeded: Long,
        val skipped: Long,
        val failed: Long,
        val continuationsSucceeded: Long,
        val continuationsRejected: Long,
        val interrupts: Long,
        val queueOverflows: Long,
        val queueDrops: Long,
        val avgExecMs: Long,
        val maxExecMs: Long,
        val avgFrameAgeMs: Long,
        val maxFrameAgeMs: Long,
        val skipReasons: Map<String, Long>,
        val actionCounts: Map<String, Long>
    ) {
        fun summary(): String = buildString {
            append("exec=$executed ok=$succeeded skip=$skipped fail=$failed")
            append(" contOk=$continuationsSucceeded contRej=$continuationsRejected")
            append(" int=$interrupts qOverflow=$queueOverflows qDrop=$queueDrops")
            append(" execMs(avg=$avgExecMs,max=$maxExecMs)")
            append(" frameAgeMs(avg=$avgFrameAgeMs,max=$maxFrameAgeMs)")
            if (skipReasons.isNotEmpty()) append(" skips=$skipReasons")
            if (actionCounts.isNotEmpty()) append(" actions=$actionCounts")
        }
    }

    private val executed = AtomicLong(0L)
    private val succeeded = AtomicLong(0L)
    private val skipped = AtomicLong(0L)
    private val failed = AtomicLong(0L)
    private val continuationsSucceeded = AtomicLong(0L)
    private val continuationsRejected = AtomicLong(0L)
    private val interrupts = AtomicLong(0L)
    private val queueOverflows = AtomicLong(0L)
    private val queueDrops = AtomicLong(0L)
    private val totalExecMs = AtomicLong(0L)
    private val maxExecMs = AtomicLong(0L)
    private val totalFrameAgeMs = AtomicLong(0L)
    private val maxFrameAgeMs = AtomicLong(0L)
    private val timedActions = AtomicLong(0L)
    private val skipReasons = ConcurrentHashMap<String, AtomicLong>()
    private val actionCounts = ConcurrentHashMap<String, AtomicLong>()

    private fun updateMax(target: AtomicLong, value: Long) {
        while (true) {
            val current = target.get()
            if (value <= current || target.compareAndSet(current, value)) return
        }
    }

    fun recordResult(
        action: String,
        status: String,
        execMs: Long,
        frameAgeMs: Long?,
        skipReason: String?,
        continuation: Boolean
    ) {
        executed.incrementAndGet()
        when (status) {
            "succeeded" -> {
                succeeded.incrementAndGet()
                if (continuation) continuationsSucceeded.incrementAndGet()
            }
            "skipped" -> {
                skipped.incrementAndGet()
                if (skipReason != null) {
                    skipReasons.computeIfAbsent(skipReason) { AtomicLong(0L) }.incrementAndGet()
                }
                if (continuation || skipReason == "disallowed_continuation") {
                    continuationsRejected.incrementAndGet()
                }
            }
            else -> failed.incrementAndGet()
        }
        actionCounts.computeIfAbsent(action) { AtomicLong(0L) }.incrementAndGet()
        val safeExec = execMs.coerceAtLeast(0L)
        totalExecMs.addAndGet(safeExec)
        updateMax(maxExecMs, safeExec)
        if (frameAgeMs != null) {
            val safeAge = frameAgeMs.coerceAtLeast(0L)
            totalFrameAgeMs.addAndGet(safeAge)
            updateMax(maxFrameAgeMs, safeAge)
            timedActions.incrementAndGet()
        }
    }

    fun recordInterrupt() { interrupts.incrementAndGet() }
    fun recordQueueOverflow() { queueOverflows.incrementAndGet() }
    fun recordQueueDrop(count: Int) { if (count > 0) queueDrops.addAndGet(count.toLong()) }

    fun snapshot(): Snapshot {
        val count = executed.get()
        val timed = timedActions.get()
        return Snapshot(
            executed = count,
            succeeded = succeeded.get(),
            skipped = skipped.get(),
            failed = failed.get(),
            continuationsSucceeded = continuationsSucceeded.get(),
            continuationsRejected = continuationsRejected.get(),
            interrupts = interrupts.get(),
            queueOverflows = queueOverflows.get(),
            queueDrops = queueDrops.get(),
            avgExecMs = if (count > 0) totalExecMs.get() / count else 0L,
            maxExecMs = maxExecMs.get(),
            avgFrameAgeMs = if (timed > 0) totalFrameAgeMs.get() / timed else 0L,
            maxFrameAgeMs = maxFrameAgeMs.get(),
            skipReasons = skipReasons.mapValues { it.value.get() },
            actionCounts = actionCounts.mapValues { it.value.get() }
        )
    }
}

/**
 * Pure-Kotlin implementation of the OpenAI Skydive DataChannel protocol (voice live mode).
 * Replaces Joyride's QuickJS runtime while keeping strict frame/authority separation,
 * protected continuation enforcement, atomic interrupt preemption, and command receipt semantics.
 */
internal class SkydiveProtocol(
    private val frames: SkydiveFrameRegistry,
    private val adapter: Adapter,
    private val send: (String) -> Unit,
    private val onReady: () -> Unit,
    private val onLabel: (String) -> Unit,
    private val onTurnStopped: () -> Unit,
    private val onEnd: (Outcome) -> Unit,
    private val onTranscript: (isUser: Boolean, text: String) -> Unit = { _, _ -> },
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    enum class Outcome { FINISHED, FAILED, ACCESS_DENIED, USAGE_LIMITED }

    interface Adapter {
        fun movePointer(frame: SkydiveFrame, x: Int, y: Int): Boolean
        fun click(frame: SkydiveFrame, x: Int, y: Int, rightClick: Boolean, continuationKind: Int): Boolean
        fun scroll(frame: SkydiveFrame, fromX: Int, fromY: Int, toX: Int, toY: Int, durationMs: Int): Boolean
        fun dragDown(frame: SkydiveFrame, gestureId: Long, x: Int, y: Int): Boolean
        fun dragMove(frame: SkydiveFrame, gestureId: Long, x: Int, y: Int): Boolean
        fun dragUp(frame: SkydiveFrame, gestureId: Long, x: Int, y: Int): Boolean
        fun dragCancel(gestureId: Long)
        fun pressKey(frame: SkydiveFrame, keyCode: Int, continuationKind: Int): Boolean
        fun pressKeyCombo(frame: SkydiveFrame, keyCodes: IntArray, continuationKind: Int): Boolean
        fun typeText(frame: SkydiveFrame, text: String, continuationKind: Int): Boolean
        fun endContinuation()
        fun currentWindowEpoch(): Int
        fun currentAuthorityEpoch(): Int
    }

    val metrics = SkydiveMetrics()

    private data class PendingCommand(
        val stampMs: Long?,
        val type: String?,
        var textLength: Int = 0
    )

    private data class ReadyCommand(
        val id: String,
        val command: JSONObject?,
        val stampMs: Long?,
        val terminal: Boolean,
        val commandType: String? = command?.optString("type")?.ifBlank { null }
    )

    private data class DragState(
        val gestureId: Long,
        val inputWindow: Int,
        val authorityEpoch: Int,
        val stampMs: Long
    )

    private data class TapMemory(
        val frame: SkydiveFrame,
        val stampMs: Long,
        val revision: Long,
        val x: Int,
        val y: Int,
        val atMs: Long
    )

    private var sessionId: String? = null
    private var active = false
    @Volatile private var ended = false
    @Volatile private var lastBatchSeq: Long = -1L
    private var safetyCheckId: String? = null
    private var serial: Long = 0L

    // Cross-thread atomic preemption signals (never touch mutable collections from outside worker).
    private val revision = AtomicLong(0L)
    private val preemptLock = Any()
    private val seenPreemptIds = LinkedHashSet<String>()
    private val interruptPending = AtomicBoolean(false)
    private val interruptClean = AtomicBoolean(true)
    private val activeDragGestureId = AtomicLong(-1L)
    private val queueOverflowSeen = AtomicBoolean(false)
    private val activeWork = AtomicBoolean(false)

    // Single-threaded state owned exclusively by the protocol worker coroutine.
    private var cursor: Pair<Int, Int>? = null
    private var drag: DragState? = null
    private var heldModifiers = mutableListOf<String>()
    private val pending = LinkedHashMap<String, PendingCommand?>()
    private val completed = LinkedHashSet<String>()
    private val resultEventIds = LinkedHashSet<String>()

    fun bindSession(id: String) {
        sessionId = id
    }

    fun hasActiveWork(): Boolean = activeWork.get() || activeDragGestureId.get() >= 0L

    fun currentRevision(): Long = revision.get()

    private fun markPreemptIdLocked(id: String): Boolean {
        if (!seenPreemptIds.add(id)) return false
        while (seenPreemptIds.size > 65_536) {
            seenPreemptIds.remove(seenPreemptIds.first())
        }
        return true
    }

    /**
     * Thread-safe, deduplicated preemption for incoming stop/hangup/safety.started events.
     * Guarantees each unique terminal event bumps [revision] at most once and replayed
     * events never interrupt newer commands.
     */
    fun preemptForEvent(classification: SkydiveMailbox.Classification): Long {
        if (!classification.immediatePreempt) return revision.get()
        synchronized(preemptLock) {
            val seq = classification.batchSeq
            if (seq >= 0L && lastBatchSeq >= 0L && seq <= lastBatchSeq) {
                return revision.get()
            }
            if (classification.preemptIds.isNotEmpty()) {
                var addedAny = false
                for (id in classification.preemptIds) {
                    if (markPreemptIdLocked(id)) addedAny = true
                }
                if (!addedAny) {
                    return revision.get()
                }
            }
            interrupt(cleanVoiceStop = classification.cleanVoiceStop, reason = "preempt:${classification.preemptIds.firstOrNull() ?: "event"}")
            return revision.get()
        }
    }

    /**
     * Lock-free, IPC-free atomic preemption signal for urgent transitions (such as pause),
     * ensuring queued/in-flight waits stop and frames clear before any blocking device call.
     */
    fun preemptAtomically(cleanVoiceStop: Boolean = false): Long {
        val next = revision.incrementAndGet()
        metrics.recordInterrupt()
        if (!cleanVoiceStop) {
            interruptClean.set(false)
        }
        interruptPending.set(true)
        frames.clear()
        return next
    }

    fun notifyQueueOverflow() {
        queueOverflowSeen.set(true)
        metrics.recordQueueOverflow()
        interrupt(cleanVoiceStop = false, reason = "queue_overflow")
    }

    fun recordQueueDrop(count: Int = 1) {
        metrics.recordQueueDrop(count)
    }

    /**
     * Thread-safe interruption trigger. Immediately bumps [revision], cancels any active drag,
     * clears frames, and ends any device continuation chain. Non-thread-safe collections are
     * drained on the protocol worker thread by [drainPendingInterrupt].
     */
    fun interrupt(cleanVoiceStop: Boolean = false, reason: String = "unspecified") {
        val rev = revision.incrementAndGet()
        metrics.recordInterrupt()
        if (!cleanVoiceStop) {
            interruptClean.set(false)
        }
        interruptPending.set(true)
        val activeGesture = activeDragGestureId.getAndSet(-1L)
        if (activeGesture >= 0L) {
            frames.pin(null)
            frames.clear()
            adapter.dragCancel(activeGesture)
        } else if (!cleanVoiceStop) {
            // Preserve valid same-authority frames across clean voice stops so the very next
            // turn doesn't immediately fail with stale_frame.
            frames.clear()
        }
        adapter.endContinuation()
        logDebug("interrupt rev=$rev reason=$reason cleanVoiceStop=$cleanVoiceStop dragCancelled=${activeGesture >= 0L} frames=${frames.size()}")
    }

    private fun drainPendingInterrupt() {
        if (!interruptPending.getAndSet(false)) return
        val clean = interruptClean.getAndSet(true)
        val hadDrag = drag != null
        drag = null
        heldModifiers.clear()
        if (!clean || hadDrag) {
            cursor = null
        }
        pending.keys.toList().forEach { pending[it] = null }
    }

    fun sendClose() {
        if (ended) return
        val shouldNotify = active
        ended = true
        interrupt(cleanVoiceStop = false)
        if (shouldNotify) {
            runCatching {
                send(
                    JSONObject()
                        .put("type", "session.close")
                        .put("event_id", UUID.randomUUID().toString())
                        .toString()
                )
            }
        }
    }

    suspend fun receive(raw: String, enqueuedRevision: Long? = null) {
        if (ended) return
        activeWork.set(true)
        try {
            drainPendingInterrupt()
            if (raw.toByteArray(Charsets.UTF_8).size > MAX_EVENT_BYTES) {
                throw IllegalArgumentException("Oversized event")
            }
            val event = JSONObject(raw)
            val type = event.optString("type")
            if (type == "error") {
                val outcome = classifyServiceError(event, beforeCreation = !active)
                finish(outcome)
                return
            }
            if (type == "closed") {
                if (!active || event.optString("reason") != "server_closed") {
                    finish(Outcome.FAILED)
                    return
                }
                ended = true
                interrupt()
                drainPendingInterrupt()
                onEnd(Outcome.FINISHED)
                return
            }
            val expectedId = sessionId ?: throw IllegalStateException("Answer required")
            if (type == "session.created") {
                if (active || event.optJSONObject("session")?.optString("id") != expectedId) {
                    finish(Outcome.FAILED)
                    return
                }
                active = true
                onReady()
                return
            }
            if (type == "input.accepted") {
                if (event.optString("delivery") == "inference_transport") {
                    resultEventIds.remove(event.optString("client_event_id"))
                }
                return
            }
            if (!active) {
                finish(Outcome.FAILED)
                return
            }
            when (type) {
                "telemetry.frame" -> return
                "computer.label.updated" -> {
                    val label = event.optJSONObject("label")?.optString("text")
                        ?.ifBlank { null }
                        ?: (event.opt("label") as? String)
                        ?: event.optString("text")
                    if (label.isNotBlank() && label.length <= 8192) onLabel(label.trim())
                }
                "tool.call" -> {
                    val callId = event.optString("call_id").takeIf { it.isNotBlank() && it.length <= 256 }
                        ?: throw IllegalArgumentException("Invalid tool call_id")
                    sendResult(
                        JSONObject()
                            .put("type", "tool.result.submit")
                            .put("call_id", callId)
                            .put("status", "failed")
                            .put("output", "Tool not declared by Skydive.")
                    )
                }
                "computer.safety.started" -> {
                    val checkId = event.optString("check_id").takeIf { it.isNotBlank() && it.length <= 256 }
                        ?: throw IllegalArgumentException("Invalid check_id")
                    if (safetyCheckId != null) throw IllegalStateException("Overlapping safety check")
                    safetyCheckId = checkId
                    val shouldInterrupt = synchronized(preemptLock) { markPreemptIdLocked("safety:$checkId") }
                    if (shouldInterrupt) {
                        interrupt(cleanVoiceStop = true, reason = "safety_started:$checkId")
                    }
                    drainPendingInterrupt()
                }
                "computer.safety.finished" -> {
                    val checkId = event.optString("check_id")
                    if (safetyCheckId == null || safetyCheckId != checkId || event.optString("outcome") != "allowed") {
                        finish(Outcome.FAILED)
                        return
                    }
                    safetyCheckId = null
                }
                "computer.commands" -> {
                    if (safetyCheckId != null) throw IllegalStateException("Paused for safety check")
                    handleCommandBatch(event, enqueuedRevision)
                }
                else -> {
                    // Inherit GPT Live voice/transcript events without tearing down the session.
                    extractTranscript(type, event)?.let { (isUser, text) ->
                        onTranscript(isUser, text)
                    }
                }
            }
        } catch (err: Exception) {
            logWarn("Protocol error: ${err.message}")
            finish(Outcome.FAILED)
        } finally {
            activeWork.set(false)
        }
    }

    private fun extractTranscript(type: String, event: JSONObject): Pair<Boolean, String>? {
        val text = when (type) {
            "conversation.item.input_audio_transcription.completed",
            "input.audio.transcript.done",
            "input.transcript" -> {
                event.optString("transcript").ifBlank { event.optString("text") }
                    .takeIf { it.isNotBlank() }?.let { return true to it.trim() }
                null
            }
            "response.audio_transcript.done",
            "response.output_audio_transcript.done",
            "response.text.done",
            "output.audio.transcript.done",
            "output.transcript" -> {
                event.optString("transcript").ifBlank { event.optString("text") }
                    .takeIf { it.isNotBlank() }?.let { return false to it.trim() }
                null
            }
            "conversation.item.created" -> {
                val item = event.optJSONObject("item") ?: return null
                val role = item.optString("role")
                val content = item.optJSONArray("content") ?: return null
                val joined = buildString {
                    for (i in 0 until content.length()) {
                        val part = content.optJSONObject(i) ?: continue
                        val chunk = part.optString("transcript").ifBlank { part.optString("text") }
                        if (chunk.isNotBlank()) {
                            if (isNotEmpty()) append(' ')
                            append(chunk.trim())
                        }
                    }
                }
                if (joined.isNotBlank() && (role == "user" || role == "assistant")) {
                    return (role == "user") to joined
                }
                null
            }
            else -> null
        }
        return text
    }

    private suspend fun handleCommandBatch(event: JSONObject, enqueuedRevision: Long?) {
        val batchSeq = event.optLong("batch_seq", -1L)
        val updates = event.optJSONArray("updates") ?: throw IllegalArgumentException("Missing updates")
        if (batchSeq < 0L || updates.length() > 128) {
            throw IllegalArgumentException("Invalid command batch")
        }
        // Ignore duplicate/replayed batches instead of tearing down a continuous session.
        if (lastBatchSeq >= 0L && batchSeq <= lastBatchSeq) {
            logWarn("Ignoring duplicate/out-of-order batch_seq=$batchSeq (last=$lastBatchSeq)")
            return
        }
        if (lastBatchSeq >= 0L && batchSeq != lastBatchSeq + 1L) {
            logWarn("Batch gap: expected ${lastBatchSeq + 1L}, got $batchSeq; continuing")
        }
        lastBatchSeq = batchSeq
        val startedRevision = enqueuedRevision ?: revision.get()
        val staleAtStart = startedRevision != revision.get()
        val ready = collectUpdates(updates, invalidateBegins = staleAtStart)
        val batchPreemptedByTerminal = ready.any { it.terminal }
        logDebug("batch seq=$batchSeq updates=${updates.length()} ready=${ready.size}")
        var tapMemory: TapMemory? = null
        var chainStamp: Long? = null
        var chainState: LiveActionChain.State? = null
        var openedAnyChain = false

        try {
            for (entry in ready) {
                drainPendingInterrupt()
                val prevTap = tapMemory
                tapMemory = null
                val cmd = entry.command
                val cmdType = cmd?.optString("type").orEmpty()
                val effectiveType = cmdType.ifBlank { entry.commandType.orEmpty() }
                if (cmd == null || (!entry.terminal && (startedRevision != revision.get() || batchPreemptedByTerminal))) {
                    if (effectiveType == "computer.move") cursor = null
                    val reason = if (cmd == null) "cancelled" else "interrupted"
                    metrics.recordResult(effectiveType.ifBlank { "unknown" }, "skipped", 0L, null, reason, continuation = false)
                    acknowledge(entry.id, "skipped")
                    continue
                }
                if (cmdType == "computer.stop") {
                    val shouldInterrupt = synchronized(preemptLock) { markPreemptIdLocked(entry.id) }
                    if (shouldInterrupt) {
                        interrupt(cleanVoiceStop = true, reason = "computer_stop")
                    }
                    drainPendingInterrupt()
                    chainStamp = null
                    chainState = null
                    onTurnStopped()
                    acknowledge(entry.id, "succeeded")
                    continue
                }
                if (cmdType == "computer.hangup") {
                    acknowledge(entry.id, "succeeded")
                    sendClose()
                    drainPendingInterrupt()
                    onEnd(Outcome.FINISHED)
                    return
                }
                val stamp = entry.stampMs ?: throw IllegalArgumentException("Missing frame timestamp")
                val startedAtMs = clockMs()
                val outcome = executeCommand(cmd, stamp, prevTap, chainStamp, chainState)
                val execMs = clockMs() - startedAtMs
                // Never reuse a stale pointer position after a failed or skipped move.
                if (cmdType == "computer.move" && outcome.status != "succeeded") {
                    cursor = null
                }
                if (outcome.status == "skipped" && outcome.skipReason != null) {
                    logDebug("skip seq=$batchSeq cmd=$cmdType reason=${outcome.skipReason} frameAgeMs=${outcome.frameAgeMs} execMs=$execMs")
                }
                metrics.recordResult(
                    action = outcome.metricAction ?: cmdType,
                    status = outcome.status,
                    execMs = execMs,
                    frameAgeMs = outcome.frameAgeMs,
                    skipReason = outcome.skipReason,
                    continuation = outcome.wasContinuation
                )
                tapMemory = outcome.tapMemory
                if (outcome.nextChainState != null && outcome.chainFrameStamp != null) {
                    chainStamp = outcome.chainFrameStamp
                    chainState = outcome.nextChainState
                    openedAnyChain = true
                    frames.pin(chainStamp)
                } else if (cmdType != "computer.sleep") {
                    if (chainState != null) {
                        adapter.endContinuation()
                    }
                    chainStamp = null
                    chainState = null
                    if (drag == null) frames.pin(null)
                }
                if (outcome.status != "succeeded" && cmdType != "computer.sleep") {
                    chainStamp = null
                    chainState = null
                    if (drag == null) frames.pin(null)
                }
                acknowledge(entry.id, outcome.status)
            }
        } finally {
            // Always close any protected continuation and drop stale pre-action frames while
            // preserving any fresh frame already encoded for the current window and authority.
            if (openedAnyChain || chainState != null) {
                adapter.endContinuation()
                if (drag == null) {
                    frames.pruneStale(adapter.currentWindowEpoch(), adapter.currentAuthorityEpoch())
                }
            }
        }
    }

    private fun collectUpdates(updates: JSONArray, invalidateBegins: Boolean = false): List<ReadyCommand> {
        val ready = mutableListOf<ReadyCommand>()
        for (i in 0 until updates.length()) {
            val update = updates.getJSONObject(i)
            val id = update.optString("command_id").takeIf { it.isNotBlank() && it.length <= 256 }
                ?: throw IllegalArgumentException("Invalid command_id")
            val op = update.optString("op")
            val command = update.optJSONObject("command")
            val cmdType = command?.optString("type")
            val terminal = cmdType == "computer.stop" || cmdType == "computer.hangup"
            if (id in completed) {
                logWarn("Ignoring duplicate completed command_id=$id")
                continue
            }
            if (completed.size >= 65536 || (id !in pending && pending.size >= 128)) {
                throw IllegalStateException("Command limit exceeded")
            }
            val previous = pending[id]
            val stamp = if (update.has("input_video_capture_ntp_ms") && !update.isNull("input_video_capture_ntp_ms")) {
                update.optLong("input_video_capture_ntp_ms")
            } else previous?.stampMs

            when {
                op == "cancelled" -> {
                    val prevType = previous?.type
                    if (prevType == "computer.drag" || prevType == "computer.release" || activeDragGestureId.get() >= 0L || drag != null) {
                        interrupt()
                    } else if (prevType == "computer.move") {
                        // A cancelled speculative move only invalidates the cursor; never wipe
                        // valid frames or interrupt unrelated queued commands.
                        cursor = null
                    }
                    pending.remove(id)
                    completed += id
                }
                pending.containsKey(id) && previous == null && !terminal -> {
                    if (op == "delta") continue
                    if (op != "ready") throw IllegalArgumentException("Invalid command update")
                    pending.remove(id)
                    completed += id
                    ready += ReadyCommand(id, null, stamp, terminal = false, commandType = cmdType?.ifBlank { null })
                }
                op == "begin" && !pending.containsKey(id) -> {
                    pending[id] = if (invalidateBegins) null else PendingCommand(stamp, update.optString("command_type").ifBlank { null })
                }
                op == "delta" && previous != null -> {
                    val append = update.optString("append", "")
                    if (update.optString("field") == "text") {
                        previous.textLength = (previous.textLength + append.length).coerceAtMost(32_768)
                    }
                }
                op == "delta" && previous == null && queueOverflowSeen.get() -> {
                    logWarn("Ignoring orphaned delta after queue overflow id=$id")
                    continue
                }
                op == "ready" -> {
                    pending.remove(id)
                    completed += id
                    if (command == null) throw IllegalArgumentException("Missing ready command")
                    if (previous?.type != null && previous.type != cmdType) {
                        throw IllegalArgumentException("Conflicting command type")
                    }
                    ready += ReadyCommand(id, command, stamp, terminal)
                    if (cmdType == "computer.hangup") break
                }
                else -> throw IllegalArgumentException("Invalid update op")
            }
        }
        return ready
    }

    private data class ExecOutcome(
        val status: String,
        val tapMemory: TapMemory? = null,
        val chainFrameStamp: Long? = null,
        val nextChainState: LiveActionChain.State? = null,
        val skipReason: String? = null,
        val frameAgeMs: Long? = null,
        val wasContinuation: Boolean = false,
        val metricAction: String? = null
    )

    private suspend fun executeCommand(
        cmd: JSONObject,
        stampMs: Long,
        previousTap: TapMemory?,
        chainStamp: Long?,
        chainState: LiveActionChain.State?
    ): ExecOutcome {
        val type = cmd.optString("type")
        if (type == "computer.label") {
            val text = cmd.optString("text").trim()
            if (text.isEmpty() || text.length > 8192) return ExecOutcome("failed")
            onLabel(text)
            return ExecOutcome("succeeded")
        }
        if (type == "computer.sleep") {
            val ms = cmd.optLong("ms", -1L)
            if (ms !in 0L..9_999L) return ExecOutcome("failed")
            if (drag != null && frames.get(stampMs) == null) {
                interrupt()
                return ExecOutcome("skipped", skipReason = "stale_frame")
            }
            val startRev = revision.get()
            val stepMs = 40L
            var remaining = ms
            while (remaining > 0L && startRev == revision.get() && !ended) {
                val slice = minOf(remaining, stepMs)
                delay(slice)
                remaining -= slice
            }
            drainPendingInterrupt()
            return if (startRev == revision.get() && !ended) {
                ExecOutcome("succeeded", chainFrameStamp = chainStamp, nextChainState = chainState)
            } else {
                ExecOutcome("skipped", skipReason = "interrupted")
            }
        }

        val nowMs = clockMs()
        val frame = frames.get(stampMs) ?: run {
            logDebug("stale_frame miss stamp=$stampMs latest=${frames.latest?.stampMs} size=${frames.size()} cmd=$type")
            if (drag != null) interrupt()
            return ExecOutcome("skipped", skipReason = "stale_frame")
        }
        val frameAgeMs = (nowMs - frame.recordedAtMs).coerceAtLeast(0L)
        val currentAuthority = adapter.currentAuthorityEpoch()
        val currentWindow = adapter.currentWindowEpoch()

        if (frame.authorityEpoch != currentAuthority) {
            frames.clear()
            interrupt()
            return ExecOutcome("skipped", skipReason = "authority_changed", frameAgeMs = frameAgeMs)
        }

        val activeDrag = drag
        if (activeDrag != null &&
            type != "computer.move" &&
            type != "computer.release" &&
            type != "computer.label"
        ) {
            return ExecOutcome("skipped", skipReason = "drag_active", frameAgeMs = frameAgeMs)
        }
        val frameFresh = frame.inputWindow == currentWindow
        val sameChainStamp = chainStamp != null && chainStamp == stampMs && chainState != null
        val isDragContinuation = activeDrag != null &&
            activeDrag.stampMs == stampMs &&
            activeDrag.authorityEpoch == currentAuthority &&
            (type == "computer.move" || type == "computer.release")

        var continuationKind = LiveActionChain.CONT_NONE
        var precomputedCombo: IntArray? = null
        var isDoubleTap = false

        if (!frameFresh && !isDragContinuation && sameChainStamp) {
            continuationKind = when (type) {
                "computer.click" -> {
                    val isLeft = cmd.optString("button") == "left"
                    val okDouble = isLeft &&
                        previousTap != null &&
                        previousTap.stampMs == stampMs &&
                        previousTap.revision == revision.get() &&
                        (nowMs - previousTap.atMs) in 0L..LiveActionChain.PROTOCOL_DOUBLE_TAP_MS &&
                        LiveActionChain.canContinue(
                            current = chainState,
                            continuationKind = LiveActionChain.CONT_DOUBLE_TAP,
                            authorityEpoch = currentAuthority,
                            nowMs = nowMs,
                            tapX = previousTap.x,
                            tapY = previousTap.y,
                            maxTapAgeMs = LiveActionChain.PROTOCOL_DOUBLE_TAP_MS
                        )
                    if (okDouble) {
                        isDoubleTap = true
                        LiveActionChain.CONT_DOUBLE_TAP
                    } else LiveActionChain.CONT_NONE
                }
                "computer.hotkey" -> {
                    val name = cmd.optString("name").lowercase()
                    val combo = HOTKEYS[name]
                    if (combo != null && LiveActionChain.isSelectAllCombo(combo)) {
                        precomputedCombo = combo
                        LiveActionChain.CONT_SELECT_ALL
                    } else LiveActionChain.CONT_NONE
                }
                "computer.press" -> {
                    val rawKey = cmd.optString("key").ifBlank { cmd.optString("character") }
                    val combo = if (rawKey.isNotBlank()) resolveKeyChord(rawKey, heldModifiers) else null
                    precomputedCombo = combo
                    when {
                        combo != null && LiveActionChain.isSelectAllCombo(combo) -> LiveActionChain.CONT_SELECT_ALL
                        combo != null && combo.size == 1 && LiveActionChain.isDeleteKey(combo[0]) -> LiveActionChain.CONT_DELETE
                        else -> LiveActionChain.CONT_NONE
                    }
                }
                "computer.text" -> LiveActionChain.CONT_TYPE_TEXT
                else -> LiveActionChain.CONT_NONE
            }
        }

        val wasContinuation = continuationKind != LiveActionChain.CONT_NONE

        return when (type) {
            "computer.move" -> {
                val x = resolveAxis(cmd.optJSONObject("x"), cursor?.first) ?: return ExecOutcome("failed", frameAgeMs = frameAgeMs)
                val y = resolveAxis(cmd.optJSONObject("y"), cursor?.second) ?: return ExecOutcome("failed", frameAgeMs = frameAgeMs)
                if (!frame.inBounds(x, y)) return ExecOutcome("failed", frameAgeMs = frameAgeMs)
                val ok = if (activeDrag != null) {
                    adapter.dragMove(frame, activeDrag.gestureId, x, y)
                } else {
                    adapter.movePointer(frame, x, y)
                }
                if (ok) {
                    cursor = x to y
                    ExecOutcome("succeeded", frameAgeMs = frameAgeMs)
                } else {
                    if (activeDrag != null) interrupt()
                    ExecOutcome("skipped", skipReason = "device_rejected", frameAgeMs = frameAgeMs)
                }
            }
            "computer.click" -> {
                val button = cmd.optString("button")
                if (button != "left" && button != "right") return ExecOutcome("failed", frameAgeMs = frameAgeMs)
                val targetPoint = if (isDoubleTap && previousTap != null) {
                    val age = nowMs - previousTap.atMs
                    val wait = 60L - age
                    if (wait > 0) {
                        val revBeforeWait = revision.get()
                        delay(wait)
                        drainPendingInterrupt()
                        if (revision.get() != revBeforeWait || ended) {
                            return ExecOutcome(
                                "skipped",
                                skipReason = "interrupted",
                                frameAgeMs = frameAgeMs,
                                wasContinuation = true,
                                metricAction = "double_tap"
                            )
                        }
                    }
                    previousTap.x to previousTap.y
                } else {
                    cursor ?: return ExecOutcome("failed", frameAgeMs = frameAgeMs)
                }
                val revBefore = revision.get()
                // Pin before dispatching so a new encoded frame arriving during the IPC call
                // cannot evict the source frame needed for an immediate double-tap or edit chain.
                if (button == "left" && !isDoubleTap) {
                    frames.pin(stampMs)
                }
                val ok = adapter.click(frame, targetPoint.first, targetPoint.second, rightClick = button == "right", continuationKind = continuationKind)
                val metricName = if (isDoubleTap) "double_tap" else type
                if (!ok) {
                    ExecOutcome("skipped", skipReason = "device_rejected", frameAgeMs = frameAgeMs, wasContinuation = wasContinuation, metricAction = metricName)
                } else {
                    val afterMs = clockMs()
                    val nextState = LiveActionChain.afterTap(
                        rightClick = button == "right",
                        continuationKind = continuationKind,
                        authorityEpoch = adapter.currentAuthorityEpoch(),
                        foreground = null,
                        x = targetPoint.first,
                        y = targetPoint.second,
                        nowMs = afterMs
                    )
                    if (nextState == null && activeDrag == null) frames.pin(null)
                    val mem = if (button == "left" && !isDoubleTap) {
                        TapMemory(frame, stampMs, revBefore, targetPoint.first, targetPoint.second, afterMs)
                    } else null
                    ExecOutcome(
                        "succeeded",
                        tapMemory = mem,
                        chainFrameStamp = if (nextState != null) stampMs else null,
                        nextChainState = nextState,
                        frameAgeMs = frameAgeMs,
                        wasContinuation = wasContinuation,
                        metricAction = metricName
                    )
                }
            }
            "computer.drag" -> {
                val point = cursor ?: return ExecOutcome("failed", frameAgeMs = frameAgeMs)
                if (activeDrag != null || cmd.optString("button") != "left") return ExecOutcome("failed", frameAgeMs = frameAgeMs)
                val gestureId = ++serial
                val revBefore = revision.get()
                // Publish gestureId before dispatching so a concurrent interrupt always cancels it.
                activeDragGestureId.set(gestureId)
                val ok = adapter.dragDown(frame, gestureId, point.first, point.second)
                if (!ok) {
                    activeDragGestureId.compareAndSet(gestureId, -1L)
                    interrupt()
                    ExecOutcome("skipped", skipReason = "device_rejected", frameAgeMs = frameAgeMs)
                } else if (revision.get() != revBefore || ended || activeDragGestureId.get() != gestureId) {
                    activeDragGestureId.compareAndSet(gestureId, -1L)
                    adapter.dragCancel(gestureId)
                    frames.pin(null)
                    ExecOutcome("skipped", skipReason = "interrupted", frameAgeMs = frameAgeMs)
                } else {
                    drag = DragState(gestureId, frame.inputWindow, adapter.currentAuthorityEpoch(), stampMs)
                    frames.pin(stampMs)
                    ExecOutcome("succeeded", frameAgeMs = frameAgeMs)
                }
            }
            "computer.release" -> {
                if (activeDrag != null) {
                    val point = cursor ?: return ExecOutcome("skipped", skipReason = "stale_frame", frameAgeMs = frameAgeMs)
                    activeDragGestureId.set(-1L)
                    drag = null
                    val ok = adapter.dragUp(frame, activeDrag.gestureId, point.first, point.second)
                    frames.pruneStale(adapter.currentWindowEpoch(), adapter.currentAuthorityEpoch())
                    return if (ok) {
                        ExecOutcome("succeeded", frameAgeMs = frameAgeMs)
                    } else {
                        ExecOutcome("skipped", skipReason = "device_rejected", frameAgeMs = frameAgeMs)
                    }
                }
                val key = cmd.optString("key").ifBlank { null }
                if (key == null) heldModifiers.clear()
                else heldModifiers.remove(normalizeModifier(key))
                ExecOutcome(
                    "succeeded",
                    chainFrameStamp = if (chainState != null) chainStamp else null,
                    nextChainState = chainState,
                    frameAgeMs = frameAgeMs
                )
            }
            "computer.hold" -> {
                val mod = normalizeModifier(cmd.optString("key")) ?: return ExecOutcome("failed", frameAgeMs = frameAgeMs)
                if (mod !in heldModifiers) heldModifiers += mod
                ExecOutcome("succeeded", frameAgeMs = frameAgeMs)
            }
            "computer.scroll" -> {
                if (!cmd.has("dx") || !cmd.has("dy")) return ExecOutcome("failed", frameAgeMs = frameAgeMs)
                val rawDx = cmd.optDouble("dx", Double.NaN)
                val rawDy = cmd.optDouble("dy", Double.NaN)
                if (!rawDx.isFinite() || !rawDy.isFinite()) return ExecOutcome("failed", frameAgeMs = frameAgeMs)
                val dx = rawDx.roundToInt()
                val dy = rawDy.roundToInt()
                if (dx == 0 && dy == 0) return ExecOutcome("succeeded", frameAgeMs = frameAgeMs)
                val marginX = (frame.videoWidth * SCROLL_EDGE_MARGIN_RATIO).roundToInt()
                    .coerceIn(0, ((frame.videoWidth - 1) / 4).coerceAtLeast(0))
                val marginY = (frame.videoHeight * SCROLL_EDGE_MARGIN_RATIO).roundToInt()
                    .coerceIn(0, ((frame.videoHeight - 1) / 4).coerceAtLeast(0))
                val minX = marginX
                val maxX = (frame.videoWidth - 1 - marginX).coerceAtLeast(minX)
                val minY = marginY
                val maxY = (frame.videoHeight - 1 - marginY).coerceAtLeast(minY)
                val usableW = (maxX - minX).coerceAtLeast(1)
                val usableH = (maxY - minY).coerceAtLeast(1)
                val scale = max(
                    1.0,
                    max(
                        abs(dx).toDouble() / usableW,
                        abs(dy).toDouble() / usableH
                    )
                )
                val clampedDx = (dx / scale).roundToInt()
                val clampedDy = (dy / scale).roundToInt()
                val origin = cursor ?: (frame.videoWidth / 2 to frame.videoHeight / 2)
                val startX = origin.first.coerceIn(max(minX, minX - clampedDx), min(maxX, maxX - clampedDx))
                val startY = origin.second.coerceIn(max(minY, minY - clampedDy), min(maxY, maxY - clampedDy))
                val endX = (startX + clampedDx).coerceIn(minX, maxX)
                val endY = (startY + clampedDy).coerceIn(minY, maxY)
                val scrollDuration = adaptiveScrollDurationMs(
                    kotlin.math.hypot(clampedDx.toDouble(), clampedDy.toDouble()),
                    max(frame.videoWidth, frame.videoHeight).toDouble()
                )
                val ok = adapter.scroll(frame, startX, startY, endX, endY, durationMs = scrollDuration)
                if (!ok) {
                    ExecOutcome("skipped", skipReason = "device_rejected", frameAgeMs = frameAgeMs)
                } else {
                    frames.pruneStale(adapter.currentWindowEpoch(), adapter.currentAuthorityEpoch())
                    ExecOutcome("succeeded", frameAgeMs = frameAgeMs)
                }
            }
            "computer.press" -> {
                val rawKey = cmd.optString("key").ifBlank { cmd.optString("character") }
                if (rawKey.isBlank()) return ExecOutcome("failed", frameAgeMs = frameAgeMs)
                val combo = precomputedCombo ?: resolveKeyChord(rawKey, heldModifiers) ?: return ExecOutcome("failed", frameAgeMs = frameAgeMs)
                val canOpenChain = (combo.size == 1 && LiveActionChain.isDeleteKey(combo[0])) ||
                    LiveActionChain.isSelectAllCombo(combo)
                if (canOpenChain) frames.pin(stampMs)
                val ok = if (combo.size == 1) {
                    adapter.pressKey(frame, combo[0], continuationKind)
                } else {
                    adapter.pressKeyCombo(frame, combo, continuationKind)
                }
                if (!ok) {
                    ExecOutcome("skipped", skipReason = "device_rejected", frameAgeMs = frameAgeMs, wasContinuation = wasContinuation)
                } else {
                    val afterMs = clockMs()
                    val nextState = if (combo.size == 1) {
                        LiveActionChain.afterKey(combo[0], adapter.currentAuthorityEpoch(), null, afterMs)
                    } else {
                        LiveActionChain.afterKeyCombo(combo, adapter.currentAuthorityEpoch(), null, afterMs)
                    }
                    if (nextState == null) {
                        frames.pruneStale(adapter.currentWindowEpoch(), adapter.currentAuthorityEpoch())
                        ExecOutcome("succeeded", frameAgeMs = frameAgeMs, wasContinuation = wasContinuation)
                    } else {
                        ExecOutcome(
                            "succeeded",
                            chainFrameStamp = stampMs,
                            nextChainState = nextState,
                            frameAgeMs = frameAgeMs,
                            wasContinuation = wasContinuation
                        )
                    }
                }
            }
            "computer.hotkey" -> {
                val name = cmd.optString("name").lowercase()
                val combo = precomputedCombo ?: HOTKEYS[name] ?: return ExecOutcome("failed", frameAgeMs = frameAgeMs)
                if (LiveActionChain.isSelectAllCombo(combo)) frames.pin(stampMs)
                val ok = if (combo.size == 1) {
                    adapter.pressKey(frame, combo[0], continuationKind)
                } else {
                    adapter.pressKeyCombo(frame, combo, continuationKind)
                }
                if (!ok) {
                    ExecOutcome("skipped", skipReason = "device_rejected", frameAgeMs = frameAgeMs, wasContinuation = wasContinuation)
                } else {
                    val afterMs = clockMs()
                    val nextState = if (combo.size == 1) {
                        LiveActionChain.afterKey(combo[0], adapter.currentAuthorityEpoch(), null, afterMs)
                    } else {
                        LiveActionChain.afterKeyCombo(combo, adapter.currentAuthorityEpoch(), null, afterMs)
                    }
                    if (nextState == null) {
                        frames.pruneStale(adapter.currentWindowEpoch(), adapter.currentAuthorityEpoch())
                        ExecOutcome("succeeded", frameAgeMs = frameAgeMs, wasContinuation = wasContinuation)
                    } else {
                        ExecOutcome(
                            "succeeded",
                            chainFrameStamp = stampMs,
                            nextChainState = nextState,
                            frameAgeMs = frameAgeMs,
                            wasContinuation = wasContinuation
                        )
                    }
                }
            }
            "computer.text" -> {
                val text = cmd.optString("text")
                if (text.isEmpty() || text.length > 8192) return ExecOutcome("failed", frameAgeMs = frameAgeMs)
                val ok = adapter.typeText(frame, text, continuationKind)
                if (!ok) {
                    ExecOutcome("skipped", skipReason = "device_rejected", frameAgeMs = frameAgeMs, wasContinuation = wasContinuation)
                } else {
                    frames.pruneStale(adapter.currentWindowEpoch(), adapter.currentAuthorityEpoch())
                    ExecOutcome("succeeded", frameAgeMs = frameAgeMs, wasContinuation = wasContinuation)
                }
            }
            "computer.label" -> {
                val text = cmd.optString("text").trim()
                if (text.isEmpty() || text.length > 8192) return ExecOutcome("failed", frameAgeMs = frameAgeMs)
                onLabel(text)
                ExecOutcome("succeeded", frameAgeMs = frameAgeMs)
            }
            "computer.ink", "computer.annotations.clear" -> ExecOutcome("failed", frameAgeMs = frameAgeMs)
            else -> ExecOutcome("failed", frameAgeMs = frameAgeMs)
        }
    }

    private fun acknowledge(commandId: String, status: String) {
        if (ended) return
        val result = JSONObject()
            .put("command_id", commandId)
            .put("status", status)
        if (status == "skipped") result.put("code", "stale_context")
        if (status == "failed") result.put("code", "invalid_command")
        sendResult(
            JSONObject()
                .put("type", "computer.command.results")
                .put("results", JSONArray().put(result))
                .put("held_modifiers", JSONArray(heldModifiers))
        )
    }

    private fun sendResult(body: JSONObject) {
        val eventId = UUID.randomUUID().toString()
        resultEventIds += eventId
        if (resultEventIds.size > 65536) {
            resultEventIds.remove(resultEventIds.first())
        }
        send(body.put("event_id", eventId).toString())
    }

    private fun finish(outcome: Outcome) {
        if (ended) return
        ended = true
        interrupt()
        onEnd(outcome)
    }

    companion object {
        const val MAX_EVENT_BYTES = 262_144
        private const val SCROLL_EDGE_MARGIN_RATIO = 0.08
        private fun logDebug(msg: String) {
            runCatching {
                if (com.droidance.BuildConfig.DEBUG) {
                    android.util.Log.d("SkydiveProtocol", msg)
                }
            }
        }
        private fun logWarn(msg: String) {
            runCatching { android.util.Log.w("SkydiveProtocol", msg) }
        }

        /** Maps scroll pixel distance relative to frame size to a natural, non-overshooting duration. */
        internal fun adaptiveScrollDurationMs(distancePx: Double, frameMaxEdge: Double): Int {
            if (distancePx <= 0.0 || frameMaxEdge <= 0.0) return 220
            val fraction = (distancePx / frameMaxEdge).coerceIn(0.0, 1.0)
            return (160 + (fraction * 440.0)).roundToInt().coerceIn(160, 600)
        }

        internal fun resolveAxis(obj: JSONObject?, origin: Int?): Int? {
            if (obj == null) return null
            val hasAbs = obj.has("absolute") && !obj.isNull("absolute")
            val hasRel = obj.has("relative") && !obj.isNull("relative")
            if (hasAbs && !hasRel) {
                val v = obj.optInt("absolute", -1)
                return v.takeIf { it >= 0 }
            }
            if (hasRel && !hasAbs && origin != null) {
                val v = origin + obj.optInt("relative", 0)
                return v.takeIf { it >= 0 }
            }
            return null
        }

        internal fun normalizeModifier(raw: String?): String? {
            val cleaned = raw?.lowercase()
                ?.replace(Regex("^(left|right)_?|_?(left|right)$"), "")
                ?: return null
            return when (cleaned) {
                "shift" -> "shift"
                "alt", "option" -> "option"
                "ctrl", "control" -> "ctrl"
                "cmd", "command", "meta", "super" -> "cmd"
                else -> null
            }
        }

        internal fun resolveKeyChord(raw: String, held: List<String>): IntArray? {
            val parts = raw.lowercase().split('+')
            val keyName = parts.last()
            val mods = LinkedHashSet<String>()
            mods.addAll(held)
            for (i in 0 until parts.size - 1) {
                val m = normalizeModifier(parts[i]) ?: return null
                mods += m
            }
            val keyCode = KEY_CODES[keyName] ?: if (keyName.length == 1 && keyName[0] in 'a'..'z') {
                KeyEvent.KEYCODE_A + (keyName[0] - 'a')
            } else if (keyName.length == 1 && keyName[0] in '0'..'9') {
                KeyEvent.KEYCODE_0 + (keyName[0] - '0')
            } else {
                return null
            }
            // Alt+Left maps cleanly to Android Back when no extra modifiers are held.
            if (mods == setOf("option") && keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                return intArrayOf(KeyEvent.KEYCODE_BACK)
            }
            val result = mutableListOf<Int>()
            if ("ctrl" in mods || "cmd" in mods) result += KeyEvent.KEYCODE_CTRL_LEFT
            if ("shift" in mods) result += KeyEvent.KEYCODE_SHIFT_LEFT
            if ("option" in mods) result += KeyEvent.KEYCODE_ALT_LEFT
            result += keyCode
            return result.toIntArray()
        }

        private val HOTKEYS = mapOf(
            "select_all" to intArrayOf(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_A),
            "copy" to intArrayOf(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_C),
            "cut" to intArrayOf(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_X),
            "paste" to intArrayOf(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_V),
            "undo" to intArrayOf(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_Z),
            "redo" to intArrayOf(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_Z),
            "back" to intArrayOf(KeyEvent.KEYCODE_BACK),
            "home" to intArrayOf(KeyEvent.KEYCODE_HOME),
            "spotlight" to intArrayOf(KeyEvent.KEYCODE_SEARCH)
        )

        private val KEY_CODES = mapOf(
            "backspace" to KeyEvent.KEYCODE_DEL,
            "delete" to KeyEvent.KEYCODE_DEL,
            "forward_delete" to KeyEvent.KEYCODE_FORWARD_DEL,
            "forwarddelete" to KeyEvent.KEYCODE_FORWARD_DEL,
            "enter" to KeyEvent.KEYCODE_ENTER,
            "return" to KeyEvent.KEYCODE_ENTER,
            "tab" to KeyEvent.KEYCODE_TAB,
            "escape" to KeyEvent.KEYCODE_ESCAPE,
            "esc" to KeyEvent.KEYCODE_ESCAPE,
            "space" to KeyEvent.KEYCODE_SPACE,
            "up" to KeyEvent.KEYCODE_DPAD_UP,
            "arrow_up" to KeyEvent.KEYCODE_DPAD_UP,
            "down" to KeyEvent.KEYCODE_DPAD_DOWN,
            "arrow_down" to KeyEvent.KEYCODE_DPAD_DOWN,
            "left" to KeyEvent.KEYCODE_DPAD_LEFT,
            "arrow_left" to KeyEvent.KEYCODE_DPAD_LEFT,
            "right" to KeyEvent.KEYCODE_DPAD_RIGHT,
            "arrow_right" to KeyEvent.KEYCODE_DPAD_RIGHT,
            "home" to KeyEvent.KEYCODE_MOVE_HOME,
            "end" to KeyEvent.KEYCODE_MOVE_END,
            "page_up" to KeyEvent.KEYCODE_PAGE_UP,
            "page_down" to KeyEvent.KEYCODE_PAGE_DOWN,
            "back" to KeyEvent.KEYCODE_BACK
        )

        internal fun classifyServiceError(event: JSONObject, beforeCreation: Boolean): Outcome {
            val err = event.optJSONObject("error") ?: event
            val code = err.optString("code")
            val type = err.optString("type")
            if (code == "rate_limit_exceeded" || code == "usage_limit_reached" ||
                type == "rate_limit_exceeded" || type == "usage_limit_reached"
            ) {
                return Outcome.USAGE_LIMITED
            }
            if (beforeCreation) {
                val message = "${err.optString("message")} $code".lowercase()
                if ("entitlement" in message || "forbidden" in message ||
                    "access denied" in message || "not enabled" in message
                ) {
                    return Outcome.ACCESS_DENIED
                }
            }
            return Outcome.FAILED
        }
    }
}
