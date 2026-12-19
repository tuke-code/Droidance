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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.droidance.R
import android.Manifest
import android.speech.SpeechRecognizer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.scale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import com.droidance.ui.components.droidanceFieldColors
import com.droidance.ui.components.droidanceSwitchColors
import com.droidance.voice.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import com.droidance.ui.icons.DroidanceIcons
import com.droidance.ui.theme.AppShapes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsVoiceModelScreen(onBack: () -> Unit) {
    val uiContext = LocalContext.current
    val appContext = uiContext.applicationContext
    val scope = rememberCoroutineScope()
    var saved by remember { mutableStateOf<VoiceSettings?>(null) }
    var draft by remember { mutableStateOf(VoiceSettings()) }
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
            }
            .onFailure { error = R.string.speech_models_read_error }
        busy = false
    }

    var installed by remember { mutableStateOf(LocalModel.installed(appContext)) }
    val system = remember { SpeechRecognizer.isRecognitionAvailable(appContext) }
    fun save() {
        val next = draft
        val clearing = VoiceProvider.entries.any { service ->
            saved?.keyFor(service)?.isNotBlank() == true && next.keyFor(service).isEmpty()
        }
        error = when {
            !next.valid() || (!next.configured && !clearing) -> R.string.speech_models_invalid
            next.liveMode == LiveMode.COMBO && next.inputSource == SpeechSource.LOCAL && !installed -> R.string.voice_need_download
            next.liveMode == LiveMode.COMBO && next.inputSource == SpeechSource.SYSTEM && !system -> R.string.voice_unavailable
            else -> 0
        }
        if (error != 0) return
        error = 0
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { VoiceSettings.save(appContext, if (!next.configured) next.copy(readReplies = false) else next) } }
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
                .padding(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (error != 0) Text(stringResource(error), color = MaterialTheme.colorScheme.error)
            if (editorReady) {
                VoiceEditor(draft, installed, system, { installed = true }, ::update)
            }
        }
    }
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

