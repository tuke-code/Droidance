// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.droidance.R
import com.droidance.ui.icons.DroidanceIcons
import com.droidance.voice.AsrProvider
import com.droidance.voice.ComboSettings
import com.droidance.voice.LiveEndpoint
import com.droidance.voice.SpeechEndpoint
import com.droidance.voice.TtsProvider
import com.droidance.voice.VoiceSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val GEMINI_URL = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
private val presets = listOf(
    LiveEndpoint("qwen", "wss://{WorkspaceId}.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime", "", "qwen3.8-omni-flash-realtime", "Tina"),
    LiveEndpoint("openai", "wss://api.openai.com/v1/realtime", "", "gpt-realtime-2.1", "marin"),
    LiveEndpoint("gemini", GEMINI_URL, "", "gemini-4-live", "Kore"),
    LiveEndpoint("gemini", GEMINI_URL, "", "gemini-3.8-live", "Kore"),
    LiveEndpoint("doubao", "wss://openspeech.bytedance.com/api/v3/realtime", "", "1.3.0.0", "zh_female_vv_jupiter_bigtts")
)

@Composable
internal fun VoiceSettingsDialog(initialTab: Int = 0, close: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var settings by remember { mutableStateOf(VoiceSettings()) }
    var tab by remember { mutableIntStateOf(initialTab) }
    var busy by remember { mutableStateOf(true) }
    var error by remember { mutableIntStateOf(0) }
    LaunchedEffect(context) {
        withContext(Dispatchers.IO) { runCatching { VoiceSettings.read(context) } }
            .onSuccess { settings = it }
            .onFailure { error = R.string.speech_models_read_error }
        busy = false
    }
    AlertDialog(
        onDismissRequest = { if (!busy) close() },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(stringResource(R.string.speech_models_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TabRow(selectedTabIndex = tab) {
                    listOf(R.string.speech_models_transcribe, R.string.speech_models_speak, R.string.speech_models_live, R.string.combo_title)
                        .forEachIndexed { i, label ->
                            Tab(selected = i == tab, onClick = { tab = i }, modifier = Modifier.height(46.dp)) {
                                Text(stringResource(label), style = MaterialTheme.typography.labelMedium, maxLines = 1)
                            }
                        }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                else key(tab) {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        when (tab) {
                            0 -> SpeechEditor(settings, false) { settings = it }
                            1 -> SpeechEditor(settings, true) { settings = it }
                            3 -> ComboEditor(settings.combo) { settings = settings.copy(combo = it) }
                            else -> LiveEditor(settings.live) { settings = settings.copy(live = it) }
                        }
                        if (error != 0) Text(stringResource(error), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = close, enabled = !busy) { Text(stringResource(R.string.common_cancel)) } },
        confirmButton = {
            TextButton(enabled = !busy, onClick = {
                if (!settings.valid()) {
                    tab = when {
                        !VoiceSettings(input = settings.input).valid() -> 0
                        !VoiceSettings(output = settings.output).valid() -> 1
                        settings.combo?.valid() == false -> 3
                        else -> 2
                    }
                    error = R.string.speech_models_invalid
                } else {
                    busy = true
                    scope.launch {
                        val result = withContext(Dispatchers.IO) { runCatching { VoiceSettings.save(context, settings) } }
                        busy = false
                        if (result.isSuccess) close() else error = R.string.speech_models_error
                    }
                }
            }) { Text(stringResource(R.string.common_save)) }
        }
    )
}

@Composable
private fun SpeechEditor(settings: VoiceSettings, read: Boolean, update: (VoiceSettings) -> Unit) {
    val system = stringResource(R.string.speech_models_system)
    val custom = stringResource(R.string.speech_models_custom)
    val value = if (read) settings.output else settings.input
    if (read) {
        val labels = listOf(system) + TtsProvider.entries.map {
            when (it) {
                TtsProvider.COMPATIBLE -> custom
                TtsProvider.QWEN -> stringResource(R.string.tts_qwen)
                TtsProvider.DOUBAO -> stringResource(R.string.tts_doubao)
            }
        }
        ProviderMenu(labels[(value?.tts?.ordinal ?: -1) + 1], labels) {
            update(settings.selectOutput(TtsProvider.entries.getOrNull(it - 1)))
        }
    } else {
        val local = stringResource(R.string.asr_local_zh)
        ProviderMenu(if (settings.offlineDictation) local else if (value == null) system else custom,
            listOf(system, custom, local)) {
            val input = if (it != 1) null else value ?: SpeechEndpoint(
                "https://api.openai.com/v1/audio/transcriptions", "", "gpt-4o-mini-transcribe")
            update(settings.copy(input = input, offlineDictation = it == 2))
        }
        if (settings.offlineDictation) Hint(R.string.asr_local_hint)
    }
    if (value == null) return
    fun change(next: SpeechEndpoint) {
        update(if (read) settings.copy(output = next) else settings.copy(input = next))
    }
    key(value.tts) {
        Hint(if (read) R.string.speech_models_output_hint else R.string.speech_models_input_hint)
        when (value.tts) {
            TtsProvider.QWEN -> Hint(R.string.tts_qwen_hint)
            TtsProvider.DOUBAO -> Hint(R.string.tts_doubao_hint)
            TtsProvider.COMPATIBLE -> if (read) Hint(R.string.tts_compatible_hint)
        }
        Field(value.url, stringResource(R.string.speech_models_url, value.tts.scheme.uppercase())) {
            change(value.copy(url = it, key = ""))
        }
        val modelLabel = if (value.tts == TtsProvider.DOUBAO) R.string.asr_resource else R.string.speech_models_id
        Field(value.model, stringResource(modelLabel)) { change(value.copy(model = it)) }
        if (read) Field(value.voice, stringResource(R.string.speech_models_voice)) { change(value.copy(voice = it)) }
        Field(value.key, stringResource(R.string.speech_models_key), secret = true) { change(value.copy(key = it)) }
    }
}

@Composable
private fun LiveEditor(value: LiveEndpoint?, change: (LiveEndpoint?) -> Unit) {
    val none = stringResource(R.string.speech_models_none)
    val choices = listOf(none) + androidx.compose.ui.res.stringArrayResource(R.array.speech_models_providers)
    val index = presets.indexOfFirst { value != null && it.provider == value.provider && it.model == value.model }.takeIf { it >= 0 }
        ?: presets.indexOfFirst { it.provider == value?.provider }
    ProviderMenu(choices[index + 1], choices) { if (it != index + 1) change(presets.getOrNull(it - 1)) }
    if (value == null) return
    Hint(if (value.provider == "qwen") R.string.speech_models_workspace else R.string.speech_models_live_hint)
    Field(value.url, stringResource(R.string.speech_models_url, "WSS")) {
        change(value.copy(url = it, key = ""))
    }
    Field(value.model, stringResource(R.string.speech_models_id)) { change(value.copy(model = it)) }
    Field(value.voice, stringResource(R.string.speech_models_voice)) { change(value.copy(voice = it)) }
    Field(value.key, stringResource(R.string.speech_models_key), secret = true) { change(value.copy(key = it)) }
}

@Composable
private fun Hint(label: Int) {
    Text(stringResource(label), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun ProviderMenu(current: String, options: List<String>, select: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
            Text(current, Modifier.weight(1f))
            Icon(DroidanceIcons.ChevronDown, null)
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            options.forEachIndexed { i, option ->
                DropdownMenuItem(text = { Text(option) }, onClick = { expanded = false; select(i) })
            }
        }
    }
}

@Composable
private fun Field(text: String, label: String, secret: Boolean = false, change: (String) -> Unit) {
    OutlinedTextField(
        value = text,
        onValueChange = { change(it.trim()) },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else KeyboardType.Ascii),
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None
    )
}

@Composable
private fun ComboEditor(value: ComboSettings?, change: (ComboSettings?) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(stringResource(R.string.combo_title_full), Modifier.weight(1f))
        Switch(value != null, { change(if (it) ComboSettings() else null) })
    }
    if (value == null) return
    Hint(R.string.combo_help)
    @Composable fun endpoint(scheme: String, item: SpeechEndpoint, modelLabel: Int, update: (SpeechEndpoint) -> Unit) {
        Field(item.url, stringResource(R.string.speech_models_url, scheme)) { update(item.copy(url = it, key = "")) }
        Field(item.model, stringResource(modelLabel)) { update(item.copy(model = it)) }
        Field(item.key, stringResource(R.string.speech_models_key), secret = true) { update(item.copy(key = it)) }
    }
    Text(stringResource(R.string.combo_chat), style = MaterialTheme.typography.titleSmall)
    endpoint("HTTPS", value.chat, R.string.speech_models_id) { change(value.copy(chat = it)) }
    Text(stringResource(R.string.combo_asr), style = MaterialTheme.typography.titleSmall)
    val labels = AsrProvider.entries.map {
        stringResource(when (it) {
            AsrProvider.SONIOX -> R.string.asr_soniox
            AsrProvider.QWEN -> R.string.asr_qwen
            AsrProvider.DOUBAO -> R.string.asr_doubao
        })
    }
    val local = stringResource(R.string.asr_local_zh)
    ProviderMenu(if (value.offlineChinese) local else labels[value.provider.ordinal], labels + local) {
        change(if (it == labels.size) value.copy(offlineChinese = true)
            else value.select(AsrProvider.entries[it]).copy(offlineChinese = false))
    }
    if (value.offlineChinese) {
        Hint(R.string.asr_local_hint)
        return
    }
    key(value.provider) {
        when (value.provider) {
            AsrProvider.QWEN -> Hint(R.string.speech_models_workspace)
            AsrProvider.DOUBAO -> Hint(R.string.asr_resource_hint)
            AsrProvider.SONIOX -> Unit
        }
        val modelLabel = if (value.provider == AsrProvider.DOUBAO) R.string.asr_resource else R.string.speech_models_id
        endpoint("WSS", value.asr, modelLabel) { change(value.copy(asr = it)) }
    }
}
