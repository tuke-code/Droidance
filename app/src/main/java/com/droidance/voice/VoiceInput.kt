// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.annotation.MainThread
import com.droidance.R
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** One foreground utterance using the same credentials as Live. */
@MainThread
class VoiceInput(private val context: Context) : AutoCloseable {
    private var recording: DictationRecording? = null
    private var finishStream: CompletableDeferred<Unit>? = null
    private var job: Job? = null
    private var closed = false

    fun start(onPartial: (String) -> Unit, onResult: (String) -> Unit, onError: (Int) -> Unit,
              onLevel: (Float) -> Unit) {
        if (closed) return
        cancel()
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            return onError(R.string.voice_permission_missing)
        val stop = CompletableDeferred<Unit>()
        finishStream = stop
        val capture = DictationRecording()
        recording = capture
        job = CoroutineScope(Dispatchers.Main).launch {
            val words = try {
                val settings = withContext(Dispatchers.IO) { VoiceSettings.read(context) }
                val stream = settings.recognition
                if (settings.inputSource == LOCAL_VOICE || settings.inputSource == SYSTEM_VOICE) {
                    coroutineScope {
                        val result = CompletableDeferred<String>()
                        var latest = ""
                        val captureJob = launch {
                            listenSpeech(context, settings, { words ->
                                launch(Dispatchers.Main) { latest = words; onPartial(words) }
                            }, { result.complete(it) }, onSpeech = { launch(Dispatchers.Main) { onLevel(1f) } })
                        }
                        val finish = launch { stop.await(); delay(1800); result.complete(latest) }
                        try {
                            withTimeoutOrNull(30_000) { result.await() }.orEmpty()
                        } finally {
                            captureJob.cancel()
                            finish.cancel()
                        }
                    }
                } else if (settings.streamProvider != null && stream != null) {
                    dictate(checkNotNull(settings.streamProvider), stream, stop, onPartial, onLevel)
                } else {
                    val endpoint = stream ?: return@launch onError(R.string.voice_unavailable)
                    val request = capture.record(endpoint, onLevel)
                    val response = CloudSpeech.send(request, 128 * 1024L)
                    val value = Json.parseToJsonElement(response.decodeToString()).jsonObject["text"]?.jsonPrimitive
                    check(value != null && value.isString)
                    value.content.trim()
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: SystemRecognitionFailure) {
                return@launch onError(failure.messageId)
            } catch (_: Exception) {
                return@launch onError(R.string.voice_failed)
            }
            ensureActive()
            if (words.isBlank()) onError(R.string.voice_no_match) else onResult(words)
        }
    }

    private suspend fun dictate(provider: AsrProvider, endpoint: SpeechEndpoint, stop: Deferred<Unit>,
                                partial: (String) -> Unit, level: (Float) -> Unit): String = coroutineScope {
        val final = CompletableDeferred<String>()
        val speech = StreamSpeech(provider, endpoint, partial, { final.complete(it) })
        val session = launch {
            speech.run {
                val mic = launch(Dispatchers.IO) {
                    LiveAudio().recordPcm(16000, { speaking ->
                        launch(Dispatchers.Main) { level(if (speaking) 1f else 0f) }
                    }, speech::send)
                }
                launch(Dispatchers.IO) {
                    stop.await()
                    mic.cancelAndJoin()
                    // Flush buffered speech without submitting an interim transcript.
                    val silence = ByteArray(3200)
                    repeat(12) { speech.send(silence); delay(100) }
                    delay(1500)
                    final.complete("")
                }
            }
        }
        try {
            withTimeoutOrNull(30_000) { final.await() }.orEmpty()
        } finally {
            session.cancel()
        }
    }

    fun finish() {
        recording?.finished = true
        finishStream?.complete(Unit)
    }

    fun cancel() {
        recording = null
        finishStream = null
        job?.cancel()
        job = null
    }

    override fun close() {
        closed = true
        cancel()
    }
}
