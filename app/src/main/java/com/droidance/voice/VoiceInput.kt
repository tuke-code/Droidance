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
                val baseSettings = withContext(Dispatchers.IO) { VoiceSettings.read(context) }
                val settings = withContext(Dispatchers.IO) {
                    val configuredReady = baseSettings.inputReady(context)
                    when {
                        configuredReady -> baseSettings
                        LocalModel.SENSE_VOICE.installed(context) -> baseSettings.copy(inputSource = LOCAL_VOICE)
                        else -> baseSettings
                    }
                }
                val stream = settings.recognition
                if (settings.localModel != null && settings.localModel?.installed(context) == true) {
                    coroutineScope {
                        val collected = StringBuilder()
                        var lastPartial = ""
                        val speaking = java.util.concurrent.atomic.AtomicBoolean(false)
                        val pulseJob = launch(Dispatchers.Main) {
                            while (isActive && !stop.isCompleted) {
                                onLevel(if (speaking.get()) (0.45f + (System.currentTimeMillis() % 400) / 800f).coerceIn(0f, 1f) else 0.08f)
                                delay(90L)
                            }
                        }
                        val captureJob = launch(Dispatchers.IO) {
                            recognizeLocally(
                                context = context,
                                settings = settings,
                                capture = LiveAudio()::recordLocal,
                                ready = {},
                                onSpeech = { speaking.set(true) },
                                onQuiet = { speaking.set(false) },
                                partial = { draft ->
                                    val clean = draft.trim()
                                    if (clean.isNotEmpty()) {
                                        lastPartial = clean
                                        val preview = if (collected.isEmpty()) clean else "$collected $clean"
                                        launch(Dispatchers.Main) { onPartial(preview) }
                                    }
                                },
                                onEmpty = {},
                                stop = { stop.isCompleted }
                            ) { segment ->
                                val clean = segment.trim()
                                if (clean.isNotEmpty()) {
                                    lastPartial = ""
                                    if (collected.isNotEmpty()) collected.append(' ')
                                    collected.append(clean)
                                    val preview = collected.toString()
                                    launch(Dispatchers.Main) { onPartial(preview) }
                                }
                            }
                        }
                        try {
                            withTimeoutOrNull(35_000) {
                                // Stop immediately when user taps OK, giving the decoder a short drain window
                                // so the mic never stays open and confirmed text lands right into the composer.
                                val stopWaiter = launch { stop.await() }
                                while (captureJob.isActive && !stop.isCompleted) {
                                    delay(50L)
                                }
                                stopWaiter.cancel()
                                if (captureJob.isActive) {
                                    withTimeoutOrNull(1_200L) { captureJob.join() }
                                }
                            }
                        } finally {
                            pulseJob.cancel()
                            captureJob.cancelAndJoin()
                        }
                        collected.toString().trim().ifBlank { lastPartial }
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
        var latestDraft = ""
        val speech = StreamSpeech(provider, endpoint, { draft ->
            partial(draft)
            if (draft.isNotBlank()) latestDraft = draft.trim()
        }, { final.complete(it) })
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
                    // Flush trailing speech briefly, then immediately return confirmed or partial text.
                    val silence = ByteArray(3200)
                    repeat(4) { speech.send(silence); delay(60) }
                    delay(450)
                    final.complete("")
                }
            }
        }
        try {
            withTimeoutOrNull(30_000) { final.await() }.orEmpty().ifBlank { latestDraft }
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
