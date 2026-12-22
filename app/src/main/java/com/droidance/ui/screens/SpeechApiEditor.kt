// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.droidance.R
import com.droidance.ui.components.DroidanceBottomSheet
import com.droidance.ui.components.DroidanceDialog
import com.droidance.ui.components.droidanceFieldColors
import com.droidance.ui.icons.DroidanceIcons
import com.droidance.ui.theme.AppDimensions
import com.droidance.ui.theme.AppShapes
import androidx.compose.ui.text.font.FontWeight
import com.droidance.voice.*

private fun VoiceProvider.label(kind: VoiceKind) = when (this) {
    VoiceProvider.OPENAI -> if (kind == VoiceKind.INPUT) R.string.voice_openai else R.string.voice_openai_pcm
    VoiceProvider.DOUBAO -> R.string.voice_doubao
    VoiceProvider.QWEN -> R.string.voice_qwen
    VoiceProvider.SONIOX -> R.string.voice_soniox
    VoiceProvider.CUSTOM -> if (kind == VoiceKind.INPUT) R.string.voice_custom_asr else R.string.voice_custom_tts
}

@Composable
internal fun VoiceSettings.apiLabel(kind: VoiceKind, id: String): String {
    val profile = profile(kind, id)
    return profile?.name?.takeIf { it.isNotBlank() }
        ?: stringResource(profile?.protocol?.label(kind) ?: R.string.speech_models_none)
}

// These are wire IDs, not interchangeable voice categories. Other deployments can supply their own IDs.
@Composable
private fun voiceExamples(provider: VoiceProvider?) = when (provider) {
    VoiceProvider.DOUBAO -> listOf(
        stringResource(R.string.voice_vivi) to "zh_female_vv_uranus_bigtts",
        stringResource(R.string.voice_xiaohe) to "zh_female_xiaohe_uranus_bigtts",
        stringResource(R.string.voice_yunzhou) to "zh_male_m191_uranus_bigtts",
        stringResource(R.string.voice_xiaotian) to "zh_male_taocheng_uranus_bigtts"
    )
    VoiceProvider.QWEN -> listOf(
        stringResource(R.string.voice_cherry) to "Cherry",
        stringResource(R.string.voice_serena) to "Serena",
        stringResource(R.string.voice_ethan) to "Ethan"
    )
    VoiceProvider.OPENAI, VoiceProvider.CUSTOM -> listOf("alloy", "nova", "onyx").map { it to it }
    else -> emptyList()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ApiVoicePicker(options: SpeechOptions, change: (String) -> Unit) {
    val examples = voiceExamples(options.protocol)
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().clickable { open = true }.heightIn(min = AppDimensions.RowMinHeight),
        verticalAlignment = Alignment.CenterVertically) {
        Text(examples.firstOrNull { it.second == options.voice }?.first ?: options.voice.ifBlank {
            stringResource(R.string.voice_choose)
        }, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Icon(DroidanceIcons.ChevronRight, null, Modifier.size(16.dp))
    }
    if (open) DroidanceBottomSheet(onDismissRequest = { open = false }) {
        var custom by remember { mutableStateOf(options.voice) }
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState())
            .padding(horizontal = AppDimensions.SheetHorizontalPadding).padding(bottom = 20.dp)) {
            Text(stringResource(R.string.voice_timbre), style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(bottom = 8.dp))
            examples.forEach { (name, id) ->
                Row(Modifier.fillMaxWidth().selectable(options.voice == id, role = Role.RadioButton) {
                    change(id)
                    open = false
                }.heightIn(min = AppDimensions.CompactRowMinHeight), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(name)
                        if (id != name) Text(id, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (id == options.voice) Icon(DroidanceIcons.Check, null, Modifier.size(18.dp))
                }
            }
            Field(R.string.voice_custom_id, custom) { custom = it.trim() }
            TextButton(onClick = { change(custom); open = false }, enabled = custom.isNotBlank(),
                modifier = Modifier.align(Alignment.End)) { Text(stringResource(R.string.common_confirm)) }
        }
    }
}

