// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.media.MediaRecorder
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** OpenAI-compatible, one request per utterance. Audio never goes to disk. */
internal object CloudSpeech {
    const val RATE = 16000
    private val http by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(45, TimeUnit.SECONDS).build()
    }

    private fun request(endpoint: SpeechEndpoint, body: RequestBody): Request {
        val builder = Request.Builder().url(endpoint.url).keyId(endpoint.keyId)
        if (endpoint.key.isNotBlank()) builder.header("Authorization", "Bearer ${endpoint.key}")
        return builder.post(body).build().also { require(it.isHttps) }
    }

    fun transcription(endpoint: SpeechEndpoint, samples: ShortArray, count: Int): Request {
        require(count in 1..samples.size)
        val bytes = count * 2
        val wav = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray())
            putInt(16).putShort(1).putShort(1).putInt(RATE).putInt(RATE * 2)
            putShort(2).putShort(16).put("data".toByteArray()).putInt(bytes)
            asShortBuffer().put(samples, 0, count)
        }.array()
        return request(endpoint, MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("model", endpoint.model)
            .addFormDataPart("file", "voice.wav", wav.toRequestBody("audio/wav".toMediaType()))
            .build())
    }

    fun synthesis(endpoint: SpeechEndpoint, text: String) = request(endpoint, buildJsonObject {
        put("model", endpoint.model)
        put("input", text)
        put("voice", endpoint.voice)
        put("response_format", "mp3")
    }.toString().toRequestBody("application/json".toMediaType()))

    suspend fun send(request: Request, limit: Long): ByteArray = suspendCancellableCoroutine { result ->
        val call = http.newCall(request)
        result.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = result.resumeWithException(e)
            override fun onResponse(call: Call, response: Response) {
                result.resumeWith(runCatching {
                    response.use {
                        check(it.isSuccessful)
                        val source = checkNotNull(it.body).source()
                        check(!source.request(limit + 1))
                        source.readByteArray().also { data -> check(data.isNotEmpty()) }
                    }
                })
            }
        })
    }

    suspend fun speak(endpoint: SpeechEndpoint, text: String, speed: Float) {
        var start = 0
        while (start < text.length) {
            currentCoroutineContext().ensureActive()
            var end = minOf(start + 1024, text.length)
            if (end < text.length && text[end - 1].isHighSurrogate()) end--
            val audio = send(synthesis(endpoint, text.substring(start, end)), 8L * 1024 * 1024)
            play(audio, speed)
            start = end
        }
    }

    private suspend fun play(audio: ByteArray, speed: Float) {
        val player = MediaPlayer()
        try {
            suspendCancellableCoroutine<Unit> { result ->
                player.setDataSource(object : MediaDataSource() {
                    override fun getSize() = audio.size.toLong()
                    override fun close() = Unit
                    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                        if (position < 0 || position >= audio.size) return -1
                        val count = minOf(size, audio.size - position.toInt())
                        audio.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
                        return count
                    }
                })
                player.setOnPreparedListener {
                    if (result.isActive) runCatching {
                        if (speed != 1f) it.playbackParams = it.playbackParams.setSpeed(speed)
                        it.start()
                    }.onFailure(result::resumeWithException)
                }
                player.setOnCompletionListener { if (result.isActive) result.resume(Unit) }
                player.setOnErrorListener { _, _, _ ->
                    if (result.isActive) result.resumeWithException(IOException())
                    true
                }
                player.prepareAsync()
            }
        } finally {
            player.release()
        }
    }
}

internal class DictationRecording {
    @Volatile var finished = false

    // VoiceInput checks RECORD_AUDIO immediately before launching this capture.
    @SuppressLint("MissingPermission")
    suspend fun record(endpoint: SpeechEndpoint, onLevel: (Float) -> Unit): Request = withContext(Dispatchers.IO) {
        val rate = CloudSpeech.RATE
        val channel = AudioFormat.CHANNEL_IN_MONO
        val format = AudioFormat.ENCODING_PCM_16BIT
        val buffer = AudioRecord.getMinBufferSize(rate, channel, format)
        check(buffer > 0)
        val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, channel, format,
            maxOf(buffer, rate / 2))
        val samples = ShortArray(rate * 30)
        var used = 0
        try {
            ensureActive()
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            while (!finished && used < samples.size) {
                ensureActive()
                val n = recorder.read(samples, used, minOf(rate / 20, samples.size - used))
                check(n > 0)
                var peak = 0
                for (i in used until used + n) peak = maxOf(peak, kotlin.math.abs(samples[i].toInt()))
                used += n
                withContext(Dispatchers.Main) { onLevel((peak / 8192f).coerceAtMost(1f)) }
            }
        } finally {
            recorder.release()
        }
        // Never upload on timeout. Submission requires an explicit tap.
        check(finished)
        CloudSpeech.transcription(endpoint, samples, used)
    }
}
