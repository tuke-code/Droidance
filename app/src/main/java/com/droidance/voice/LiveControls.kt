// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import kotlinx.coroutines.flow.*

internal class LiveControls {
    val microphone = MutableStateFlow(true)
    val speaker = MutableStateFlow(true)
    val paused = MutableStateFlow(false)
    val listening = microphone.combine(paused) { mic, hold -> mic && !hold }.distinctUntilChanged()
    val audible = speaker.combine(paused) { read, hold -> read && !hold }.distinctUntilChanged()
}
