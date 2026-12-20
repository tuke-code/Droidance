// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice

import kotlinx.coroutines.flow.MutableStateFlow

internal class LiveControls {
    val microphone = MutableStateFlow(true)
    val speaker = MutableStateFlow(true)
}
