// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.droidance.R
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val SYSTEM_VOICE = "SYSTEM"

private fun defaultRecognition(context: Context) =
    runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)

private fun deviceRecognition(context: Context) = Build.VERSION.SDK_INT >= 31 &&
    runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false)

internal class SystemRecognitionFailure(val code: Int) : Exception("SpeechRecognizer error $code") {
    val messageId get() = when (code) {
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> R.string.voice_permission_missing
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
            R.string.voice_recognition_language
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
            R.string.voice_recognition_network
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_AUDIO ->
            R.string.voice_recognition_busy
        else -> R.string.voice_recognition_failed
    }
}

internal fun systemSpeechAvailable(context: Context, kind: VoiceKind): Boolean = when (kind) {
    VoiceKind.INPUT -> false
    VoiceKind.OUTPUT -> context.packageManager.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0)
        .any { it.serviceInfo.enabled && it.serviceInfo.exported }
}

/** Keep one binding for the whole conversation. A cancelled phrase must stop before the next starts. */
internal class SystemSpeaker(
    context: Context,
    private val rate: Float,
    private val communicationUsage: Boolean = false
) : AutoCloseable {
    private val initialized = CompletableDeferred<Int>()
    private val engine = TextToSpeech(context.applicationContext) { initialized.complete(it) }
    private val locale = context.resources.configuration.locales[0]
    private val lock = Mutex()
    private var configured = false
    private var sequence = 0L

    suspend fun speak(text: String, onStart: () -> Unit = {}) = lock.withLock {
        if (!configured) {
            check(withTimeoutOrNull(10000) { initialized.await() } == TextToSpeech.SUCCESS)
            engine.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(if (communicationUsage) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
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
