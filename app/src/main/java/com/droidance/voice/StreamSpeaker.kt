// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.voice

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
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
    suspend fun speak(text: String) {
        if (text.isBlank()) return
        if (endpoint == null) return systemSpeech(text)
        var start = 0
        while (start < text.length) {
            currentCoroutineContext().ensureActive()
            var end = minOf(start + 1024, text.length)
            if (end < text.length && text[end - 1].isHighSurrogate()) end--
            stream(request(endpoint, text.substring(start, end)))
            start = end
        }
    }

    private suspend fun stream(request: Request) = coroutineScope {
        val call = http.newCall(request)
        try {
            async(Dispatchers.IO) {
                call.execute().use { response ->
                    check(response.isSuccessful)
                    val body = checkNotNull(response.body)
                    check(body.contentType()?.type != "text" && body.contentType()?.subtype != "json")
                    packets(body.source()) { audio.enqueuePcm(it) }
                }
            }.await()
        } finally {
            call.cancel()
        }
    }

    private suspend fun systemSpeech(text: String) = withContext(Dispatchers.Main.immediate) {
        val init = CompletableDeferred<Int>()
        val tts = TextToSpeech(context.applicationContext) { init.complete(it) }
        try {
            check(withTimeoutOrNull(10_000) { init.await() } == TextToSpeech.SUCCESS)
            check(tts.setLanguage(context.resources.configuration.locales[0]) >= 0)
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
