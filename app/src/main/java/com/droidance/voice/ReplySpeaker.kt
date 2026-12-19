// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.voice

import android.content.Context
import android.widget.Toast
import androidx.annotation.MainThread
import com.droidance.R
import kotlinx.coroutines.*

/** Only explicit, public reply text is queued. Never read tool output or diagnostics. */
@MainThread
class ReplySpeaker(private val context: Context) : AutoCloseable {
    private var playback: Job? = null
    private var closed = false

    fun speak(text: String) {
        if (closed || text.isBlank()) return
        stop()
        val output = runCatching { VoiceSettings.read(context).playback }
            .getOrElse { return playbackFailed() }
            ?: return playbackFailed()
        playback = CoroutineScope(Dispatchers.Main).launch {
            try {
                if (output.tts == TtsProvider.COMPATIBLE) {
                    CloudSpeech.speak(output, text)
                } else withContext(Dispatchers.IO) {
                    val audio = LiveAudio()
                    launch { audio.play(android.media.AudioAttributes.USAGE_MEDIA) }
                    try {
                        StreamSpeaker(output, audio).speak(kotlinx.coroutines.flow.flowOf(text))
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
    }

    private fun playbackFailed() =
        Toast.makeText(context, R.string.voice_synthesis_failed, Toast.LENGTH_SHORT).show()

    fun stop() {
        playback?.cancel()
        playback = null
    }

    override fun close() {
        closed = true
        stop()
    }
}
