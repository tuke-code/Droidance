// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.annotation.MainThread
import com.droidance.R
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** One explicit, foreground utterance. Late callbacks never reach a subsequent input. */
@MainThread
class VoiceInput(
    private val context: Context,
    private val localSession: Boolean = false,
    private val onSpeechStart: () -> Unit = {}
) : AutoCloseable {
    private val timer = Handler(Looper.getMainLooper())
    private var active: SpeechRecognizer? = null
    private var recording: DictationRecording? = null
    private var job: Job? = null
    private var closed = false

    fun start(onPartial: (String) -> Unit, onResult: (String) -> Unit, onError: (Int) -> Unit,
              onLevel: (Float) -> Unit) {
        if (closed) return
        cancel()
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            return onError(R.string.voice_permission_missing)
        val settings = runCatching { if (localSession) null else VoiceSettings.read(context) }
            .getOrElse { return onError(R.string.voice_failed) }
        val local = localSession || settings?.offlineDictation == true
        val endpoint = settings?.input
        if (endpoint != null) {
            val capture = DictationRecording()
            recording = capture
            job = CoroutineScope(Dispatchers.Main).launch {
                val words = try {
                    val request = capture.record(endpoint, onLevel)
                    val response = CloudSpeech.send(request, 128 * 1024L)
                    val value = Json.parseToJsonElement(response.decodeToString()).jsonObject["text"]?.jsonPrimitive
                    check(value != null && value.isString)
                    value.content.trim()
                } catch (failure: CancellationException) {
                    throw failure
                } catch (_: Exception) {
                    if (recording === capture) onError(R.string.voice_failed)
                    return@launch
                }
                if (recording === capture) {
                    recording = null
                    if (words.isBlank()) onError(R.string.voice_no_match) else onResult(words)
                }
            }
            return
        }
        val recognizer = runCatching {
            if (local) {
                if (android.os.Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context))
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                else null
            } else if (SpeechRecognizer.isRecognitionAvailable(context)) SpeechRecognizer.createSpeechRecognizer(context)
            else null
        }.getOrNull() ?: return onError(R.string.voice_unavailable)
        active = recognizer
        fun failed(message: Int) {
            if (active !== recognizer) return
            cancel()
            onError(message)
        }
        fun best(results: Bundle?) = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull { it.isNotBlank() }?.trim()
        val listener = object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() { if (active === recognizer) onSpeechStart() }
            override fun onEndOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) {
                if (active === recognizer) onLevel((rmsdB / 10f).coerceIn(0f, 1f))
            }
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
            override fun onPartialResults(partialResults: Bundle?) {
                if (active === recognizer) best(partialResults)?.let(onPartial)
            }
            override fun onResults(results: Bundle?) {
                if (active !== recognizer) return
                val text = best(results) ?: return failed(R.string.voice_no_match)
                cancel()
                onResult(text)
            }
            override fun onError(error: Int) = failed(when (error) {
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> R.string.voice_permission_missing
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> R.string.voice_no_match
                else -> R.string.voice_failed
            })
        }
        try {
            recognizer.setRecognitionListener(listener)
            timer.postDelayed({ failed(R.string.voice_no_match) }, 30_000L)
            recognizer.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, if (local) "zh-CN" else context.resources.configuration.locales[0].toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            })
        } catch (_: RuntimeException) { failed(R.string.voice_unavailable) }
    }

    fun finish() {
        recording?.finished = true
        runCatching { active?.stopListening() }
    }

    fun cancel() {
        recording = null
        job?.cancel()
        job = null
        timer.removeCallbacksAndMessages(null)
        val old = active ?: return
        active = null
        runCatching { old.cancel() }
        runCatching { old.destroy() }
    }

    override fun close() {
        closed = true
        cancel()
    }
}
