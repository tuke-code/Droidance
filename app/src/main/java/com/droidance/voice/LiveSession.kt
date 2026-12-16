// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import com.droidance.runtime.RuntimeProcessClient
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.*
import okio.ByteString
import java.util.concurrent.TimeUnit

internal class LiveSession(
    endpoint: LiveEndpoint,
    private val client: RuntimeProcessClient,
    private val id: String,
    private val visible: () -> Boolean,
    private val confirm: suspend (LiveEvent.Call, ByteArray) -> Boolean,
    private val sockets: WebSocket.Factory = http
) {
    private val protocol = LiveProtocol(endpoint)
    private val audio = LiveAudio()
    private val generation = java.util.concurrent.atomic.AtomicLong()
    private val events = Channel<Pair<Long, LiveEvent>>(128)
    private val display = Mutex()
    private var lastImage: ByteArray? = null
    private var sentAt = 0L
    private lateinit var socket: WebSocket
    private val args = Bundle().apply { putString("id", id) }

    private fun disconnect() {
        generation.incrementAndGet()
        events.close()
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!webSocket.send(setup)) disconnect()
        }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { disconnect() }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { disconnect() }
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = onMessage(webSocket, bytes.utf8())
        override fun onMessage(webSocket: WebSocket, text: String) {
            val parsed = protocol.parse(text)
            if (parsed.count { it is LiveEvent.Call } > 1) {
                disconnect()
                return
            }
            for (event in parsed) {
                if (event == LiveEvent.Interrupted || event == LiveEvent.Failed) generation.incrementAndGet()
                if (!events.trySend(generation.get() to event).isSuccess) disconnect()
            }
        }
    }

    private lateinit var setup: String
    private fun send(data: String) {
        check(visible() && socket.queueSize() < 512 * 1024 && socket.send(data))
    }

    private suspend fun capture(): ByteArray {
        val jpeg = requireNotNull(client.transfer("liveFrame", args).getByteArray("jpeg"))
        currentCoroutineContext().ensureActive()
        return jpeg
    }

    private suspend fun observe(force: Boolean) {
        val wait = sentAt + 1010 - SystemClock.elapsedRealtime()
        if (wait > 0) delay(wait)
        val jpeg = capture()
        if (force || !jpeg.contentEquals(lastImage)) {
            send(protocol.image(Base64.encodeToString(jpeg, Base64.NO_WRAP)))
            sentAt = SystemClock.elapsedRealtime()
            lastImage = jpeg
        }
    }

    private suspend fun perform(call: LiveEvent.Call, epoch: Long) {
        display.withLock {
            // Keep the approval panel out of the model's screen stream. A decision is
            // valid for this call and the displayed frame only.
            val frame = lastImage
            if (epoch != generation.get()) return
            val review = LiveActions.requiresConfirmation(call)
            val approved = frame != null && LiveActions.validate(call) &&
                (!review || withTimeoutOrNull(20_000) { confirm(call, frame) } == true)
            if (approved && review) delay(120)
            // The local stale-frame check does not consume a provider frame interval.
            val status = when {
                !approved -> "rejected"
                !frame.contentEquals(capture()) -> {
                    observe(true)
                    "screen changed"
                }
                else -> {
                    currentCoroutineContext().ensureActive()
                    if (epoch != generation.get()) return
                    check(visible())
                    val ok = client.transfer("liveAct", LiveActions.payload(id, call)).getBoolean("ok")
                    delay(250)
                    observe(true)
                    if (ok) "input delivered" else "input failed"
                }
            }
            currentCoroutineContext().ensureActive()
            if (epoch != generation.get()) return
            protocol.result(call.id, call.name, status).forEach(::send)
        }
    }

    suspend fun run(instructions: String, ready: suspend () -> Unit): Unit = coroutineScope {
        setup = protocol.setup(instructions, LiveActions.declarations())
        val transport = sockets.newWebSocket(protocol.request, listener)
        socket = transport
        try {
            check(withTimeoutOrNull(20_000) { events.receive().second } == LiveEvent.Ready)
            ready()
            val firstAudio = CompletableDeferred<Unit>()
            launch { audio.play() }
            launch {
                audio.record(protocol.inputRate) {
                    send(protocol.audio(it))
                    firstAudio.complete(Unit)
                }
            }
            firstAudio.await()
            display.withLock { observe(true) }
            launch {
                while (isActive) {
                    delay(1010)
                    display.withLock { observe(false) }
                }
            }
            val seen = mutableSetOf<String>()
            var action: Job? = null
            while (isActive) {
                val (epoch, event) = events.receive()
                when (event) {
                    LiveEvent.Failed -> error("Live protocol error")
                    LiveEvent.Interrupted -> {
                        audio.interrupt()
                        action?.cancelAndJoin()
                    }
                    LiveEvent.Ready -> Unit
                    is LiveEvent.Audio -> audio.enqueue(event.base64)
                    is LiveEvent.Call -> {
                        check(seen.add(event.id) && action?.isActive != true)
                        action = launch { perform(event, epoch) }
                    }
                }
            }
        } finally {
            events.cancel()
            transport.cancel()
        }
    }

    companion object {
        private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).pingInterval(15, TimeUnit.SECONDS).build()
    }
}
