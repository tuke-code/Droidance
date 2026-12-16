// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.voice

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.concurrent.TimeUnit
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
    private val context: Context,
    private val endpoint: SpeechEndpoint?,
    private val audio: LiveAudio
) {
    suspend fun speak(text: Flow<String>) {
        val sink = audio.sink()
        when (endpoint?.tts) {
            null -> systemSpeech(phrases(text))
            TtsProvider.COMPATIBLE -> phrases(text).collect { stream(request(endpoint, it), sink) }
            TtsProvider.QWEN, TtsProvider.DOUBAO -> SynthesisSocket.stream(endpoint, text, sink)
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

    private suspend fun systemSpeech(phrases: Flow<String>) = withContext(Dispatchers.Main.immediate) {
        val init = CompletableDeferred<Int>()
        val tts = TextToSpeech(context.applicationContext) { init.complete(it) }
        try {
            check(withTimeoutOrNull(10_000) { init.await() } == TextToSpeech.SUCCESS)
            check(tts.setLanguage(context.resources.configuration.locales[0]) >= 0)
            phrases.collect { text ->
                val done = CompletableDeferred<Boolean>()
                val id = java.util.UUID.randomUUID().toString()
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) = Unit
                    override fun onDone(utteranceId: String?) { if (utteranceId == id) done.complete(true) }
                    @Deprecated("Android calls this callback for older engines")
                    override fun onError(utteranceId: String?) { done.complete(false) }
                    override fun onStop(utteranceId: String?, interrupted: Boolean) { done.complete(false) }
                })
                currentCoroutineContext().ensureActive()
                check(tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) == TextToSpeech.SUCCESS)
                check(withTimeoutOrNull(120_000) { done.await() } == true)
            }
        } finally {
            runCatching { tts.stop() }
            tts.shutdown()
        }
    }

    companion object {
        private val http by lazy {
            OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false).readTimeout(30, TimeUnit.SECONDS).build()
        }

        // One-shot engines accept complete phrases. Bound the wait on unpunctuated text.
        internal fun phrases(text: Flow<String>) = flow {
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
                        (pending.length >= 48 && ch.isWhitespace()) ||
                        (pending.length >= 96 && !ch.isHighSurrogate())) flush()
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
            return Request.Builder().url(endpoint.url)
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
