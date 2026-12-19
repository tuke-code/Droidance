// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.ui.screens

import android.app.Activity
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.droidance.R
import com.droidance.ui.components.DroidanceDropdownMenu
import com.droidance.ui.icons.DroidanceIcons
import com.droidance.ui.theme.AppShapes
import com.droidance.voice.AsrProvider
import com.droidance.voice.ComboSettings
import com.droidance.voice.LiveEndpoint
import com.droidance.voice.LiveMode
import com.droidance.voice.SpeechEndpoint
import com.droidance.voice.TtsProvider
import com.droidance.voice.VoiceSettings
import com.droidance.voice.validOutput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val GEMINI_URL = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
private val livePresets = listOf(
    LiveEndpoint("qwen", "wss://{WorkspaceId}.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime", "", "qwen3.8-omni-flash-realtime", "Tina"),
    LiveEndpoint("openai", "wss://api.openai.com/v1/realtime", "", "gpt-realtime-2.1", "marin"),
    LiveEndpoint("gemini", GEMINI_URL, "", "gemini-4-live", "Kore"),
    LiveEndpoint("gemini", GEMINI_URL, "", "gemini-3.8-live", "Kore"),
    LiveEndpoint("doubao", "wss://openspeech.bytedance.com/api/v3/realtime", "", "1.3.0.0", "zh_female_vv_jupiter_bigtts")
)

private val dictationPreset = SpeechEndpoint(
    "https://api.openai.com/v1/audio/transcriptions", "", "gpt-4o-mini-transcribe"
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsVoiceModelScreen(onBack: () -> Unit) {
    val uiContext = LocalContext.current
    val appContext = uiContext.applicationContext
    val scope = rememberCoroutineScope()
    var saved by remember { mutableStateOf<VoiceSettings?>(null) }
    var draft by remember { mutableStateOf(VoiceSettings()) }
    var mode by remember { mutableStateOf(LiveMode.REALTIME) }
    var busy by remember { mutableStateOf(true) }
    var error by remember { mutableIntStateOf(0) }
    fun update(value: VoiceSettings) {
        error = 0
        draft = value
    }

    val window = remember(uiContext) {
        generateSequence(uiContext) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<Activity>().firstOrNull()?.window
    }
    DisposableEffect(window) {
        val flag = WindowManager.LayoutParams.FLAG_SECURE
        val added = window != null && (window.attributes.flags and flag) == 0
        if (added) window?.addFlags(flag)
        onDispose { if (added) window?.clearFlags(flag) }
    }

    LaunchedEffect(appContext) {
        withContext(Dispatchers.IO) { runCatching { VoiceSettings.read(appContext) } }
            .onSuccess {
                saved = it
                draft = it
                mode = it.liveMode ?: if (it.combo != null && it.live == null) LiveMode.COMBO else LiveMode.REALTIME
            }
            .onFailure { error = R.string.speech_models_read_error }
        busy = false
    }

    fun save() {
        val original = saved ?: return
        // Keep the other mode intact if its editor was left half filled.
        val next = when (mode) {
            LiveMode.REALTIME -> draft.copy(
                liveMode = mode.takeIf { draft.live != null },
                combo = if (draft.combo?.valid() == false) original.combo else draft.combo,
                output = if (!draft.readReplies && draft.output?.validOutput() == false) original.output else draft.output
            )
            LiveMode.COMBO -> draft.copy(
                liveMode = mode.takeIf { draft.combo != null },
                live = if (VoiceSettings(live = draft.live).valid()) draft.live else original.live
            )
        }
        if (!next.valid()) {
            error = R.string.speech_models_invalid
            return
        }
        error = 0
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { VoiceSettings.save(appContext, next) } }
            busy = false
            if (result.isSuccess) onBack() else error = R.string.speech_models_error
        }
    }

    val scroll = rememberScrollState()
    LaunchedEffect(error) {
        if (error != 0) scroll.scrollTo(0)
    }
    val editorReady = !busy && saved != null
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(R.string.speech_models_title),
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                },
                navigationIcon = {
                    IconButton(onClick = { if (!busy) onBack() }) {
                        Icon(
                            DroidanceIcons.ArrowBack,
                            stringResource(R.string.common_back),
                            tint = MaterialTheme.colorScheme.onBackground
                        )
                    }
                },
                actions = {
                    TextButton(enabled = editorReady, onClick = { save() }) {
                        Text(stringResource(R.string.common_save))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    titleContentColor = MaterialTheme.colorScheme.onBackground,
                    navigationIconContentColor = MaterialTheme.colorScheme.onBackground
                )
            )
        },
        containerColor = MaterialTheme.colorScheme.background
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding()
                .verticalScroll(scroll)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (error != 0) Text(stringResource(error), color = MaterialTheme.colorScheme.error)
            if (editorReady) {
                TabRow(selectedTabIndex = mode.ordinal) {
                    LiveMode.entries.forEach { option ->
                        Tab(selected = option == mode, onClick = { mode = option; error = 0 },
                            text = { Text(stringResource(if (option == LiveMode.COMBO)
                                R.string.combo_title else R.string.live_native)) })
                    }
                }
                Disclosure(mode, draft)
                when (mode) {
                    LiveMode.REALTIME -> RealtimeEditor(draft.live) { update(draft.copy(live = it)) }
                    LiveMode.COMBO -> ComboEditor(draft.combo) { update(draft.copy(combo = it)) }
                }
                if (mode == LiveMode.COMBO || draft.readReplies) {
                    OutputEditor(draft, ::update)
                }
                VoiceCard {
                    Text(stringResource(R.string.voice_chat), style = MaterialTheme.typography.titleSmall)
                    DictationEditor(draft, ::update)
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text(stringResource(R.string.voice_read_replies), Modifier.weight(1f))
                        Switch(draft.readReplies, { update(draft.copy(readReplies = it)) })
                    }
                }
            }
        }
    }
}

