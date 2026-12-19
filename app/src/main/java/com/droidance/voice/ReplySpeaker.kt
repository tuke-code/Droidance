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
        val settings = runCatching { VoiceSettings.read(context).forSpeech() }
            .getOrElse { return playbackFailed() }
        playback = CoroutineScope(Dispatchers.Main).launch {
            try {
                speakReply(context, settings, text, media = true)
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
