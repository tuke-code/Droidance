// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import android.content.Context

internal suspend fun recognizeLocally(
    context: Context,
    audio: LiveAudio,
    ready: suspend () -> Unit,
    onSpeech: () -> Unit,
    onQuiet: () -> Unit,
    partial: ((String) -> Unit)?,
    onEmpty: () -> Unit,
    finalText: (String) -> Unit
) {
    check(LocalModel.installed(context))
    recognizeSenseVoice(context, audio::recordPcm, ready, onSpeech, finalText, partial, onQuiet, onEmpty)
}
