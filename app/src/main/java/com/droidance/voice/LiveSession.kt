// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.os.SystemClock
import android.util.Base64
import com.droidance.runtime.RuntimeProcessClient
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.*
import okio.ByteString
import java.util.concurrent.TimeUnit

internal class LiveSession(
    endpoint: LiveEndpoint,
    client: RuntimeProcessClient,
    id: String,
    private val visible: () -> Boolean,
    confirm: suspend (LiveEvent.Call, ByteArray) -> Boolean,
    private val sockets: WebSocket.Factory = http,
    private val stats: LiveStats = LiveStats(),
    private val caption: (String) -> Unit = {},
    private val controls: LiveControls = LiveControls()
) {
    private val protocol = LiveProtocol(endpoint)
    private val execution = LiveExecution(client, id, visible, confirm, stats, caption)
    private val audio = execution.audio
    private val frames = execution.frames
    private data class Inbound(val epoch: Long, val events: List<LiveEvent>, val image: ByteArray?)
    private val events = Channel<Inbound>(128)
    private val upload = Mutex()
    @Volatile private var lastImage: ByteArray? = null
    @Volatile private var disconnected = false
    private var responseFrame: ByteArray? = null
    private var responseStarted = false
    private var sentAt = 0L
    private lateinit var socket: WebSocket
    private lateinit var setup: String

    private fun disconnect() {
        disconnected = true
        execution.interrupt()
        events.close()
    }

    private fun receive(parsed: List<LiveEvent>) {
        if (parsed.isEmpty() || disconnected) return
        if (parsed.any { it == LiveEvent.Interrupted || it == LiveEvent.Failed }) {
            execution.interrupt()
            responseFrame = null
            responseStarted = false
        }
        if (LiveEvent.Started in parsed) {
            responseFrame = lastImage
            responseStarted = true
        }
        val view = if (responseStarted) responseFrame else lastImage
        if (parsed.any { it is LiveEvent.Call }) {
            responseFrame = null
            responseStarted = false
        }
        if (!events.trySend(Inbound(execution.epoch, parsed, view)).isSuccess) disconnect()
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!webSocket.send(setup)) disconnect()
        }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = disconnect()
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = disconnect()
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = onMessage(webSocket, bytes.utf8())
        override fun onMessage(webSocket: WebSocket, text: String) = receive(protocol.parse(text))
    }

    private fun send(data: String) {
        check(!disconnected && visible() && socket.queueSize() < 512 * 1024 && socket.send(data))
    }

    /** Only the network writer is throttled. Sample and action jobs never queue old frames. */
    private suspend fun publish(priority: Boolean) = upload.withLock {
        if (execution.reviewing) return@withLock
        var latest = frames.latest()
        if (latest.contentEquals(lastImage)) return@withLock
        val wait = sentAt + protocol.frameIntervalMs - SystemClock.elapsedRealtime()
        if (wait > 0) {
            if (!priority) return@withLock
            delay(wait)
            latest = frames.latest()
        }
        if (!execution.reviewing && !disconnected && !latest.contentEquals(lastImage)) {
            send(protocol.image(Base64.encodeToString(latest, Base64.NO_WRAP)))
            sentAt = SystemClock.elapsedRealtime()
            lastImage = latest
            stats.images.incrementAndGet()
        }
    }

    suspend fun run(instructions: String, ready: suspend () -> Unit): Unit = coroutineScope {
        setup = protocol.setup(instructions, LiveActions.declarations())
        val transport = sockets.newWebSocket(protocol.request, listener)
        socket = transport
        try {
            check(withTimeoutOrNull(20_000) { events.receive().events.singleOrNull() } == LiveEvent.Ready)
            ready()
            val firstAudio = CompletableDeferred<Unit>()
            launch { frames.monitor() }
            launch { audio.play(speed = protocol.endpoint.speed) }
            launch { controls.speaker.collect { if (!it) audio.interrupt() } }
            launch {
                controls.microphone.collectLatest { enabled ->
                    if (!enabled) {
                        execution.speech(false)
                        firstAudio.complete(Unit)
                        return@collectLatest
                    }
                    audio.record(protocol.inputRate, { active ->
                        execution.speech(active)
                        if (active) {
                            protocol.localInterruption()
                            if (!events.trySend(Inbound(execution.epoch, listOf(LiveEvent.Interrupted), null)).isSuccess) disconnect()
                        }
                    }) {
                        send(protocol.audio(it))
                        firstAudio.complete(Unit)
                    }
                }
            }
            firstAudio.await()
            publish(true)
            launch {
                while (isActive) {
                    delay(75)
                    publish(false)
                }
            }
            val seen = mutableSetOf<String>()
            var action: Job? = null
            var early: Pair<String, Deferred<String>>? = null
            while (isActive) {
                val (epoch, group, frame) = events.receive()
                if (disconnected || LiveEvent.Failed in group) error("Live protocol error")
                if (LiveEvent.Interrupted in group) {
                    early?.second?.cancelAndJoin()
                    action?.cancelAndJoin()
                    early = null
                }
                if (epoch != execution.epoch) continue
                for (event in group) when (event) {
                    is LiveEvent.CompletedTap -> {
                        val call = event.call
                        check(early == null && action?.isActive != true && seen.add(call.id))
                        val pending = async {
                            if (frame == null) "withheld" else execution.execute(listOf(call), frame, epoch).single()
                        }
                        early = call.id to pending
                        action = pending
                    }
                    is LiveEvent.Caption -> caption(event.text)
                    is LiveEvent.Audio -> if (controls.speaker.value && !execution.hearing) audio.enqueue(event.base64)
                    else -> Unit
                }
                val calls = group.filterIsInstance<LiveEvent.Call>()
                if (calls.isEmpty()) continue
                val sent = early
                early = null
                val remaining = if (sent == null) calls else {
                    check(calls.first().id == sent.first)
                    calls.drop(1)
                }
                check(calls.size <= 16 && remaining.all { seen.add(it.id) })
                if (sent == null && action?.isActive == true) error("Overlapping live responses")
                action = launch {
                    // The first tap can change the view. Return its real receipt once and
                    // require a fresh decision for any subsequently generated suffix.
                    val results = when {
                        sent != null -> try {
                            listOf(sent.second.await()) + List(remaining.size) { "withheld" }
                        } finally { sent.second.cancel() }
                        frame == null -> List(calls.size) { "withheld" }
                        else -> execution.execute(calls, frame, epoch)
                    }
                    if (!execution.valid(epoch)) return@launch
                    publish(true)
                    if (execution.valid(epoch)) protocol.results(calls, results).forEach(::send)
                }
            }
        } finally {
            disconnected = true
            events.cancel()
            transport.cancel()
        }
    }

    companion object {
        private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).pingInterval(15, TimeUnit.SECONDS).build()
    }
}
