// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.ui.screens.home

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.*
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.droidance.R
import com.droidance.voice.LiveService
import com.droidance.voice.VoiceSettings
import kotlinx.coroutines.*

@Composable
internal fun LiveEntry(enabled: Boolean, close: () -> Unit) {
    val context = LocalContext.current
    var confirm by remember { mutableStateOf(false) }
    var config by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf<VoiceSettings?>(null) }
    var combo by remember { mutableStateOf(false) }
    val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val selected = settings
        if (!granted) Toast.makeText(context, R.string.voice_permission_missing, Toast.LENGTH_LONG).show()
        else if (selected != null && enabled) {
            runCatching {
                context.startForegroundService(Intent(context, LiveService::class.java)
                    .putExtra("combo", combo)
                    .putExtra("route", selected.route(combo)))
            }.onFailure { Toast.makeText(context, R.string.live_failed, Toast.LENGTH_LONG).show() }
        }
        close()
    }
    LaunchedEffect(Unit) {
        val saved = withContext(Dispatchers.IO) { VoiceSettings.load(context) }
        settings = saved
        combo = saved.live == null
        if (saved.live == null && saved.combo == null) config = true else confirm = true
    }
    if (config) com.droidance.ui.screens.VoiceSettingsDialog(initialTab = 2, close = close)
    val saved = settings ?: return
    if (!confirm) return
    val screen = stringResource(R.string.voice_main)
    fun dismiss() { close() }
    AlertDialog(onDismissRequest = ::dismiss,
        title = { Text(stringResource(R.string.live_start, screen)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (saved.live != null && saved.combo != null) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(!combo, { combo = false }, { Text(stringResource(R.string.live_native)) })
                    FilterChip(combo, { combo = true }, { Text(stringResource(R.string.combo_title)) })
                }
                if (combo) {
                    val pair = checkNotNull(saved.combo)
                    Text(stringResource(if (pair.offlineChinese) R.string.combo_local_disclosure else R.string.combo_disclosure,
                        if (pair.offlineChinese) stringResource(R.string.asr_local_zh) else Uri.parse(pair.asr.url).host.orEmpty(),
                        pair.chat.model, Uri.parse(pair.chat.url).host.orEmpty(),
                        saved.output?.let { Uri.parse(it.url).host } ?: stringResource(R.string.speech_models_system)))
                } else {
                    val live = checkNotNull(saved.live)
                    Text(stringResource(R.string.live_disclosure, live.model, Uri.parse(live.url).host.orEmpty()))
                }
                Text(stringResource(R.string.live_metrics_hint), style = MaterialTheme.typography.bodySmall)
            }
        },
        dismissButton = { TextButton(onClick = ::dismiss) { Text(stringResource(R.string.voice_cancel)) } },
        confirmButton = {
            Button(onClick = {
                confirm = false
                microphone.launch(android.Manifest.permission.RECORD_AUDIO)
            }) { Text(stringResource(R.string.voice_allow)) }
        })
}
