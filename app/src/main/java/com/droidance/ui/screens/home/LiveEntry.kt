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
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import com.droidance.R
import com.droidance.ui.components.DroidanceDialog
import com.droidance.ui.viewmodel.ComposerModelOption
import com.droidance.voice.LiveMode
import com.droidance.voice.LiveService
import com.droidance.voice.VoiceSettings
import com.droidance.voice.voiceProviders
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun LiveEntry(
    enabled: Boolean,
    conversationId: String,
    model: ComposerModelOption?,
    onUseDefault: () -> Unit,
    onConfigureAgent: () -> Unit,
    onOpenSettings: () -> Unit,
    close: () -> Unit
) {
    val context = LocalContext.current
    var pending by remember { mutableStateOf<LiveStart?>(null) }
    var unavailable by remember { mutableStateOf<LiveStart?>(null) }
    var missing by remember { mutableStateOf(false) }

    fun startLive(start: LiveStart) {
        if (!enabled) return
        runCatching {
            context.startForegroundService(
                Intent(context, LiveService::class.java)
                    .putExtra("route", start.route)
                    .putExtra("thread", conversationId)
                    .putExtra("provider", start.model?.providerId)
                    .putExtra("model", start.model?.modelId)
            )
        }.onFailure { Toast.makeText(context, R.string.live_failed, Toast.LENGTH_LONG).show() }
    }

    val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val selected = pending
        if (!granted) Toast.makeText(context, R.string.voice_permission_missing, Toast.LENGTH_LONG).show()
        else if (selected != null) startLive(selected)
        close()
    }

    fun requestMicrophone(start: LiveStart) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startLive(start)
            close()
        } else {
            pending = start
            microphone.launch(Manifest.permission.RECORD_AUDIO)
        }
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
        if (saved.mode == LiveMode.SKYDIVE) {
            // Skydive streams display 0 through the Droidance Shell sidecar — no MediaProjection prompt needed.
            requestMicrophone(LiveStart(saved.route, model = null))
            return@LaunchedEffect
        }
        // Resolve against the same provider store used by LiveService, independent of picker refreshes.
        val providers = voiceProviders(context)
        val configs = providers.getEnabledConfigs()
        val default = configs.firstOrNull { it.defaultModel.isNotBlank() || it.models.any(String::isNotBlank) }
        when {
            default == null -> missing = true
            model != null && configs.none { it.id == model.providerId &&
                (model.modelId == it.defaultModel || model.modelId in it.models) } -> {
                val fallback = ComposerModelOption(default.id, default.name, providers.getCurrentModel(default))
                unavailable = LiveStart(saved.route, fallback)
            }
            model == null && configs.first() != default -> {
                val selected = ComposerModelOption(default.id, default.name, providers.getCurrentModel(default))
                requestMicrophone(LiveStart(saved.route, selected))
            }
            else -> requestMicrophone(LiveStart(saved.route, model))
        }
    }

    val fallback = unavailable
    if (missing || fallback != null) {
        val replacement = fallback?.model
        DroidanceDialog(
            onDismissRequest = close,
            title = stringResource(R.string.speech_models_title),
            text = if (replacement == null) stringResource(R.string.live_model_required)
                else stringResource(R.string.live_model_switch, replacement.providerName, replacement.modelId),
            confirmLabel = stringResource(if (missing) R.string.provider_title else R.string.live_use_default),
            onConfirm = {
                if (fallback == null) {
                    close()
                    onConfigureAgent()
                } else {
                    unavailable = null
                    onUseDefault()
                    requestMicrophone(fallback)
                }
            },
            dismissLabel = stringResource(R.string.common_cancel),
            onDismiss = close
        )
    }
}

private data class LiveStart(val route: String, val model: ComposerModelOption?)
