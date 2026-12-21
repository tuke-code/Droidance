// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.ui.screens

import android.Manifest
import android.app.Activity
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.droidance.R
import com.droidance.ui.components.droidanceFieldColors
import com.droidance.ui.components.droidanceSwitchColors
import com.droidance.ui.icons.DroidanceIcons
import com.droidance.ui.theme.AppShapes
import com.droidance.ui.viewmodel.ComposerModelOption
import com.droidance.ui.viewmodel.composerModelOptions
import com.droidance.voice.*
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsVoiceModelScreen(onBack: () -> Unit) {
    val uiContext = LocalContext.current
    val appContext = uiContext.applicationContext
    val scope = rememberCoroutineScope()
    var loaded by remember { mutableStateOf(false) }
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

    var models by remember { mutableStateOf(emptyList<ComposerModelOption>()) }
    var installed by remember { mutableStateOf(LocalModel.installed(appContext)) }
    LaunchedEffect(appContext) {
        withContext(Dispatchers.IO) {
            runCatching {
                val manager = voiceProviders(appContext)
                VoiceSettings.read(appContext) to composerModelOptions(manager.getEnabledConfigs(), manager.presets)
            }
        }.onSuccess { (settings, options) ->
            loaded = true
            draft = settings
            models = options
        }.onFailure { error = R.string.speech_models_read_error }
        busy = false
    }

    var menu by remember { mutableStateOf<VoiceKind?>(null) }
    var editing by remember { mutableStateOf<String?>(null) }
    fun back() {
        if (busy) return
        error = 0
        when {
            editing != null -> editing = null
            menu != null -> menu = null
            else -> onBack()
        }
    }
    BackHandler(enabled = busy || menu != null) { back() }

    fun save() {
        val next = draft
        if (next.liveMode == LiveMode.FIXED && models.none { next.matches(it) }) {
            error = R.string.voice_select_model
            return
        }
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { VoiceSettings.save(appContext, next.copy(readReplies = next.readReplies && next.playback != null)) }
            }
            busy = false
            if (result.isSuccess) onBack() else error = R.string.speech_models_error
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(menu?.title() ?: R.string.speech_models_title), fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = ::back) { Icon(DroidanceIcons.ArrowBack, stringResource(R.string.common_back)) }
                },
                actions = {
                    if (menu == null) TextButton(enabled = !busy && loaded, onClick = ::save) {
                        Text(stringResource(R.string.common_save))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)
            )
        }
    ) { innerPadding ->
        val kind = menu
        val id = editing
        val scroll = key(kind, id) { rememberScrollState() }
        LaunchedEffect(error) { if (error != 0) scroll.scrollTo(0) }
        Column(
            Modifier.fillMaxSize().padding(innerPadding).imePadding().verticalScroll(scroll)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (error != 0) Text(stringResource(error), color = MaterialTheme.colorScheme.error)
            if (!loaded || busy) return@Column
            when {
                kind == null -> VoiceOverview(draft, models, installed, ::update) { error = 0; menu = it }
                id == null -> VoiceList(draft, kind, installed, { installed = true },
                    select = { update(draft.select(kind, it)); menu = null }, edit = { editing = it })
                else -> key(kind, id) {
                    ProfileEditor(draft, kind, id) {
                        update(it)
                        editing = null
                        menu = null
                    }
                }
            }
        }
    }
}

private fun VoiceSettings.matches(option: ComposerModelOption) =
    fixedProviderId == option.providerId && fixedModelId == option.modelId

private fun VoiceKind.title() = when (this) {
    VoiceKind.INPUT -> R.string.voice_asr
    VoiceKind.OUTPUT -> R.string.voice_tts
    VoiceKind.DUPLEX -> R.string.voice_provider
}

@Composable
private fun VoiceSettings.label(kind: VoiceKind, id: String): String {
    if (kind == VoiceKind.INPUT && id == LOCAL_ASR) return stringResource(R.string.voice_local)
    val item = profile(kind, id)
    return item?.name?.takeIf { it.isNotBlank() } ?: labelForProtocol(item?.protocol)
}

@Composable
private fun labelForProtocol(protocol: VoiceProvider?): String =
    stringResource(when (protocol) {
        VoiceProvider.OPENAI -> R.string.voice_openai
        VoiceProvider.DOUBAO -> R.string.voice_doubao
        VoiceProvider.QWEN -> R.string.voice_qwen
        VoiceProvider.SONIOX -> R.string.voice_soniox
        VoiceProvider.GEMINI -> R.string.voice_gemini
        VoiceProvider.CUSTOM -> R.string.voice_custom
        null -> R.string.speech_models_none
    })