@Composable
internal fun SpeechApiEditor(settings: VoiceSettings, kind: VoiceKind, id: String, save: (VoiceSettings) -> Unit) {
    val initial = remember { settings.profile(kind, id) }
    var value by remember { mutableStateOf(initial ?: kind.template(kind.protocols.first())) }
    var confirm by remember { mutableStateOf(false) }
    var error by remember { mutableIntStateOf(0) }
    val protocol = checkNotNull(value.protocol)
    val name = stringResource(protocol.label(kind))
    val next = settings.edit(kind, id, value.copy(name = value.name.trim()))
    val valid = next.resolve(kind) != null
    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Field(R.string.provider_name, value.name, name, KeyboardType.Text) { value = value.copy(name = it) }
        Choice(stringResource(R.string.provider_protocol), kind.protocols.map { stringResource(it.label(kind)) },
            kind.protocols.indexOf(protocol)) {
            val selected = kind.protocols[it]
            if (selected != protocol) {
                value = kind.template(selected).copy(name = value.name, speed = value.speed)
                error = 0
            }
        }
        Field(if (kind.scheme(protocol) == "wss") R.string.voice_wss else R.string.voice_url, value.url) {
            value = value.changeUrl(it.trim())
        }
        if ("{WorkspaceId}" in value.url)
            Field(R.string.voice_workspace, value.workspace) { value = value.copy(workspace = it.trim()) }
        Field(if (protocol == VoiceProvider.DOUBAO) R.string.voice_resource_id else R.string.voice_model_id,
            value.model) { value = value.copy(model = it.trim()) }
        key(protocol) { KeyField(value.key) { value = value.copy(key = it) } }
        if (value.key.isEmpty() && settings.sharedKey(kind, value) != null)
            Text(stringResource(R.string.voice_reusing_key), style = MaterialTheme.typography.bodySmall)
        Field(R.string.voice_key_id, value.keyId) { value = value.copy(keyId = it.trim()) }
        if (kind == VoiceKind.OUTPUT) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.voice_timbre), Modifier.weight(1f))
                key(value) { PreviewButton(next.takeIf { valid }) }
            }
            ApiVoicePicker(value) { value = value.copy(voice = it) }
            SpeedControl(value.speed ?: 1f) { value = value.copy(speed = it) }
        }
        if (error != 0) Text(stringResource(error), color = MaterialTheme.colorScheme.error)
        Button(onClick = {
            if (valid) save(next) else error = R.string.speech_models_invalid
        }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = AppShapes.Control) {
            Text(stringResource(R.string.common_save))
        }
        if (initial != null) {
            TextButton(onClick = { confirm = true }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error)
            }
            if (confirm) DroidanceDialog(
                onDismissRequest = { confirm = false },
                title = stringResource(R.string.provider_delete_confirm, settings.apiLabel(kind, id)),
                confirmLabel = stringResource(R.string.common_delete),
                destructive = true,
                onConfirm = { save(settings.edit(kind, id, null)) },
                dismissLabel = stringResource(R.string.common_cancel),
                onDismiss = { confirm = false }
            )
        }
    }
}

@Composable
private fun Field(label: Int, value: String, hint: String? = null, keyboard: KeyboardType = KeyboardType.Uri,
                  edit: (String) -> Unit) {
    OutlinedTextField(value, edit, Modifier.fillMaxWidth(), singleLine = true,
        label = { Text(stringResource(label)) }, placeholder = { if (hint != null) Text(hint) },
        shape = AppShapes.Control, colors = droidanceFieldColors(),
        keyboardOptions = KeyboardOptions(keyboardType = keyboard))
}

@Composable
private fun KeyField(value: String, change: (String) -> Unit) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = { change(it.trim()) },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.speech_models_key)) },
        singleLine = true,
        shape = AppShapes.Control,
        colors = droidanceFieldColors(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { visible = !visible }) {
                Icon(if (visible) DroidanceIcons.EyeOff else DroidanceIcons.Eye,
                    contentDescription = stringResource(if (visible) R.string.voice_hide_key else R.string.voice_show_key),
                    modifier = Modifier.size(18.dp))
            }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Choice(title: String, values: List<String>, selected: Int, select: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().clickable { open = true }.heightIn(min = AppDimensions.RowMinHeight),
        verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f))
        Text(values[selected], style = MaterialTheme.typography.bodyMedium)
        Icon(DroidanceIcons.ChevronRight, null, Modifier.size(16.dp))
    }
    if (open) DroidanceBottomSheet(onDismissRequest = { open = false }) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = AppDimensions.SheetHorizontalPadding).padding(bottom = 20.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(bottom = 8.dp))
            values.forEachIndexed { index, name ->
                Row(Modifier.fillMaxWidth().selectable(index == selected,
                    role = Role.RadioButton) { open = false; select(index) }.heightIn(min = AppDimensions.CompactRowMinHeight),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(name, Modifier.weight(1f))
                    if (index == selected) Icon(DroidanceIcons.Check, null, Modifier.size(20.dp))
                }
            }
        }
    }
}
