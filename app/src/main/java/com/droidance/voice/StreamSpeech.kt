// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.voice

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okhttp3.*
import okio.ByteString
import okio.ByteString.Companion.toByteString
import okio.ByteString.Companion.encodeUtf8

/** A single speech session. Do not replay audio or partial commands after connection loss. */
internal class StreamSpeech(
    provider: AsrProvider,
    endpoint: SpeechEndpoint,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    private val onStable: (String) -> Unit = {},
    private val onEmpty: () -> Unit = {}
) {
    private val protocol = RecognitionProtocol(provider, endpoint, onPartial, onFinal, onStable, onEmpty)
    @Volatile private var socket: WebSocket? = null

    fun send(pcm: ByteArray) {
        val target = checkNotNull(socket)
        val bytes = pcm.toByteString()
        require(bytes.size > 0 && bytes.size % 2 == 0)
        check(target.queueSize() < 32_000 && protocol.send(target, bytes))
    }

    suspend fun run(ready: suspend () -> Unit) = coroutineScope {
        val connected = CompletableDeferred<Unit>()
        val events = Channel<ByteString>(64)
        val failure = CompletableDeferred<Unit>()
        val listener = object : WebSocketListener() {
            private fun failed() {
                failure.complete(Unit)
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = failed()
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = failed()
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (protocol.open(webSocket)) connected.complete(Unit)
                else failed()
            }
            override fun onMessage(webSocket: WebSocket, text: String) = onMessage(webSocket, text.encodeUtf8())
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (!events.trySend(bytes).isSuccess) failed()
            }
        }
        val transport = http.newWebSocket(protocol.request, listener)
        try {
            launch {
                failure.await()
                throw IOException("Live transcription disconnected")
            }
            if (withTimeoutOrNull(15_000) { connected.await() } == null)
                throw IOException("Transcription handshake timed out")
            socket = transport
            ready()
            for (message in events) protocol.receive(message)
        } finally {
            socket = null
            events.cancel()
            transport.cancel()
        }
    }

    companion object {
        private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).pingInterval(15, TimeUnit.SECONDS).build()
    }
}
