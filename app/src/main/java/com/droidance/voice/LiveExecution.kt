// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.os.SystemClock
import com.droidance.core.agent.tools.ModelCoordinateMapper.Point
import com.droidance.runtime.RuntimeProcessClient
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Aggregate counters only. No captured content or transcriptions are retained. */
internal class LiveStats {
    val images = AtomicInteger()
    val actions = AtomicInteger()
    val interrupts = AtomicInteger()
    val speculative = AtomicInteger()
    val reused = AtomicInteger()
    @Volatile var actionMs = 0L
    @Volatile var frames: LiveFrames? = null
}

internal class LiveExecution(
    client: RuntimeProcessClient,
    private val id: String,
    private val visible: () -> Boolean,
    private val confirm: suspend (LiveEvent.Call, ByteArray) -> Boolean,
    val stats: LiveStats,
    private val caption: (String) -> Unit = {}
) {
    val frames = LiveFrames(client, id).also { stats.frames = it }
    val audio = LiveAudio()
    private val generation = AtomicLong()
    val epoch get() = generation.get()
    @Volatile var hearing = false
        private set
    @Volatile var reviewing = false
        private set

    fun valid(token: Long) = epoch == token && !hearing && visible()
    fun interrupt() {
        generation.incrementAndGet()
        stats.interrupts.incrementAndGet()
        audio.interrupt()
    }

    fun speech(active: Boolean) {
        hearing = active
        if (active) {
            frames.speaking()
            interrupt()
        }
    }

    private var tapEpoch = -1L
    private var tapFrame: ByteArray? = null
    private val delivered = mutableSetOf<Point>()

    /** Only one complete model turn at a time. A changed view invalidates the rest of a batch. */
    suspend fun execute(calls: List<LiveEvent.Call>, expected: ByteArray, token: Long): List<String> {
        val results = MutableList(calls.size) { "withheld" }
        if (calls.size !in 1..4 || !valid(token) ||
            calls.map { it.id }.distinct().size != calls.size ||
            (calls.size > 1 && calls.any { it.name != "tap" || LiveActions.requiresConfirmation(it) })) {
            return results
        }
        if (calls.any { !LiveActions.validate(it) }) return results
        if (tapEpoch != token || !expected.contentEquals(tapFrame)) {
            tapEpoch = token
            tapFrame = expected
            delivered.clear()
        }
        for ((index, call) in calls.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (!valid(token)) break
            val point = if (call.name == "tap") Point(call.arguments.getInt("x"), call.arguments.getInt("y")) else null
            if (point != null && delivered.any {
                    kotlin.math.abs(point.x - it.x) <= 5 && kotlin.math.abs(point.y - it.y) <= 5
                }) continue
            if (LiveActions.requiresConfirmation(call)) {
                reviewing = true
                frames.pause(true)
                val allowed = try {
                    withTimeoutOrNull(20_000) { confirm(call, expected) } == true
                } finally {
                    withContext(NonCancellable) {
                        delay(100)
                        frames.pause(false)
                        reviewing = false
                    }
                }
                if (!allowed) {
                    results[index] = "rejected"
                    break
                }
            }
            val started = SystemClock.elapsedRealtime()
            if (!valid(token) || !frames.verify(expected)) {
                results[index] = "screen changed"
                break
            }
            if (!LiveActions.requiresConfirmation(call)) {
                call.arguments.optString("reason").takeIf(String::isNotBlank)?.let(caption)
            }
            val job = currentCoroutineContext().job
            val ok = frames.act(LiveActions.payload(id, call)) { job.isActive && valid(token) }
            if (call.name == "highlight" || call.name == "arrow") {
                results[index] = if (ok) "annotation displayed, no input" else "annotation unavailable"
                break
            }
            if (ok) stats.actions.incrementAndGet()
            results[index] = if (ok) "input delivered" else "input failed"
            if (!ok) break
            if (point != null) delivered.add(point)
            val after = frames.settled()
            stats.actionMs = SystemClock.elapsedRealtime() - started
            if (!after.contentEquals(expected)) {
                delivered.clear()
                break
            }
        }
        return results
    }
}
