// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.ui.screens.home

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.droidance.R
import com.droidance.voice.LiveService
import com.droidance.voice.VoiceSettings
import kotlinx.coroutines.*

@Composable
internal fun LiveEntry(main: Boolean, enabled: Boolean, close: () -> Unit) {
    val context = LocalContext.current
    var confirm by remember { mutableStateOf(false) }
    var config by remember { mutableStateOf(false) }
    var endpoint by remember { mutableStateOf<com.droidance.voice.LiveEndpoint?>(null) }
    val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val live = endpoint
        if (!granted) Toast.makeText(context, R.string.voice_permission_missing, Toast.LENGTH_LONG).show()
        else if (live != null && enabled) {
            runCatching {
                context.startForegroundService(Intent(context, LiveService::class.java)
                    .putExtra("main", main).putExtra("url", live.url).putExtra("model", live.model))
            }.onFailure { Toast.makeText(context, R.string.live_failed, Toast.LENGTH_LONG).show() }
        }
        close()
    }
    LaunchedEffect(Unit) {
        endpoint = withContext(Dispatchers.IO) { VoiceSettings.load(context).live }
        if (endpoint == null) config = true else confirm = true
    }
    if (config) com.droidance.ui.screens.VoiceSettingsDialog(initialTab = 2, close = close)
    val live = endpoint ?: return
    if (!confirm) return
    val allowed = Settings.canDrawOverlays(context)
    val screen = stringResource(if (main) R.string.voice_main else R.string.voice_virtual)
    fun dismiss() { close() }
    AlertDialog(onDismissRequest = ::dismiss,
        title = { Text(stringResource(R.string.live_start, screen)) },
        text = { Text(if (allowed) stringResource(R.string.live_disclosure, live.model, Uri.parse(live.url).host.orEmpty())
            else stringResource(R.string.voice_overlay)) },
        dismissButton = { TextButton(onClick = ::dismiss) { Text(stringResource(R.string.voice_cancel)) } },
        confirmButton = {
            Button(onClick = {
                confirm = false
                if (allowed && Settings.canDrawOverlays(context)) microphone.launch(android.Manifest.permission.RECORD_AUDIO)
                else {
                    dismiss()
                    runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + context.packageName))) }
                        .onFailure { Toast.makeText(context, R.string.voice_overlay, Toast.LENGTH_LONG).show() }
                }
            }) { Text(stringResource(if (allowed) R.string.voice_allow else R.string.voice_settings)) }
        })
}
