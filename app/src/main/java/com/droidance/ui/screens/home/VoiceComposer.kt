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
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Alignment
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.droidance.R
import com.droidance.voice.VoiceInput

@Composable
internal fun MainScreenConfirmation(onDismiss: () -> Unit, onAllow: () -> Unit) {
    val context = LocalContext.current
    val allowed = Settings.canDrawOverlays(context)
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.voice_main_confirm)) },
        text = { Text(stringResource(if (allowed) R.string.voice_main_body else R.string.voice_overlay)) },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.voice_cancel)) } },
        confirmButton = {
            Button(onClick = {
                if (allowed && Settings.canDrawOverlays(context)) onAllow()
                else {
                    onDismiss()
                    runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + context.packageName))) }.onFailure {
                        Toast.makeText(context, R.string.voice_overlay, Toast.LENGTH_LONG).show()
                    }
                }
            }) { Text(stringResource(if (allowed) R.string.voice_allow else R.string.voice_settings)) }
        })
}

@Composable
internal fun VoiceDictation(onDismiss: () -> Unit, onResult: (String) -> Unit) {
    val context = LocalContext.current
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
        if (it) input.start({ text -> partial = text }, { text -> result(text) }, ::fail) { level -> bars = bars.drop(1) + level }
        else fail(R.string.voice_permission_missing)
    }
    LaunchedEffect(Unit) { permission.launch(android.Manifest.permission.RECORD_AUDIO) }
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
    androidx.compose.ui.window.Dialog(onDismissRequest = ::dismiss,
        properties = androidx.compose.ui.window.DialogProperties(
            securePolicy = androidx.compose.ui.window.SecureFlagPolicy.SecureOn)) {
        Surface(color = Color(0xff131416), contentColor = Color.White, shape = RoundedCornerShape(25.dp)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(if (processing) R.string.voice_transcribing else R.string.voice_listen), style = MaterialTheme.typography.labelLarge)
                    androidx.compose.foundation.Canvas(Modifier.size(80.dp, 24.dp)) {
                        bars.forEachIndexed { i, level ->
                            val x = (i + 0.5f) * size.width / bars.size
                            val half = 1.dp.toPx() + size.height * level * .4f
                            drawLine(Color(0xffb1dce2), androidx.compose.ui.geometry.Offset(x, center.y - half),
                                androidx.compose.ui.geometry.Offset(x, center.y + half), 2.dp.toPx(),
                                androidx.compose.ui.graphics.StrokeCap.Round)
                        }
                    }
                }
                if (partial.isNotBlank()) Text(partial, maxLines = 4)
                Text(stringResource(R.string.voice_recognition_notice),
                    style = MaterialTheme.typography.bodySmall, color = Color.LightGray)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = ::dismiss) { Text(stringResource(R.string.voice_cancel), color = Color.White) }
                    Button(enabled = !processing, onClick = { processing = true; input.finish() }, colors = ButtonDefaults.buttonColors(
                        containerColor = Color.White, contentColor = Color.Black)) { Text(stringResource(android.R.string.ok)) }
                }
            }
        }
    }
}
