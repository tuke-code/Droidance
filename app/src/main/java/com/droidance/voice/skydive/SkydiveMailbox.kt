// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice.skydive

import kotlinx.coroutines.channels.Channel
import org.json.JSONObject

/**
 * Bounded FIFO mailbox for incoming Skydive DataChannel protocol messages.
 * Regular command batches are strictly capped at [maxRegular] so a stalled device can never
 * grow memory without bound; lifecycle/safety/terminal events are always preserved.
 * Each entry binds the interrupt revision observed at enqueue time so stop/preempt events
 * invalidate already-queued non-terminal commands immediately.
 */
internal class SkydiveMailbox(
    private val maxRegular: Int = 128,
    private val onOverflow: () -> Unit = {},
    private val onDrop: (Int) -> Unit = {}
) {
    data class Entry(
        val raw: String,
        val protected: Boolean,
        val enqueuedRevision: Long
    )

    data class Classification(
        val protected: Boolean,
        val immediatePreempt: Boolean,
        val cleanVoiceStop: Boolean,
        val batchSeq: Long = -1L,
        val preemptIds: List<String> = emptyList()
    )

    private val lock = Any()
    private val queue = ArrayDeque<Entry>()
    private var regularCount = 0
    private var closed = false
    private val signal = Channel<Unit>(capacity = Channel.CONFLATED)

    fun enqueue(
        raw: String,
        enqueuedRevision: Long = 0L,
        classification: Classification = classifyEvent(raw)
    ): Boolean {
        val protected = classification.protected
        var overflowed = false
        var dropped = 0
        synchronized(lock) {
            if (closed) return false
            if (!protected && regularCount >= maxRegular) {
                // Evict oldest unprotected entry to keep memory strictly bounded.
                val iter = queue.iterator()
                while (iter.hasNext() && regularCount >= maxRegular) {
                    val item = iter.next()
                    if (!item.protected) {
                        iter.remove()
                        regularCount--
                        dropped++
                        overflowed = true
                    }
                }
            }
            queue.addLast(Entry(raw, protected, enqueuedRevision))
            if (!protected) regularCount++
        }
        if (dropped > 0) onDrop(dropped)
        if (overflowed) onOverflow()
        signal.trySend(Unit)
        return true
    }

    suspend fun receiveEntry(): Entry? {
        while (true) {
            synchronized(lock) {
                if (queue.isNotEmpty()) {
                    val entry = queue.removeFirst()
                    if (!entry.protected) regularCount--
                    return entry
                }
                if (closed) return null
            }
            val woken = signal.receiveCatching()
            if (woken.isClosed) {
                synchronized(lock) {
                    if (queue.isEmpty()) return null
                }
            }
        }
    }

    fun close() {
        synchronized(lock) {
            closed = true
        }
        signal.close()
    }

    fun size(): Int = synchronized(lock) { queue.size }

    companion object {
        private val NORMAL = Classification(
            protected = false,
            immediatePreempt = false,
            cleanVoiceStop = false
        )

        /**
         * Classifies an incoming protocol message by parsing JSON structure instead of
         * substring matching, so text payloads like `"computer.stop"` never trigger preemption.
         */
        fun classifyEvent(raw: String): Classification {
            val event = runCatching { JSONObject(raw) }.getOrNull() ?: return NORMAL
            val type = event.optString("type")
            return when (type) {
                "session.created", "error", "closed" ->
                    Classification(protected = true, immediatePreempt = false, cleanVoiceStop = false)
                "computer.safety.started" -> {
                    val checkId = event.optString("check_id").takeIf { it.isNotBlank() }
                    Classification(
                        protected = true,
                        immediatePreempt = true,
                        cleanVoiceStop = true,
                        preemptIds = if (checkId != null) listOf("safety:$checkId") else emptyList()
                    )
                }
                "computer.commands" -> {
                    val batchSeq = event.optLong("batch_seq", -1L)
                    val updates = event.optJSONArray("updates") ?: return NORMAL
                    var hasStop = false
                    var hasHangup = false
                    val preemptIds = mutableListOf<String>()
                    for (i in 0 until updates.length()) {
                        val update = updates.optJSONObject(i) ?: continue
                        if (update.optString("op") != "ready") continue
                        val cmdType = update.optJSONObject("command")?.optString("type")
                        if (cmdType == "computer.stop" || cmdType == "computer.hangup") {
                            if (cmdType == "computer.stop") hasStop = true
                            if (cmdType == "computer.hangup") hasHangup = true
                            update.optString("command_id").takeIf { it.isNotBlank() }?.let { preemptIds += it }
                        }
                    }
                    when {
                        hasHangup -> Classification(
                            protected = true,
                            immediatePreempt = true,
                            cleanVoiceStop = false,
                            batchSeq = batchSeq,
                            preemptIds = preemptIds
                        )
                        hasStop -> Classification(
                            protected = true,
                            immediatePreempt = true,
                            cleanVoiceStop = true,
                            batchSeq = batchSeq,
                            preemptIds = preemptIds
                        )
                        else -> NORMAL
                    }
                }
                else -> if (type.startsWith("computer.safety.")) {
                    Classification(protected = true, immediatePreempt = false, cleanVoiceStop = false)
                } else {
                    NORMAL
                }
            }
        }
    }
}
