// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val SYSTEM_VOICE = "SYSTEM"

internal fun systemSpeechAvailable(context: Context, kind: VoiceKind): Boolean = when (kind) {
    VoiceKind.INPUT -> SpeechRecognizer.isRecognitionAvailable(context)
    VoiceKind.OUTPUT -> context.packageManager.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0)
        .any { it.serviceInfo.enabled && it.serviceInfo.exported }
}

internal suspend fun recognizeSystem(
    context: Context,
    visible: () -> Boolean,
    onQuiet: () -> Unit,
    ready: suspend () -> Unit,
    onSpeech: () -> Unit,
    partial: (String) -> Unit,
    finalText: (String) -> Unit
) {
    check(SpeechRecognizer.isRecognitionAvailable(context))
    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
    var announced = false
    var busy = 0
    // The platform owns the microphone for one request at a time. Never start a parallel AudioRecord.
    while (currentCoroutineContext().isActive) {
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
                check(visible())
                if (!announced && event !is SpeechEvent.Error) {
                    announced = true
                    ready()
                }
                when (event) {
                    is SpeechEvent.Error -> {
                        when (event.code) {
                            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> busy = 0
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> check(++busy <= 3)
                            else -> error("SpeechRecognizer error ${event.code}")
                        }
                        break
                    }
                    SpeechEvent.Ready -> Unit
                    SpeechEvent.Quiet -> onQuiet()
                    SpeechEvent.Onset -> onSpeech()
                    is SpeechEvent.Transcript -> {
                        if (event.text.isNotBlank()) {
                            if (event.done) finalText(event.text) else partial(event.text)
                        }
                        if (event.done) {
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
        delay(if (busy > 0) 500L else 150L)
    }
}

private sealed interface SpeechEvent {
    data object Ready : SpeechEvent
    data object Quiet : SpeechEvent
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
    override fun onEndOfSpeech() { events.trySend(SpeechEvent.Quiet) }
    override fun onError(error: Int) { events.trySend(SpeechEvent.Error(error)) }
    override fun onResults(results: Bundle?) = report(results, true)
    override fun onPartialResults(partialResults: Bundle?) = report(partialResults, false)
    override fun onEvent(eventType: Int, params: Bundle?) = Unit

    private fun report(results: Bundle?, done: Boolean) {
        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
        events.trySend(SpeechEvent.Transcript(text.orEmpty(), done))
    }
}

/** Keep one binding for the whole conversation. A cancelled phrase must stop before the next starts. */
internal class SystemSpeaker(context: Context, private val rate: Float) : AutoCloseable {
    private val initialized = CompletableDeferred<Int>()
    private val engine = TextToSpeech(context.applicationContext) { initialized.complete(it) }
    private val locale = context.resources.configuration.locales[0]
    private val lock = Mutex()
    private var configured = false
    private var sequence = 0L

    suspend fun speak(text: String, onStart: () -> Unit = {}) = lock.withLock {
        if (!configured) {
            check(withTimeoutOrNull(10000) { initialized.await() } == TextToSpeech.SUCCESS)
            engine.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            if (engine.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE) engine.language = locale
            check(engine.setSpeechRate(rate) == TextToSpeech.SUCCESS)
            configured = true
        }
        try {
            for (chunk in text.chunked(TextToSpeech.getMaxSpeechInputLength())) {
                currentCoroutineContext().ensureActive()
                val id = (++sequence).toString()
                val done = CompletableDeferred<Boolean>()
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) { if (utteranceId == id) onStart() }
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
        }
    }

    override fun close() {
        engine.shutdown()
    }
}
