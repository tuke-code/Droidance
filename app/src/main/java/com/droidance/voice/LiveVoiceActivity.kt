// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.voice

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.droidance.R
import com.droidance.ui.screens.home.VoiceDictation

/** Microphone access is limited to this visible, user-launched screen. */
class LiveVoiceActivity : ComponentActivity() {
    private var correction: String? = null

    override fun onDestroy() {
        super.onDestroy()
        MainControlIsland.current?.takeIf { it.id == intent.getStringExtra("id") }?.let { island ->
            island.dismissVoice = null
            island.voiceVisible(false)
            correction?.let(island::steer)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val island = MainControlIsland.current
        if (island == null || island.id != intent.getStringExtra("id") || savedInstanceState != null) {
            finish(); return
        }
        island.dismissVoice = ::finish
        island.voiceVisible(true)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                var words by remember { mutableStateOf("") }
                if (words.isBlank()) VoiceDictation(onDismiss = { finish() }) { words = it }
                else Box(Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 150.dp),
                    contentAlignment = Alignment.BottomCenter) {
                    Column(Modifier.fillMaxWidth().background(Color(0xff131416), RoundedCornerShape(26.dp)).padding(18.dp)) {
                        Text(stringResource(R.string.voice_paused), color = Color.LightGray, style = MaterialTheme.typography.labelMedium)
                        Text(words, color = Color.White, modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(vertical = 12.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            TextButton(onClick = { finish() }) { Text(stringResource(R.string.voice_cancel)) }
                            Button(onClick = { correction = words; finish() }) { Text(stringResource(R.string.voice_apply)) }
                        }
                    }
                }
            }
        }
    }
}
