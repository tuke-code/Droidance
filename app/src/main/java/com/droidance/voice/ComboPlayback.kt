// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow

/** One synthesis stream per reply. Opening a socket sends no reply text. */
internal class ComboPlayback(
    private val controls: LiveControls,
    private val scope: CoroutineScope,
    private val stopAudio: () -> Unit,
    private val synthesize: suspend (Flow<String>, () -> Unit) -> Unit,
    private val onFailure: () -> Unit,
    private val onFirstAudio: () -> Unit
) {
    constructor(
        endpoint: SpeechEndpoint, playback: LiveAudio, controls: LiveControls, scope: CoroutineScope,
        onFailure: () -> Unit, onFirstAudio: () -> Unit,
        pool: SynthesisSocket.ConnectionPool? = null
    ) : this(controls, scope, playback::interrupt, { parts, packet ->
        StreamSpeaker(endpoint, playback, pool).speak(parts, packet)
    }, onFailure, onFirstAudio)

    private class Reply {
        val parts = Channel<String>(32)
        lateinit var writer: Job
        var expiry: Job? = null
        var submitted = false
        @Volatile var sending = false
    }

    private var current: Reply? = null
    private val jobs = mutableSetOf<Job>()

    @Synchronized
    fun warmup() {
        if (current != null || !controls.speaker.value) return
        val reply = open()
        reply.expiry = scope.launch {
            delay(5_000)
            synchronized(this@ComboPlayback) {
                if (current === reply && !reply.submitted) {
                    current = null
                    reply.writer.cancel()
                }
            }
        }
    }

    @Synchronized
    fun append(text: String) {
        if (text.isBlank() || !controls.speaker.value) return
        val reply = current ?: open()
        reply.submitted = true
        reply.expiry?.cancel()
        if (!reply.parts.trySend(text).isSuccess) {
            current = null
            reply.writer.cancel()
            onFailure()
        }
    }

    @Synchronized
    fun finish() {
        val reply = current ?: return
        current = null
        reply.expiry?.cancel()
        if (reply.submitted) reply.parts.close() else reply.writer.cancel()
    }

    @Synchronized
    fun interrupt() {
        current?.expiry?.cancel()
        current = null
        jobs.toList().forEach { it.cancel() }
        jobs.clear()
        stopAudio()
    }

    // Called with the monitor held. Keep draining replies interruptible after finish().
    private fun open(): Reply {
        val reply = Reply()
        current = reply
        val previous = jobs.lastOrNull()
        val writer = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            previous?.join()
            var first = true
            try {
                synthesize(reply.parts.receiveAsFlow().onEach { reply.sending = true }) {
                    check(reply.sending && controls.speaker.value)
                    if (first) {
                        first = false
                        onFirstAudio()
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                synchronized(this@ComboPlayback) {
                    if (current === reply) current = null
                    if (isActive && reply.submitted && controls.speaker.value) onFailure()
                }
            }
        }
        reply.writer = writer
        jobs.add(writer)
        writer.invokeOnCompletion {
            reply.parts.cancel()
            synchronized(this) {
                jobs.remove(writer)
                if (current === reply) current = null
                reply.expiry?.cancel()
            }
        }
        writer.start()
        return reply
    }
}
