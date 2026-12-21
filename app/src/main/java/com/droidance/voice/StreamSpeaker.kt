// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.voice

import java.util.concurrent.TimeUnit
import android.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSource

/** Streams PCM in small packets; the playback queue provides backpressure. */
internal class StreamSpeaker(
    private val endpoint: SpeechEndpoint,
    private val audio: LiveAudio,
    private val pool: SynthesisSocket.ConnectionPool? = null
) {
    suspend fun speak(text: Flow<String>, onPacket: () -> Unit = {}) {
        val enqueue = audio.sink()
        val sink: suspend (String) -> Unit = { pcm ->
            currentCoroutineContext().ensureActive()
            onPacket()
            enqueue(Base64.decode(pcm, Base64.DEFAULT))
        }
        when (endpoint.tts) {
            TtsProvider.COMPATIBLE -> phrases(text).collect { stream(request(endpoint, it), sink) }
            TtsProvider.QWEN, TtsProvider.DOUBAO -> SynthesisSocket.stream(endpoint, text, sink, pool)
        }
    }

    private suspend fun stream(request: Request, sink: suspend (String) -> Unit) = coroutineScope {
        val call = http.newCall(request)
        try {
            async(Dispatchers.IO) {
                call.execute().use { response ->
                    check(response.isSuccessful)
                    val body = checkNotNull(response.body)
                    check(body.contentType()?.type != "text" && body.contentType()?.subtype != "json")
                    packets(body.source(), sink)
                }
            }.await()
        } finally {
            call.cancel()
        }
    }

    companion object {
        private val http by lazy {
            OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false).readTimeout(30, TimeUnit.SECONDS).build()
        }

        // One-shot engines accept complete phrases. Bound the wait on unpunctuated text.
        internal fun phrases(text: Flow<String>, maxChars: Int = 96) = flow {
            val pending = StringBuilder()
            suspend fun flush() {
                if (pending.isNotBlank()) emit(pending.toString().trim())
                pending.clear()
            }
            text.collect { delta ->
                for (ch in delta) {
                    pending.append(ch)
                    if (ch in "。！？!?；;\n" ||
                        (pending.length >= 12 && ch in "，,、") ||
                        (pending.length >= maxChars / 2 && ch.isWhitespace()) ||
                        (pending.length >= maxChars && !ch.isHighSurrogate())) flush()
                }
            }
            flush()
        }

        internal fun request(endpoint: SpeechEndpoint, text: String): Request {
            require(endpoint.url.startsWith("https://") && endpoint.key.isNotBlank())
            val json = buildJsonObject {
                put("model", endpoint.model)
                put("input", text)
                put("voice", endpoint.voice)
                put("response_format", "pcm")
            }
            return Request.Builder().url(endpoint.url).keyId(endpoint.keyId)
                .header("Authorization", "Bearer ${endpoint.key}")
                .post(json.toString().toRequestBody("application/json".toMediaType())).build()
        }

        internal suspend fun packets(source: BufferedSource, emit: suspend (String) -> Unit) {
            var total = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val size = if (source.request(1920)) 1920L else source.buffer.size
                if (size == 0L) break
                total += size
                check(size % 2 == 0L && total <= 8L * 1024 * 1024)
                val packet = source.readByteString(size)
                currentCoroutineContext().ensureActive()
                emit(packet.base64())
            }
            check(total > 0)
        }
    }
}
