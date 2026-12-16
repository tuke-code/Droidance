// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.widget.Toast
import androidx.annotation.MainThread
import com.droidance.R
import kotlinx.coroutines.*

/** Only explicit, public reply text is queued. Never read tool output or diagnostics. */
@MainThread
class ReplySpeaker(private val context: Context) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private var engine: TextToSpeech? = null
    private var playback: Job? = null
    private var pending: String? = null
    private var ready = false
    private var closed = false

    fun speak(text: String) {
        if (closed || text.isBlank()) return
        stop()
        val output = runCatching { VoiceSettings.read(context).output }
            .getOrElse { return playbackFailed() }
        if (output != null) {
            playback = CoroutineScope(Dispatchers.Main).launch {
                try {
                    if (output.tts == TtsProvider.COMPATIBLE) {
                        CloudSpeech.speak(output, text)
                    } else withContext(Dispatchers.IO) {
                        val audio = LiveAudio()
                        launch { audio.play(android.media.AudioAttributes.USAGE_MEDIA) }
                        try {
                            StreamSpeaker(context, output, audio).speak(kotlinx.coroutines.flow.flowOf(text))
                        } finally {
                            audio.finish()
                        }
                    }
                } catch (failure: CancellationException) {
                    throw failure
                } catch (_: Exception) {
                    if (isActive) playbackFailed()
                }
            }
            return
        }
        pending = text
        if (ready) return readPending()
        if (engine != null) return
        try {
            engine = TextToSpeech(context.applicationContext) { status ->
                main.post {
                    if (!closed) {
                        ready = status == TextToSpeech.SUCCESS && runCatching {
                            (engine?.setLanguage(context.resources.configuration.locales[0]) ?: -1) >= 0
                        }.getOrDefault(false)
                        if (ready) readPending() else unavailable()
                    }
                }
            }
        } catch (_: RuntimeException) { unavailable() }
    }

    private fun readPending() {
        val text = pending ?: return
        pending = null
        val tts = engine ?: return
        val max = TextToSpeech.getMaxSpeechInputLength() - 1
        var start = 0
        while (start < text.length) {
            var end = minOf(start + max, text.length)
            if (text[end - 1].isHighSurrogate() && end < text.length) end--
            val mode = if (start == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            if (runCatching { tts.speak(text.substring(start, end), mode, null, "reply-$start") }
                    .getOrDefault(TextToSpeech.ERROR) == TextToSpeech.ERROR) return unavailable()
            start = end
        }
    }

    private fun unavailable() {
        pending = null
        ready = false
        runCatching { engine?.shutdown() }
        engine = null
        Toast.makeText(context, R.string.voice_speaker_missing, Toast.LENGTH_SHORT).show()
    }

    private fun playbackFailed() =
        Toast.makeText(context, R.string.voice_synthesis_failed, Toast.LENGTH_SHORT).show()

    fun stop() {
        playback?.cancel()
        playback = null
        pending = null
        runCatching { engine?.stop() }
    }

    override fun close() {
        closed = true
        stop()
        runCatching { engine?.shutdown() }
        engine = null
    }
}
