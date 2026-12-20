// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.channels.Channel
import java.util.Locale

internal suspend fun recognizeLocally(
    context: Context,
    offline: Boolean,
    audio: LiveAudio,
    ready: suspend () -> Unit,
    onSpeech: () -> Unit,
    partial: (String) -> Unit,
    finalText: (String) -> Unit
) {
    if (offline) {
        recognizeSenseVoice(context, audio, ready, onSpeech, finalText)
        return
    }
    check(SpeechRecognizer.isRecognitionAvailable(context))
    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
    var announced = false
    var busy = 0
    // The platform owns the microphone for one request at a time. Never start a parallel AudioRecord.
    while (currentCoroutineContext().isActive) {
        var completed = false
        val listener = SystemListener()
        val recognizer = withContext(NonCancellable + Dispatchers.Main.immediate) {
            SpeechRecognizer.createSpeechRecognizer(context)
        }
        try {
            withContext(Dispatchers.Main.immediate) {
                recognizer.setRecognitionListener(listener)
                recognizer.startListening(intent)
            }
            for (event in listener.events) {
                when (event) {
                    is SpeechEvent.Error -> {
                        when (event.code) {
                            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> busy = 0
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> check(++busy <= 3)
                            else -> error("SpeechRecognizer error ${event.code}")
                        }
                        break
                    }
                    SpeechEvent.Ready -> if (!announced) {
                        announced = true
                        ready()
                    }
                    SpeechEvent.Onset -> onSpeech()
                    is SpeechEvent.Transcript -> {
                        if (event.text.isNotBlank()) {
                            if (event.done) finalText(event.text) else partial(event.text)
                        }
                        if (event.done) {
                            completed = true
                            busy = 0
                            break
                        }
                    }
                }
            }
        } finally {
            listener.events.close()
            withContext(NonCancellable + Dispatchers.Main.immediate) { recognizer.destroy() }
        }
        delay(when { busy > 0 -> 500L; completed -> 40L; else -> 150L })
    }
}

private sealed interface SpeechEvent {
    data object Ready : SpeechEvent
    data object Onset : SpeechEvent
    data class Transcript(val text: String, val done: Boolean) : SpeechEvent
    data class Error(val code: Int) : SpeechEvent
}

private class SystemListener : RecognitionListener {
    val events = Channel<SpeechEvent>(Channel.UNLIMITED)
    override fun onReadyForSpeech(params: Bundle?) { events.trySend(SpeechEvent.Ready) }
    override fun onBeginningOfSpeech() { events.trySend(SpeechEvent.Onset) }
    override fun onRmsChanged(rmsdB: Float) = Unit
    override fun onBufferReceived(buffer: ByteArray?) = Unit
    override fun onEndOfSpeech() = Unit
    override fun onError(error: Int) { events.trySend(SpeechEvent.Error(error)) }
    override fun onResults(results: Bundle?) = report(results, true)
    override fun onPartialResults(partialResults: Bundle?) = report(partialResults, false)
    override fun onEvent(eventType: Int, params: Bundle?) = Unit

    private fun report(results: Bundle?, done: Boolean) {
        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
        events.trySend(SpeechEvent.Transcript(text.orEmpty(), done))
    }
}

internal fun offlineVoice(engine: TextToSpeech): android.speech.tts.Voice? {
    val locale = Locale.getDefault()
    fun installed(voice: android.speech.tts.Voice) = !voice.isNetworkConnectionRequired &&
        TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in voice.features.orEmpty()
    // Some engines use vendor language codes for the active voice instead of Android locales.
    return engine.voices.orEmpty().filter { installed(it) && it.locale.language == locale.language }
        .maxByOrNull { if (it.locale == locale) 1 else 0 }
        ?: engine.voice?.takeIf(::installed)
        ?: engine.defaultVoice?.takeIf(::installed)
}

internal suspend fun speakLocally(
    context: Context,
    text: String,
    offline: Boolean = false,
    rate: Float = 1f
) = withContext(Dispatchers.IO) {
    SessionSpeaker(context).use { it.speak(text, offline, rate) }
}

/** Bind the device voice once alongside recognition. A cancelled utterance releases the
 * playback lock before a correction can enqueue a new utterance. */
internal class SessionSpeaker(context: Context) : AutoCloseable {
    private val initialized = CompletableDeferred<Int>()
    private val engine = TextToSpeech(context.applicationContext) { initialized.complete(it) }
    private val playback = kotlinx.coroutines.sync.Mutex()
    private var sequence = 0L

    suspend fun speak(text: String, offline: Boolean, rate: Float) = playback.withLock {
        try {
            check(withTimeoutOrNull(10000) { initialized.await() } == TextToSpeech.SUCCESS)
            if (offline) {
                val voice = offlineVoice(engine)
                check(engine.setVoice(checkNotNull(voice)) == TextToSpeech.SUCCESS)
            }
            check(engine.setSpeechRate(rate) == TextToSpeech.SUCCESS)
            for (chunk in text.chunked(TextToSpeech.getMaxSpeechInputLength())) {
                currentCoroutineContext().ensureActive()
                val id = (++sequence).toString()
                val done = CompletableDeferred<Boolean>()
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) = Unit
                    override fun onDone(utteranceId: String?) { if (utteranceId == id) done.complete(true) }
                    @Deprecated("Required by Android")
                    override fun onError(utteranceId: String?) { if (utteranceId == id) done.complete(false) }
                    override fun onStop(utteranceId: String?, interrupted: Boolean) {
                        if (utteranceId == id) done.complete(false)
                    }
                })
                check(engine.speak(chunk, TextToSpeech.QUEUE_FLUSH, null, id) == TextToSpeech.SUCCESS)
                check(withTimeoutOrNull(15000L + chunk.length * 1000L) { done.await() } == true)
            }
        } finally {
            engine.stop()
            engine.setOnUtteranceProgressListener(null)
        }
    }

    override fun close() = engine.shutdown()
}