@Composable
private fun VoiceOverview(
    draft: VoiceSettings, models: List<ComposerModelOption>, installed: Boolean,
    update: (VoiceSettings) -> Unit, open: (VoiceKind) -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val combo = draft.liveMode != LiveMode.REALTIME
    val modes = listOf(LiveMode.COMBO to R.string.combo_title, LiveMode.FIXED to R.string.combo_fixed,
        LiveMode.REALTIME to R.string.live_native)
    Row(Modifier.fillMaxWidth().background(scheme.surfaceContainerHighest, AppShapes.Control).padding(3.dp)) {
        modes.forEach { (mode, title) ->
            val selected = mode == draft.liveMode
            Box(Modifier.weight(1f)
                .then(if (selected) Modifier.background(scheme.surfaceContainerLowest, AppShapes.Small) else Modifier)
                .selectable(selected, role = Role.Tab) { update(draft.copy(liveMode = mode)) }
                .heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
                Text(stringResource(title), style = MaterialTheme.typography.titleSmall,
                    color = if (selected) scheme.onSurface else scheme.onSurfaceVariant)
            }
        }
    }
    if (draft.liveMode == LiveMode.FIXED) {
        if (models.isEmpty()) Text(stringResource(R.string.voice_no_models), color = scheme.error)
        else Choice(stringResource(R.string.composer_model_title),
            models.map { "${it.providerName} · ${it.modelId}" }, models.indexOfFirst { draft.matches(it) }) {
            update(draft.copy(fixedProviderId = models[it].providerId, fixedModelId = models[it].modelId))
        }
    }
    if (!combo) {
        ServiceRow(draft, VoiceKind.DUPLEX, installed, open)
        draft.realtime?.let {
            Text(stringResource(R.string.live_disclosure, it.model, java.net.URI(it.url).host),
                style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        }
        HorizontalDivider(color = scheme.outlineVariant)
        Text(stringResource(R.string.voice_chat), style = MaterialTheme.typography.titleSmall)
    }
    ServiceRow(draft, VoiceKind.INPUT, installed, open)
    ServiceRow(draft, VoiceKind.OUTPUT, installed, open)
    HorizontalDivider(color = scheme.outlineVariant)
    if (combo) Toggle(R.string.voice_interrupt, draft.allowInterrupt) { update(draft.copy(allowInterrupt = it)) }
    Toggle(R.string.voice_read_replies, draft.readReplies && draft.playback != null) {
        if (draft.playback == null) open(VoiceKind.OUTPUT) else update(draft.copy(readReplies = it))
    }
    if (combo) {
        Text(stringResource(R.string.combo_disclosure), style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant)
        key(draft) { TestVoice(draft, draft.hasInput && draft.playback != null && (draft.inputSource != LOCAL_ASR || installed)) }
    }
}

@Composable
private fun ServiceRow(draft: VoiceSettings, kind: VoiceKind, installed: Boolean, open: (VoiceKind) -> Unit) {
    val id = draft.selected(kind)
    val ready = if (kind == VoiceKind.INPUT && id == LOCAL_ASR) installed else draft.resolve(kind) != null
    MenuRow(stringResource(kind.title()), if (ready) draft.label(kind, id) else stringResource(R.string.speech_models_none)) {
        open(kind)
    }
}

@Composable
private fun MenuRow(title: String, value: String, click: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = click).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Text(value.ifBlank { stringResource(R.string.speech_models_none) }, Modifier.widthIn(max = 190.dp),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.width(6.dp))
        Icon(DroidanceIcons.ChevronRight, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun VoiceList(draft: VoiceSettings, kind: VoiceKind, installed: Boolean, onInstalled: () -> Unit,
                      select: (String) -> Unit, edit: (String) -> Unit) {
    val profiles = draft.profiles(kind)
    val ids = buildSet {
        addAll(profiles.keys.filter { draft.profile(kind, it) != null })
        if (kind == VoiceKind.INPUT) add(LOCAL_ASR)
        for (protocol in kind.protocols) {
            if (protocol == VoiceProvider.CUSTOM) continue
            // Offer compatible PCM through Add model, without recommending the retiring Speech API.
            if (protocol == VoiceProvider.OPENAI && kind == VoiceKind.OUTPUT && draft.outputSource != protocol.name) continue
            add(protocol.name)
        }
    }
    for (id in ids) {
        val local = id == LOCAL_ASR
        val ready = if (local) installed else draft.resolve(kind, id) != null
        val label = draft.label(kind, id)
        Row(Modifier.fillMaxWidth().selectable(ready && draft.selected(kind) == id,
            enabled = !local || installed, role = Role.RadioButton) {
            if (ready) select(id) else edit(id)
        }.heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.bodyLarge)
                if (!local) Text(draft.profile(kind, id)?.model.orEmpty(), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (ready && draft.selected(kind) == id) Icon(DroidanceIcons.Check, null, Modifier.size(20.dp))
            if (!local) IconButton(onClick = { edit(id) }) {
                Icon(DroidanceIcons.Pencil, stringResource(R.string.voice_edit, label), Modifier.size(18.dp))
            }
        }
        if (local && !installed) DownloadModel { onInstalled(); select(LOCAL_ASR) }
    }
    OutlinedButton(onClick = { edit(UUID.randomUUID().toString()) },
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = AppShapes.Control) {
        Icon(DroidanceIcons.Add, null, Modifier.size(18.dp))
        Text(stringResource(R.string.provider_add_model))
    }
}

@Composable
private fun ProfileEditor(draft: VoiceSettings, kind: VoiceKind, id: String, apply: (VoiceSettings) -> Unit) {
    val initial = remember { draft.profile(kind, id) }
    val starter = kind.protocols.any { it.name == id && it != VoiceProvider.CUSTOM }
    var value by remember { mutableStateOf(initial ?: kind.template(kind.protocols.first())) }
    var rate by remember { mutableStateOf((value.speed ?: 1f).toString()) }
    var credentials by remember { mutableStateOf(draft) }
    var error by remember { mutableIntStateOf(0) }
    val protocol = checkNotNull(value.protocol)
    val service = draft.sharedService(kind, id, value)
    val names = kind.protocols.map { provider ->
        when (provider) {
            VoiceProvider.CUSTOM -> stringResource(if (kind == VoiceKind.INPUT) R.string.voice_custom_asr else R.string.voice_custom_tts)
            VoiceProvider.OPENAI -> stringResource(when (kind) {
                VoiceKind.DUPLEX -> R.string.voice_openai_live
                VoiceKind.OUTPUT -> R.string.voice_openai_pcm
                VoiceKind.INPUT -> R.string.voice_openai
            })
            else -> labelForProtocol(provider)
        }
    }
    Field(R.string.provider_name, value.name, if (starter) labelForProtocol(protocol) else null, KeyboardType.Text) {
        value = value.copy(name = it)
    }
    Choice(stringResource(R.string.provider_protocol), names, kind.protocols.indexOf(protocol)) {
        val selected = kind.protocols[it]
        if (selected != protocol) {
            credentials = draft
            value = if (kind == VoiceKind.OUTPUT && selected == VoiceProvider.OPENAI)
                SpeechOptions(name = value.name, protocol = selected)
            else kind.template(selected).copy(name = value.name)
        }
    }
    Field(if (kind.scheme(protocol) == "wss") R.string.voice_wss else R.string.voice_url, value.url) {
        credentials = draft
        value = value.changeUrl(it.trim())
    }
    if ("{WorkspaceId}" in value.url)
        Field(R.string.voice_workspace, value.workspace) { value = value.copy(workspace = it.trim()) }
    Field(if (protocol == VoiceProvider.DOUBAO && kind != VoiceKind.DUPLEX) R.string.voice_resource_id
        else R.string.voice_model_id, value.model) { value = value.copy(model = it.trim()) }
    key(service, protocol) {
        if (service == null) KeyField(value.key) { value = value.copy(key = it) }
        else Credential(credentials, service) { credentials = it }
    }
    Field(R.string.voice_key_id, value.keyId) { value = value.copy(keyId = it.trim()) }
    if (kind == VoiceKind.DUPLEX && protocol == VoiceProvider.OPENAI) {
        Field(R.string.voice_transcription_model, value.transcription) { value = value.copy(transcription = it.trim()) }
    }
    if (kind != VoiceKind.INPUT) {
        Field(R.string.voice_timbre, value.voice) { value = value.copy(voice = it.trim()) }
        Field(R.string.voice_speed, rate, keyboard = KeyboardType.Decimal) { rate = it.replace(',', '.') }
    }
    if (error != 0) Text(stringResource(error), color = MaterialTheme.colorScheme.error)
    Button(onClick = {
        val speed = if (kind == VoiceKind.INPUT) 1f else rate.toFloatOrNull()
        val profile = value.copy(name = value.name.trim(), speed = speed)
        val next = credentials.edit(kind, id, profile)
        val clear = service != null && draft.keyFor(service).isNotEmpty() && credentials.keyFor(service).isEmpty()
        error = when {
            !starter && profile.name.isBlank() -> R.string.provider_name_required
            speed == null || speed !in 0.5f..2f -> R.string.voice_speed
            !next.valid() || !clear && next.resolve(kind) == null -> R.string.speech_models_invalid
            else -> 0
        }
        if (error == 0) apply(next)
    }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = AppShapes.Control) {
        Text(stringResource(R.string.voice_apply_model))
    }
    if (initial != null && !starter) {
        var confirm by remember { mutableStateOf(false) }
        TextButton(onClick = { confirm = true }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error)
        }
        if (confirm) AlertDialog(onDismissRequest = { confirm = false },
            title = { Text(stringResource(R.string.provider_delete_confirm, draft.label(kind, id))) },
            confirmButton = { TextButton(onClick = { apply(draft.edit(kind, id, null)) }) {
                Text(stringResource(R.string.common_delete))
            } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.common_cancel)) } })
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
    MenuRow(title, values.getOrNull(selected).orEmpty()) { open = true }
    if (open) ModalBottomSheet(onDismissRequest = { open = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 20.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(bottom = 12.dp))
            values.forEachIndexed { index, name ->
                Row(Modifier.fillMaxWidth().selectable(index == selected,
                    role = Role.RadioButton) { open = false; select(index) }.heightIn(min = 52.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(name, Modifier.weight(1f))
                    if (index == selected) Icon(DroidanceIcons.Check, null, Modifier.size(20.dp))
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
