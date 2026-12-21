// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.ui.screens.home

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.droidance.R
import com.droidance.voice.LiveService
import com.droidance.voice.LiveMode
import com.droidance.ui.viewmodel.ComposerModelOption
import com.droidance.voice.VoiceSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun LiveEntry(
    enabled: Boolean,
    conversationId: String,
    model: ComposerModelOption?,
    modelAvailable: Boolean,
    onConfigureAgent: () -> Unit,
    onOpenSettings: () -> Unit,
    close: () -> Unit
) {
    val context = LocalContext.current
    var pending by remember { mutableStateOf<String?>(null) }

    fun startLive(route: String) {
        if (!enabled) return
        runCatching {
            context.startForegroundService(
                Intent(context, LiveService::class.java)
                    .putExtra("route", route)
                    .putExtra("thread", conversationId)
                    .putExtra("provider", model?.providerId)
                    .putExtra("model", model?.modelId)
            )
        }.onFailure { Toast.makeText(context, R.string.live_failed, Toast.LENGTH_LONG).show() }
    }

    val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val selected = pending
        if (!granted) Toast.makeText(context, R.string.voice_permission_missing, Toast.LENGTH_LONG).show()
        else if (selected != null) startLive(selected)
        close()
    }

    LaunchedEffect(Unit) {
        val saved = withContext(Dispatchers.IO) { VoiceSettings.load(context).takeIf { it.ready(context) } }
        if (!enabled) {
            close()
            return@LaunchedEffect
        }
        if (saved == null) {
            close()
            onOpenSettings()
            return@LaunchedEffect
        }
        if (saved.liveMode == LiveMode.COMBO && !modelAvailable) {
            close()
            onConfigureAgent()
            return@LaunchedEffect
        }
        val route = saved.route
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) {
            startLive(route)
            close()
        } else {
            pending = route
            microphone.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
}