@Composable
private fun VoiceEditor(
    draft: VoiceSettings, installed: Boolean, system: Boolean,
    onInstalled: () -> Unit, update: (VoiceSettings) -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val combo = draft.liveMode == LiveMode.COMBO
    Row(Modifier.fillMaxWidth().background(scheme.surfaceContainerHighest, AppShapes.Control).padding(3.dp)) {
        LiveMode.entries.forEach { mode ->
            val selected = mode == draft.liveMode
            Box(Modifier.weight(1f)
                .then(if (selected) Modifier.background(scheme.surfaceContainerLowest, AppShapes.Small) else Modifier)
                .selectable(selected, role = Role.Tab) { update(draft.copy(liveMode = mode)) }
                .heightIn(min = 42.dp), contentAlignment = Alignment.Center) {
                Text(stringResource(if (mode == LiveMode.COMBO) R.string.combo_title else R.string.live_native),
                    style = MaterialTheme.typography.titleSmall,
                    color = if (selected) scheme.onSurface else scheme.onSurfaceVariant)
            }
        }
    }
    if (combo) {
        for (recording in listOf(true, false)) {
            val source = if (recording) draft.inputSource else draft.outputSource
            val title = stringResource(if (recording) R.string.voice_asr else R.string.voice_tts)
            val options = SpeechSource.entries.filter { recording || it != SpeechSource.SONIOX }
            Choice(title, options.map { stringResource(it.label(recording)) }, options.indexOf(source),
                disabled = if (recording && !system) options.indexOf(SpeechSource.SYSTEM) else -1) {
                update(if (recording) draft.copy(inputSource = options[it]) else draft.copy(outputSource = options[it]))
            }
            key(recording, source) {
                if (recording && source == SpeechSource.LOCAL && !installed) DownloadModel(onInstalled)
                if (!source.device) {
                    val service = source.service
                    if (service != null && (recording || service != draft.inputSource.service))
                        Credential(draft, service, update)
                    if (recording && source == SpeechSource.QWEN)
                        Field(R.string.voice_workspace, draft.workspace) { update(draft.copy(workspace = it)) }
                    EndpointFields(draft, source, recording, update)
                }
            }
            HorizontalDivider(color = scheme.outlineVariant)
        }
        val rates = listOf(0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
        Choice(stringResource(R.string.voice_speed), rates.map { "$it×" }, rates.indexOf(draft.speed)) {
            update(draft.copy(speed = rates[it]))
        }
        Toggle(R.string.voice_interrupt, draft.allowInterrupt) { update(draft.copy(allowInterrupt = it)) }
    } else {
        val providers = VoiceProvider.entries.filter { it.supportsLive }
        Choice(stringResource(R.string.voice_provider), providers.map {
            when (it) {
                VoiceProvider.DOUBAO -> stringResource(R.string.voice_doubao)
                VoiceProvider.OPENAI -> stringResource(R.string.voice_openai)
                else -> stringResource(R.string.voice_gemini)
            }
        },
            providers.indexOf(draft.realtimeProvider)) { update(draft.copy(realtimeProvider = providers[it])) }
        key(draft.realtimeProvider) { Credential(draft, draft.realtimeProvider, update) }
    }
    Toggle(R.string.voice_read_replies, draft.readReplies) { update(draft.copy(readReplies = it)) }
    val provider = draft.realtimeProvider
    Text(if (combo) stringResource(R.string.combo_disclosure)
        else stringResource(R.string.live_disclosure, provider.endpoint.model, provider.host),
        style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
    if (combo) key(draft) {
        TestVoice(draft, draft.configured && when (draft.inputSource) {
            SpeechSource.SYSTEM -> system
            SpeechSource.LOCAL -> installed
            else -> true
        })
    }
}

private fun SpeechSource.label(recording: Boolean) = when (this) {
    SpeechSource.SYSTEM -> R.string.voice_system
    SpeechSource.LOCAL -> if (recording) R.string.voice_local else R.string.voice_offline
    SpeechSource.DOUBAO -> R.string.voice_doubao
    SpeechSource.OPENAI -> R.string.voice_openai
    SpeechSource.SONIOX -> R.string.voice_soniox
    SpeechSource.QWEN -> R.string.voice_qwen
    SpeechSource.CUSTOM -> R.string.voice_custom
}

@Composable
private fun Credential(draft: VoiceSettings, service: VoiceProvider, update: (VoiceSettings) -> Unit) {
    val value = draft.keyFor(service)
    var editing by remember { mutableStateOf(value.isEmpty()) }
    if (value.isNotEmpty() && !editing) {
        TextButton(onClick = { editing = true }) {
            Text(stringResource(if (draft.isModelKey(service)) R.string.voice_reusing_key else R.string.voice_saved_key))
        }
    } else {
        KeyField(if (draft.isModelKey(service)) "" else value) {
            editing = true
            update(draft.withKey(service, it))
        }
        if (draft.hasModelKey(service)) TextButton(onClick = { editing = false; update(draft.useModelKey(service)) }) {
            Text(stringResource(R.string.voice_use_model_key))
        }
    }
}

@Composable
private fun EndpointFields(draft: VoiceSettings, source: SpeechSource, recording: Boolean, update: (VoiceSettings) -> Unit) {
    val options = (if (recording) draft.inputs else draft.outputs)[source] ?: SpeechOptions()
    fun change(value: SpeechOptions) = update(if (recording) draft.copy(inputs = draft.inputs + (source to value))
        else draft.copy(outputs = draft.outputs + (source to value)))
    val preset = draft.preset(source, recording)
    var expanded by remember { mutableStateOf(false) }
    if (preset == null) {
        Text(stringResource(if (recording) R.string.voice_custom_asr else R.string.voice_custom_tts),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Field(R.string.voice_url, options.url) {
            change(options.copy(url = it, key = if (it == options.url) options.key else ""))
        }
        KeyField(options.key) { change(options.copy(key = it)) }
    } else {
        Row(Modifier.fillMaxWidth().clickable { expanded = !expanded }.heightIn(min = 40.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.voice_advanced), Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Icon(if (expanded) DroidanceIcons.ChevronUp else DroidanceIcons.ChevronDown, null, Modifier.size(16.dp))
        }
    }
    if (expanded || preset == null) {
        Field(R.string.voice_model_id, options.model, preset?.model) { change(options.copy(model = it)) }
        if (!recording) Field(R.string.voice_timbre, options.voice, preset?.voice) { change(options.copy(voice = it)) }
    }
}

@Composable
private fun Field(label: Int, value: String, hint: String? = null, edit: (String) -> Unit) {
    OutlinedTextField(value, { edit(it.trim()) }, Modifier.fillMaxWidth(), singleLine = true,
        label = { Text(stringResource(label)) }, placeholder = { if (hint != null) Text(hint) },
        shape = AppShapes.Control, colors = droidanceFieldColors(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Choice(title: String, values: List<String>, selected: Int, disabled: Int = -1, select: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().clickable { open = true }.heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Text(values.getOrNull(selected).orEmpty(), Modifier.widthIn(max = 210.dp),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.width(6.dp))
        Icon(DroidanceIcons.ChevronRight, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (open) ModalBottomSheet(onDismissRequest = { open = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 20.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(bottom = 12.dp))
            values.forEachIndexed { index, name ->
                Row(Modifier.fillMaxWidth().selectable(index == selected, enabled = index != disabled,
                    role = Role.RadioButton) { open = false; select(index) }.heightIn(min = 52.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(name, Modifier.weight(1f))
                    if (index == disabled) Text(stringResource(R.string.voice_unsupported),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else if (index == selected) Icon(DroidanceIcons.Check, null, Modifier.size(20.dp))
                }
            }
        }
    }
}

@Composable
private fun Toggle(label: Int, value: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(value, role = Role.Switch, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label), Modifier.weight(1f))
        Switch(value, null, Modifier.scale(SETTINGS_SWITCH_SCALE), colors = droidanceSwitchColors())
    }
}

@Composable
private fun DownloadModel(onInstalled: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (failed) Text(stringResource(R.string.voice_download_failed), color = MaterialTheme.colorScheme.error)
    TextButton(enabled = !loading, onClick = {
        loading = true
        failed = false
        scope.launch {
            try {
                LocalModel.download(context)
                onInstalled()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                failed = true
            } finally { loading = false }
        }
    }) { Text(stringResource(if (loading) R.string.voice_downloading else R.string.voice_download)) }
}

@Composable
private fun TestVoice(draft: VoiceSettings, enabled: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    var result by remember { mutableStateOf("") }
    var status by remember { mutableIntStateOf(0) }
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_STOP) {
        job?.cancel()
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) status = R.string.voice_permission_missing
        else if (job == null) job = scope.launch {
            result = ""
            status = R.string.voice_listen
            try {
                withTimeoutOrNull(60_000) {
                    testVoice(context, draft) { result = it; status = 0 }
                    true
                } ?: run { status = R.string.voice_failed }
            } catch (cancel: CancellationException) {
                status = 0
                throw cancel
            } catch (_: Exception) {
                status = if (result.isBlank()) R.string.voice_failed else R.string.voice_synthesis_failed
            } finally { job = null }
        }
    }
    OutlinedButton(onClick = {
        if (job != null) job?.cancel() else permission.launch(Manifest.permission.RECORD_AUDIO)
    }, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = AppShapes.Control) {
        Text(stringResource(if (job == null) R.string.voice_test else R.string.voice_cancel))
    }
    if (result.isNotBlank()) Text(result)
    if (status != 0) Text(stringResource(status), style = MaterialTheme.typography.bodyMedium)
}
