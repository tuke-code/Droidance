// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal typealias LocalCapture = suspend ((ByteArray) -> Boolean) -> Unit

internal suspend fun recognizeLocally(
    context: Context,
    settings: VoiceSettings,
    capture: LocalCapture,
    ready: suspend () -> Unit,
    onSpeech: () -> Unit,
    onQuiet: () -> Unit,
    partial: ((String) -> Unit)?,
    onEmpty: () -> Unit,
    onDropped: () -> Unit = onEmpty,
    stop: () -> Boolean = { false },
    finalText: (String) -> Unit
) {
    check(settings.localModel?.installed(context) == true)
    val silence = if (partial != null) 0.32f else 1f
    LocalDetector(context, silence).use { detector ->
        recognizeOffline(context, settings, { rate, speech, emit ->
            fun accept(frame: ByteArray) {
                detector.accept(frame)?.let(speech)
                emit(frame)
            }
            capture { frame ->
                accept(frame)
                !stop()
            }
            currentCoroutineContext().ensureActive()
            // A manual stop drains the detector and the trailing audio without recording more.
            val padding = ByteArray(rate / 50 * 2)
            repeat(80) { accept(padding) }
        }, ready, onSpeech, finalText, partial, onQuiet, onEmpty, onDropped)
    }
}
