// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.ui.screens.home

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.*
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Alignment
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.droidance.R
import com.droidance.voice.LocalModel
import com.droidance.voice.VoiceInput
import com.droidance.voice.VoiceSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun VoiceDictation(onDismiss: () -> Unit, onOpenSettings: (() -> Unit)? = null, onResult: (String) -> Unit) {
    val context = LocalContext.current
    val window = generateSequence(context) { (it as? android.content.ContextWrapper)?.baseContext }
        .filterIsInstance<android.app.Activity>().firstOrNull()?.window
    DisposableEffect(window) {
        val secure = android.view.WindowManager.LayoutParams.FLAG_SECURE
        val added = window != null && (window.attributes.flags and secure) == 0
        if (added) window?.addFlags(secure)
        onDispose { if (added) window?.clearFlags(secure) }
    }
    var granted by remember {
        mutableStateOf(
            context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        )
    }
    val input = remember { VoiceInput(context) }
    var processing by remember { mutableStateOf(false) }
    fun dismiss() {
        input.cancel()
        onDismiss()
    }
    var partial by remember { mutableStateOf("") }
    var bars by remember { mutableStateOf(List(16) { 0f }) }
    val result by rememberUpdatedState(onResult)
    fun fail(message: Int) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        onDismiss()
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
        if (it) input.start({ text -> partial = text }, { text -> result(text) }, ::fail) { level -> bars = bars.drop(1) + level }
        else fail(R.string.voice_permission_missing)
    }
    LaunchedEffect(Unit) {
        val ready = withContext(Dispatchers.IO) {
            val saved = VoiceSettings.load(context)
            saved.inputReady(context) ||
                LocalModel.SENSE_VOICE.installed(context)
        }
        if (ready) {
            permission.launch(android.Manifest.permission.RECORD_AUDIO)
        } else if (onOpenSettings != null) {
            onDismiss()
            onOpenSettings()
        } else fail(R.string.voice_unavailable)
    }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(input, lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) {
                input.cancel()
                onDismiss()
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); input.close() }
    }
    androidx.activity.compose.BackHandler(onBack = ::dismiss)
    val ink = MaterialTheme.colorScheme.onSurface
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = ::dismiss) {
                Icon(com.droidance.ui.icons.DroidanceIcons.Close, stringResource(R.string.voice_cancel),
                    Modifier.size(18.dp))
            }
            Text(stringResource(if (processing) R.string.voice_transcribing else R.string.voice_listen),
                style = MaterialTheme.typography.labelLarge)
            androidx.compose.foundation.Canvas(Modifier.weight(1f).padding(horizontal = 12.dp).height(24.dp)) {
                bars.forEachIndexed { i, level ->
                    val x = (i + 0.5f) * size.width / bars.size
                    val half = 1.dp.toPx() + size.height * level.coerceIn(0f, 1f) * .4f
                    drawLine(ink, androidx.compose.ui.geometry.Offset(x, center.y - half),
                        androidx.compose.ui.geometry.Offset(x, center.y + half), 2.dp.toPx(),
                        androidx.compose.ui.graphics.StrokeCap.Round)
                }
            }
            TextButton(enabled = granted && !processing, onClick = { processing = true; input.finish() }) {
                Text(stringResource(android.R.string.ok))
            }
        }
        if (partial.isNotBlank()) Text(partial, maxLines = 3,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.bodyMedium)
    }
}
