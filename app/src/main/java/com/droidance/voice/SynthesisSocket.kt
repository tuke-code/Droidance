// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.encodeUtf8

/** One socket per reply. Never retry a partially played response. */
internal object SynthesisSocket {
    private val http by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).pingInterval(15, TimeUnit.SECONDS).build()
    }

    suspend fun stream(endpoint: SpeechEndpoint, text: Flow<String>, emit: suspend (String) -> Unit) =
        run(http, endpoint, text, emit)

    internal suspend fun run(factory: WebSocket.Factory, endpoint: SpeechEndpoint, text: Flow<String>,
                             emit: suspend (String) -> Unit) =
        run(factory, endpoint, text, emit, pool = null)

    /** Holds one authenticated Doubao WebSocket across replies in a single Live session. */
    internal class ConnectionPool : AutoCloseable {
        private val lock = Any()
        private var socket: WebSocket? = null
        private var inbound: Channel<ByteString>? = null
        private var endpointKey: String? = null

        fun take(key: String): Pair<WebSocket, Channel<ByteString>>? = synchronized(lock) {
            if (endpointKey != key) {
                closeLocked()
                return null
            }
            val s = socket ?: return null
            val ch = inbound ?: return null
            socket = null
            inbound = null
            endpointKey = null
            s to ch
        }

        fun release(key: String, ws: WebSocket, ch: Channel<ByteString>) = synchronized(lock) {
            if (socket != null) {
                runCatching { ch.cancel() }
                runCatching { ws.cancel() }
                return
            }
            socket = ws
            inbound = ch
            endpointKey = key
        }

        private fun closeLocked() {
            inbound?.cancel()
            socket?.cancel()
            inbound = null
            socket = null
            endpointKey = null
        }

        override fun close() = synchronized(lock) { closeLocked() }
    }

    internal suspend fun stream(endpoint: SpeechEndpoint, text: Flow<String>, emit: suspend (String) -> Unit,
                                pool: ConnectionPool?) =
        run(http, endpoint, text, emit, pool)

    internal suspend fun run(factory: WebSocket.Factory, endpoint: SpeechEndpoint, text: Flow<String>,
                             emit: suspend (String) -> Unit, pool: ConnectionPool?) = coroutineScope {
        require(endpoint.url.startsWith("wss://") && endpoint.key.isNotBlank())
        val reusable = pool != null && endpoint.tts == TtsProvider.DOUBAO
        val poolKey = "${endpoint.tts}|${endpoint.url}|${endpoint.model}|${endpoint.keyId}"
        val wire = when (endpoint.tts) {
            TtsProvider.QWEN -> Qwen(endpoint)
            TtsProvider.DOUBAO -> Doubao(endpoint)
            else -> error("Unsupported synthesis protocol")
        }
        val cached = if (reusable) pool?.take(poolKey) else null
        // Block only the OkHttp reader when playback falls behind. Cancelling the
        // channel releases that reader even if the device stopped consuming PCM.
        val inbound = cached?.second ?: Channel<ByteString>(8)
        val socket = cached?.first ?: factory.newWebSocket(wire.request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) = onMessage(webSocket, text.encodeUtf8())
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (bytes.size > 1_048_576) inbound.close()
                else inbound.trySendBlocking(bytes)
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { inbound.close() }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { inbound.close() }
        })
        suspend fun next() = withTimeoutOrNull(30_000) { inbound.receiveCatching().getOrNull() }
            ?: throw IOException("Synthesis disconnected")
        var completed = false
        try {
            if (cached != null && wire is Doubao) wire.startSessionOnly(socket, ::next)
            else wire.start(socket, ::next)
            val writer = launch {
                text.collect { part ->
                    ensureActive()
                    if (part.isNotEmpty()) {
                        while (socket.queueSize() > 65536) delay(10)
                        wire.append(socket, part)
                    }
                }
                wire.finish(socket)
            }
            val pcm = Buffer()
            var total = 0L
            while (true) {
                val bytes = wire.audio(next()) ?: break
                total += bytes.size
                check(total <= 8L * 1024 * 1024)
                pcm.write(bytes)
                while (pcm.size >= 2) {
                    ensureActive()
                    emit(pcm.readByteString(minOf(1920L, pcm.size and -2L)).base64())
                }
            }
            check(total > 0 && pcm.exhausted())
            writer.join()
            completed = true
        } finally {
            if (completed && reusable && !inbound.isClosedForReceive) {
                pool?.release(poolKey, socket, inbound)
            } else {
                inbound.cancel()
                socket.cancel()
            }
        }
    }

    private interface Wire {
        val request: Request
        suspend fun start(socket: WebSocket, next: suspend () -> ByteString)
        fun append(socket: WebSocket, text: String)
        fun finish(socket: WebSocket)
        /** Null ends the whole reply. Empty bytes represent metadata or a sentence boundary. */
        fun audio(frame: ByteString): ByteString?
    }

    private class Qwen(private val endpoint: SpeechEndpoint) : Wire {
        override val request = Request.Builder().keyId(endpoint.keyId)
            .url(("https://" + endpoint.url.removePrefix("wss://")).toHttpUrl().newBuilder()
                .setQueryParameter("model", endpoint.model).build())
            .header("Authorization", "Bearer ${endpoint.key}").build()

        private fun send(socket: WebSocket, type: String, body: JsonObjectBuilder.() -> Unit = {}) {
            check(socket.send(buildJsonObject {
                put("event_id", UUID.randomUUID().toString())
                put("type", type)
                body()
            }.toString()))
        }

        private fun event(bytes: ByteString) = Json.parseToJsonElement(bytes.utf8()).jsonObject.also {
            check("error" !in it)
        }

        override suspend fun start(socket: WebSocket, next: suspend () -> ByteString) {
            send(socket, "session.update") {
                putJsonObject("session") {
                    put("mode", "server_commit")
                    put("voice", endpoint.voice)
                    put("response_format", "pcm")
                    put("sample_rate", 24000)
                }
            }
            var reply = event(next())
            if (reply["type"]?.jsonPrimitive?.content == "session.created") reply = event(next())
            check(reply["type"]?.jsonPrimitive?.content == "session.updated")
        }

        override fun append(socket: WebSocket, text: String) =
            send(socket, "input_text_buffer.append") { put("text", text) }

        override fun finish(socket: WebSocket) = send(socket, "session.finish")

        override fun audio(frame: ByteString): ByteString? {
            val reply = event(frame)
            return when (reply.getValue("type").jsonPrimitive.content) {
                "session.finished" -> null
                "response.audio.delta" -> checkNotNull(reply.getValue("delta").jsonPrimitive.content.decodeBase64())
                "error", "response.failed" -> error("Synthesis failed")
                else -> ByteString.EMPTY
            }
        }
    }

    private class Doubao(private val endpoint: SpeechEndpoint) : Wire {
        private val session = UUID.randomUUID().toString()
        override val request = Request.Builder().url(endpoint.url).keyId(endpoint.keyId)
            .header("X-Api-Key", endpoint.key)
            .header("X-Api-Resource-Id", endpoint.model)
            .header("X-Api-Connect-Id", UUID.randomUUID().toString()).build()

        private fun send(socket: WebSocket, event: Int, text: String? = null) {
            val payload = buildJsonObject {
                if (event == 100 || event == 200) {
                    put("event", event)
                    putJsonObject("req_params") {
                        put("speaker", endpoint.voice)
                        if (text != null) put("text", text)
                        putJsonObject("audio_params") {
                            put("format", "pcm")
                            put("sample_rate", 24000)
                        }
                    }
                }
            }.toString().encodeUtf8()
            val data = Buffer().writeInt(0x11141000).writeInt(event)
            if (event >= 100) data.writeInt(session.length).writeUtf8(session)
            check(socket.send(data.writeInt(payload.size).write(payload).readByteString()))
        }

        private fun decode(bytes: ByteString): Pair<Int, ByteString> {
            val data = Buffer().write(bytes)
            val header = data.readInt()
            check(header ushr 24 == 0x11 && header and 0xF0F00 == 0x40000)
            val event = data.readInt()
            val kind = (header ushr 20) and 15
            check(kind == 9 || kind == 11 && event == 352)
            val id = data.readUtf8(data.readInt().also { check(it in 0..256) }.toLong())
            if (event >= 100) check(id == session)
            check(data.readInt().toLong() == data.size)
            return event to data.readByteString()
        }

        override suspend fun start(socket: WebSocket, next: suspend () -> ByteString) {
            send(socket, 1) // StartConnection
            check(decode(next()).first == 50)
            startSessionOnly(socket, next)
        }

        suspend fun startSessionOnly(socket: WebSocket, next: suspend () -> ByteString) {
            send(socket, 100) // StartSession
            check(decode(next()).first == 150)
        }

        override fun append(socket: WebSocket, text: String) = send(socket, 200, text)
        override fun finish(socket: WebSocket) = send(socket, 102)

        override fun audio(frame: ByteString): ByteString? {
            val (event, payload) = decode(frame)
            return when (event) {
                352 -> payload
                350, 351 -> ByteString.EMPTY
                152 -> null
                else -> error("Unexpected synthesis event")
            }
        }
    }
}
