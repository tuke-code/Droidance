// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice.skydive

import android.app.Activity
import android.os.Build
import android.os.Bundle

/**
 * Trampoline activity for the fixed `droidance-skydive://complete` redirect after browser OAuth.
 * It reads no query parameters or tokens and exits immediately to reveal SettingsLiveScreen.
 */
class SkydiveAuthReturnActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