@Composable
private fun VoiceCard(content: @Composable ColumnScope.() -> Unit) {
    SettingsCardGroup(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

@Composable
private fun Disclosure(mode: LiveMode, settings: VoiceSettings) {
    fun host(url: String) = android.net.Uri.parse(url).host.orEmpty()
    val text = when (mode) {
        LiveMode.REALTIME -> settings.live?.let { stringResource(R.string.live_disclosure, it.model, host(it.url)) }
        LiveMode.COMBO -> settings.combo?.let {
            stringResource(if (it.offlineChinese) R.string.combo_local_disclosure else R.string.combo_disclosure,
                if (it.offlineChinese) stringResource(R.string.asr_local_zh) else host(it.asr.url),
                it.chat.model, host(it.chat.url), settings.output?.let { out -> host(out.url) }
                    ?: stringResource(R.string.speech_models_none))
        }
    }
    if (text != null) Text(text, style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun RealtimeEditor(live: LiveEndpoint?, change: (LiveEndpoint?) -> Unit) = VoiceCard {
    val labels = listOf(stringResource(R.string.speech_models_none)) +
        stringArrayResource(R.array.speech_models_providers)
    val index = livePresets.indexOfFirst { it.provider == live?.provider && it.model == live.model }
        .takeIf { it >= 0 } ?: livePresets.indexOfFirst { it.provider == live?.provider }
    VoiceProviderMenu(labels[index + 1], labels) {
        if (it != index + 1) change(livePresets.getOrNull(it - 1))
    }
    if (live != null) key(index) {
        EndpointFields(SpeechEndpoint(live.url, live.key, live.model, live.voice), "WSS", hasVoice = true) {
            change(live.copy(url = it.url, key = it.key, model = it.model, voice = it.voice))
        }
    }
}

@Composable
private fun ComboEditor(value: ComboSettings?, change: (ComboSettings?) -> Unit) {
    val pair = value ?: ComboSettings()
    VoiceCard {
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text(stringResource(R.string.combo_chat), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            if (value != null) TextButton(onClick = { change(null) }) {
                Text(stringResource(R.string.voice_clear_combo))
            }
        }
        EndpointFields(pair.chat, "HTTPS") { change(pair.copy(chat = it)) }
    }
    VoiceCard {
        Text(stringResource(R.string.combo_asr), style = MaterialTheme.typography.titleSmall)
        val labels = AsrProvider.entries.map { provider ->
            stringResource(when (provider) {
                AsrProvider.SONIOX -> R.string.asr_soniox
                AsrProvider.QWEN -> R.string.asr_qwen
                AsrProvider.DOUBAO -> R.string.asr_doubao
            })
        } + stringResource(R.string.asr_local_zh)
        VoiceProviderMenu(if (pair.offlineChinese) labels.last() else labels[pair.provider.ordinal], labels) {
            change(if (it == labels.lastIndex) pair.copy(offlineChinese = true)
                else pair.select(AsrProvider.entries[it]).copy(offlineChinese = false))
        }
        if (pair.offlineChinese) Text(stringResource(R.string.asr_local_hint), style = MaterialTheme.typography.bodySmall)
        else key(pair.provider) {
            EndpointFields(pair.asr, "WSS") { change(pair.copy(asr = it)) }
        }
    }
}

@Composable
private fun OutputEditor(value: VoiceSettings, change: (VoiceSettings) -> Unit) = VoiceCard {
    Text(stringResource(R.string.speech_models_speak), style = MaterialTheme.typography.titleSmall)
    val labels = listOf(stringResource(R.string.speech_models_none)) + TtsProvider.entries.map { provider ->
        stringResource(when (provider) {
            TtsProvider.COMPATIBLE -> R.string.speech_models_custom
            TtsProvider.QWEN -> R.string.tts_qwen
            TtsProvider.DOUBAO -> R.string.tts_doubao
        })
    }
    VoiceProviderMenu(labels[(value.output?.tts?.ordinal ?: -1) + 1], labels) {
        change(value.selectOutput(TtsProvider.entries.getOrNull(it - 1)))
    }
    value.output?.let { out ->
        key(out.tts) {
            EndpointFields(out, out.tts.scheme.uppercase(), hasVoice = true) { change(value.copy(output = it)) }
        }
    }
}

@Composable
private fun DictationEditor(value: VoiceSettings, change: (VoiceSettings) -> Unit) {
    val labels = listOf(R.string.speech_models_none, R.string.speech_models_custom, R.string.asr_local_zh)
        .map { stringResource(it) }
    val index = when {
        value.offlineDictation -> 2
        value.input != null -> 1
        else -> 0
    }
    Text(stringResource(R.string.speech_models_transcribe), style = MaterialTheme.typography.labelLarge)
    VoiceProviderMenu(labels[index], labels) {
        change(value.copy(input = if (it == 1) value.input ?: dictationPreset else null, offlineDictation = it == 2))
    }
    if (value.offlineDictation) Text(stringResource(R.string.asr_local_hint), style = MaterialTheme.typography.bodySmall)
    value.input?.let { input ->
        EndpointFields(input, "HTTPS") { change(value.copy(input = it)) }
    }
}

@Composable
private fun EndpointFields(value: SpeechEndpoint, scheme: String, hasVoice: Boolean = false, change: (SpeechEndpoint) -> Unit) {
    var visible by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    val workspace = "{WorkspaceId}" in value.url
    if (workspace) Text(stringResource(R.string.speech_models_workspace), style = MaterialTheme.typography.bodySmall)
    if (workspace || expanded) {
        VoiceField(value.url, stringResource(R.string.speech_models_url, scheme)) {
            if (it != value.url) {
                expanded = true
                change(value.copy(url = it, key = ""))
            }
        }
        VoiceField(value.model, stringResource(R.string.speech_models_id)) { change(value.copy(model = it)) }
        if (hasVoice) {
            VoiceField(value.voice, stringResource(R.string.speech_models_voice)) { change(value.copy(voice = it)) }
        }
    }
    OutlinedTextField(
        value = value.key,
        onValueChange = { change(value.copy(key = it.trim())) },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.speech_models_key)) },
        singleLine = true,
        shape = AppShapes.Control,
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
    TextButton(onClick = { expanded = !expanded }) {
        Text(stringResource(R.string.voice_endpoint_details, value.model, android.net.Uri.parse(value.url).host.orEmpty()))
    }
}

@Composable
private fun VoiceProviderMenu(current: String, options: List<String>, onSelect: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(
            onClick = { expanded = true },
            modifier = Modifier.fillMaxWidth(),
            shape = AppShapes.Control
        ) {
            Text(current, Modifier.weight(1f))
            Icon(DroidanceIcons.ChevronDown, null, Modifier.size(18.dp))
        }
        DroidanceDropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            options.forEachIndexed { i, option ->
                DropdownMenuItem(
                    text = { Text(option) },
                    onClick = { expanded = false; onSelect(i) }
                )
            }
        }
    }
}

@Composable
private fun VoiceField(value: String, label: String, onValueChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { onValueChange(it.trim()) },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        singleLine = true,
        shape = AppShapes.Control,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii)
    )
}
