// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.droidance.R
import com.droidance.ui.components.DroidanceDialog
import com.droidance.ui.icons.DroidanceIcons
import com.droidance.ui.theme.AppDimensions
import com.droidance.voice.*
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Composable
fun SettingsLiveScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext
    val scope = rememberCoroutineScope()
    val writer = remember { Mutex() }
    var settings by remember { mutableStateOf<VoiceSettings?>(null) }
    var menu by remember { mutableStateOf<VoiceKind?>(null) }
    var editor by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableIntStateOf(0) }
    var systemServices by remember { mutableStateOf<Set<VoiceKind>?>(null) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        scope.launch {
            systemServices = withContext(Dispatchers.IO) {
                VoiceKind.entries.filterTo(mutableSetOf()) {
                    runCatching { systemSpeechAvailable(app, it) }.getOrDefault(false)
                }
            }
        }
    }
    var installed by remember { mutableStateOf(emptySet<LocalModel>()) }
    var downloading by remember { mutableStateOf<LocalModel?>(null) }
    var percent by remember { mutableIntStateOf(0) }
    var downloadJob by remember { mutableStateOf<Job?>(null) }

    val window = remember(context) {
        generateSequence(context) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<Activity>().firstOrNull()?.window
    }
    if (editor != null) DisposableEffect(window) {
        val flag = WindowManager.LayoutParams.FLAG_SECURE
        val added = window != null && (window.attributes.flags and flag) == 0
        if (added) window?.addFlags(flag)
        onDispose { if (added) window?.clearFlags(flag) }
    }
    LaunchedEffect(app) {
        withContext(Dispatchers.IO) {
            runCatching {
                // Retire only the two app-managed speech packs. Keep recognition and API settings.
                for (name in listOf("kokoro-int8-multi-lang-v1_1", "vits-melo-tts-zh_en")) {
                    val directory = app.noBackupFilesDir.resolve(name)
                    if (directory.isDirectory) directory.deleteRecursively()
                }
                VoiceSettings.read(app) to LocalModel.entries.filterTo(mutableSetOf()) { it.installed(app) }
            }
        }.onSuccess { (saved, available) -> settings = saved; installed = available }
            .onFailure { error = R.string.speech_models_read_error }
    }

    fun save(next: VoiceSettings) {
        error = 0
        settings = next
        // Finish committed gestures in order even if Back immediately disposes this screen.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                writer.withLock {
                    val result = withContext(Dispatchers.IO) { runCatching { VoiceSettings.save(app, next) } }
                    if (result.isFailure && settings === next) {
                        error = R.string.speech_models_error
                        settings = withContext(Dispatchers.IO) { runCatching { VoiceSettings.read(app) }.getOrNull() }
                    }
                }
            }
        }
    }
    fun back() {
        when {
            editor != null -> editor = null
            menu != null -> menu = null
            else -> onBack()
        }
    }
    fun select(kind: VoiceKind, id: String) {
        save(checkNotNull(settings).select(kind, id))
        menu = null
    }
    fun download(model: LocalModel) {
        if (downloading != null) {
            if (downloading == model) downloadJob?.cancel()
            return
        }
        error = 0
        percent = 0
        downloading = model
        downloadJob = scope.launch {
            try {
                val progress: (Float) -> Unit = { percent = (it * 100).roundToInt().coerceIn(0, 100) }
                model.download(app, progress)
                ensureActive()
                installed = installed + model
                if (menu == VoiceKind.INPUT && editor == null) {
                    val current = checkNotNull(settings)
                    when (model) {
                        LocalModel.SENSE_VOICE -> select(VoiceKind.INPUT, LOCAL_VOICE)
                        LocalModel.X_ASR_OFFLINE -> save(current.select(VoiceKind.INPUT, X_ASR))
                        LocalModel.X_ASR_STREAMING -> if (current.inputSource == X_ASR) save(current.copy(xAsrStreaming = true))
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                error = R.string.voice_download_failed
            } finally {
                downloading = null
            }
        }
    }
    BackHandler(enabled = menu != null, onBack = ::back)
    SubScreenScaffold(title = stringResource(when {
        editor != null -> R.string.voice_api
        menu == VoiceKind.INPUT -> R.string.voice_asr
        menu == VoiceKind.OUTPUT -> R.string.voice_tts
        else -> R.string.speech_models_title
    }), onBack = ::back, actions = {
        if (menu == null) {
            var info by remember { mutableStateOf(false) }
            IconButton(onClick = { info = true }) {
                Icon(DroidanceIcons.Info, stringResource(R.string.voice_info))
            }
            if (info) DroidanceDialog(
                onDismissRequest = { info = false },
                title = stringResource(R.string.voice_info),
                text = stringResource(R.string.combo_disclosure),
                confirmLabel = stringResource(R.string.common_confirm),
                onConfirm = { info = false }
            )
        }
    }) { padding ->
        val kind = menu
        val id = editor
        val current = settings
        val services = systemServices
        val scroll = key(kind, id) { rememberScrollState() }
        Column(Modifier.fillMaxSize().padding(padding).imePadding().verticalScroll(scroll)
            .padding(top = 10.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (error != 0) Text(stringResource(error), Modifier.padding(horizontal = 16.dp),
                color = MaterialTheme.colorScheme.error)
            when {
                current == null || services == null -> if (error == 0) LinearProgressIndicator(Modifier.fillMaxWidth())
                kind == null -> LiveOverview(current, installed, services, ::save) { menu = it }
                id == null -> VoiceServices(current, kind, installed, kind in services, downloading, percent,
                    onDownload = ::download, save = ::save,
                    onSelect = { if (it == X_ASR) save(current.select(kind, it)) else select(kind, it) }, onEdit = { editor = it })
                else -> key(id) {
                    SpeechApiEditor(current, kind, id) {
                        save(it)
                        editor = null
                        menu = null
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveOverview(settings: VoiceSettings, installed: Set<LocalModel>,
                         systemServices: Set<VoiceKind>, save: (VoiceSettings) -> Unit,
                         open: (VoiceKind) -> Unit) {
    SettingsCardGroup {
        VoiceKind.entries.forEach { kind ->
            val input = kind == VoiceKind.INPUT
            if (!input) SettingsInsetDivider(startIndent = 48.dp)
            val name = when (val id = settings.selected(kind)) {
                SYSTEM_VOICE -> if (input) {
                    stringResource(if (LocalModel.SENSE_VOICE in installed) R.string.voice_local else R.string.voice_not_downloaded)
                } else {
                    stringResource(if (kind in systemServices) R.string.voice_system else R.string.voice_system_missing)
                }
                LOCAL_VOICE -> stringResource(if (LocalModel.SENSE_VOICE in installed) R.string.voice_local else R.string.voice_not_downloaded)
                X_ASR -> stringResource(if (LocalModel.X_ASR_OFFLINE in installed) R.string.voice_x_asr else R.string.voice_not_downloaded)
                else -> settings.apiLabel(kind, id)
            }
            SettingsNavItem(title = stringResource(if (input) R.string.voice_asr else R.string.voice_tts),
                value = name, icon = ImageVector.vectorResource(if (input) R.drawable.ic_live_mic else R.drawable.ic_live_sound),
                onClick = { open(kind) })
        }
    }
    val ready = when {
        settings.systemPlayback -> VoiceKind.OUTPUT in systemServices
        else -> settings.playback != null
    }
    SettingsCardGroup {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.weight(1f)) { SpeedControl(settings.playbackSpeed) { save(settings.withSpeed(it)) } }
            key(settings) {
                PreviewButton(settings.takeIf { ready }, onMissing = { open(VoiceKind.OUTPUT) })
            }
        }
    }
    SettingsCardGroup {
        SettingsSwitchItem(stringResource(R.string.voice_interrupt), checked = settings.allowInterrupt) {
            save(settings.copy(allowInterrupt = !settings.allowInterrupt))
        }
        SettingsInsetDivider()
        SettingsSwitchItem(stringResource(R.string.voice_read_replies), checked = settings.readReplies) {
            if (ready || settings.readReplies) save(settings.copy(readReplies = !settings.readReplies))
            else open(VoiceKind.OUTPUT)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SpeedControl(speed: Float, save: (Float) -> Unit) {
    var value by remember(speed) { mutableFloatStateOf(speed) }
    Row(Modifier.fillMaxWidth().heightIn(min = 54.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(R.string.voice_speed))
        Slider(value = value, onValueChange = { value = (it * 10).roundToInt() / 10f },
            onValueChangeFinished = { save(value) }, valueRange = 0.5f..2f,
            thumb = {
                Box(Modifier.size(21.dp).shadow(3.dp, CircleShape).background(Color.White, CircleShape))
            },
            track = {
                Box(Modifier.fillMaxWidth().height(4.dp).background(MaterialTheme.colorScheme.outlineVariant, CircleShape)) {
                    Box(Modifier.fillMaxWidth((value - 0.5f) / 1.5f).fillMaxHeight().background(MaterialTheme.colorScheme.onSurface, CircleShape))
                }
            }, modifier = Modifier.weight(1f))
        Text(stringResource(R.string.voice_rate, value), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun openRecognitionSettings(context: Context) {
    for (action in listOf(Settings.ACTION_VOICE_INPUT_SETTINGS, Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS,
        Settings.ACTION_SETTINGS)) {
        if (runCatching { context.startActivity(Intent(action)) }.isSuccess) return
    }
    android.widget.Toast.makeText(context, R.string.voice_system_missing, android.widget.Toast.LENGTH_SHORT).show()
}

@Composable
private fun LocalPackRow(model: LocalModel, title: Int, subtitle: Int?, selected: Boolean,
                         installed: Set<LocalModel>, downloading: LocalModel?, percent: Int,
                         onDownload: (LocalModel) -> Unit, onSelect: () -> Unit) {
    val active = downloading == model
    val available = model in installed
    val accent = MaterialTheme.colorScheme.onSurface
    Row(Modifier.fillMaxWidth().clickable(enabled = available || downloading == null || active) {
        if (available) onSelect() else onDownload(model)
    }.heightIn(min = AppDimensions.RowMinHeight).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(title))
            if (subtitle != null) Text(stringResource(subtitle), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        when {
            active -> Text(stringResource(R.string.voice_downloading, percent), color = accent)
            !available -> Text(stringResource(R.string.voice_download, model.megabytes), color = accent)
            selected -> Icon(DroidanceIcons.Check, null, tint = accent)
        }
    }
    if (active) LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth(),
        color = accent, trackColor = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun VoiceServices(settings: VoiceSettings, kind: VoiceKind, installed: Set<LocalModel>, systemAvailable: Boolean,
                          downloading: LocalModel?, percent: Int, onDownload: (LocalModel) -> Unit,
                          save: (VoiceSettings) -> Unit,
                          onSelect: (String) -> Unit, onEdit: (String) -> Unit) {
    val input = kind == VoiceKind.INPUT
    val accent = MaterialTheme.colorScheme.onSurface
    SettingsCardGroup {
        if (input) {
            LocalPackRow(LocalModel.SENSE_VOICE, R.string.voice_local, R.string.voice_offline,
                settings.localModel == LocalModel.SENSE_VOICE, installed, downloading, percent, onDownload) {
                onSelect(LOCAL_VOICE)
            }
            SettingsInsetDivider()
            LocalPackRow(LocalModel.X_ASR_OFFLINE, R.string.voice_x_asr, R.string.voice_bilingual,
                settings.inputSource == X_ASR, installed, downloading, percent, onDownload) {
                onSelect(X_ASR)
            }
        } else {
            Row(Modifier.fillMaxWidth().clickable(enabled = systemAvailable) {
                onSelect(SYSTEM_VOICE)
            }
                .heightIn(min = AppDimensions.RowMinHeight).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.voice_system), Modifier.weight(1f))
                if (!systemAvailable) Text(stringResource(R.string.voice_system_missing),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                else if (settings.selected(kind) == SYSTEM_VOICE) Icon(DroidanceIcons.Check, null, tint = accent)
            }
        }
        val ids = settings.profiles(kind).keys + settings.selected(kind)
        for (id in ids) {
            if (settings.profile(kind, id) == null) continue
            SettingsInsetDivider()
            val name = settings.apiLabel(kind, id)
            Row(Modifier.fillMaxWidth().clickable {
                if (settings.resolve(kind, id) != null) onSelect(id) else onEdit(id)
            }.heightIn(min = AppDimensions.RowMinHeight).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (id == settings.selected(kind)) Icon(DroidanceIcons.Check, null, tint = accent)
                IconButton(onClick = { onEdit(id) }) {
                    Icon(DroidanceIcons.Pencil, stringResource(R.string.voice_edit, name), Modifier.size(18.dp))
                }
            }
        }
        SettingsInsetDivider()
        Row(Modifier.fillMaxWidth().clickable { onEdit(UUID.randomUUID().toString()) }
            .heightIn(min = AppDimensions.RowMinHeight).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(DroidanceIcons.Add, null, Modifier.size(20.dp), tint = accent)
            Text(stringResource(R.string.voice_add_api), color = accent)
        }
    }
    if (input && settings.inputSource == X_ASR && LocalModel.X_ASR_OFFLINE in installed) {
        SettingsCardGroup {
            val streaming = LocalModel.X_ASR_STREAMING
            if (streaming in installed) {
                SettingsSwitchItem(stringResource(R.string.voice_local_streaming), checked = settings.xAsrStreaming) {
                    save(settings.copy(xAsrStreaming = !settings.xAsrStreaming))
                }
            } else {
                LocalPackRow(streaming, R.string.voice_local_streaming, null, false,
                    installed, downloading, percent, onDownload) {}
            }
            SettingsInsetDivider()
            var editing by remember { mutableStateOf(false) }
            Text(stringResource(R.string.voice_hotwords), Modifier.fillMaxWidth()
                .clickable { editing = true }.padding(16.dp))
            if (editing) {
                var value by remember { mutableStateOf(settings.xAsrHotwords) }
                val context = LocalContext.current
                val vocabulary by produceState<Set<String>?>(null, context) {
                    this.value = withContext(Dispatchers.IO) {
                        try { LocalModel.X_ASR_OFFLINE.vocabulary(context) } catch (_: java.io.IOException) { emptySet() }
                    }
                }
                val valid = remember(value, vocabulary) {
                    val phrases = value.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                    val tokens = vocabulary
                    phrases.isEmpty() || (tokens != null && phrases.size <= 64 &&
                        encodeHotwords(value, tokens).split('/').count { it.isNotEmpty() } == phrases.size)
                }
                AlertDialog(onDismissRequest = { editing = false },
                    title = { Text(stringResource(R.string.voice_hotwords)) },
                    text = {
                        Column {
                            OutlinedTextField(value, { value = it }, minLines = 3, maxLines = 6,
                                isError = !valid && vocabulary != null,
                                placeholder = { Text(stringResource(R.string.voice_hotwords_hint)) })
                            if (!valid && vocabulary != null) Text(stringResource(R.string.voice_hotwords_invalid),
                                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            save(settings.copy(xAsrHotwords = value.trim()))
                            editing = false
                        }, enabled = valid) {
                            Text(stringResource(R.string.common_confirm))
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { editing = false }) { Text(stringResource(R.string.common_cancel)) }
                    })
            }
        }
    }
    if (input && (settings.localModel?.let { it in installed } ?: (settings.recognition != null))) key(settings) {
        RecognitionTrial(if (settings.inputSource == SYSTEM_VOICE) settings.select(kind, LOCAL_VOICE) else settings)
    }
}

@Composable
internal fun PreviewButton(settings: VoiceSettings?, onMissing: (() -> Unit)? = null) {
    val context = LocalContext.current
    val sample = stringResource(R.string.voice_sample)
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { job?.cancel() }
    TextButton(colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.primary),
        enabled = settings != null || onMissing != null, onClick = {
        if (job != null) job?.cancel()
        else if (settings == null) onMissing?.invoke()
        else job = scope.launch {
            try {
                withTimeoutOrNull(45_000) { speakReply(context, settings, sample) }
                    ?: error("Playback timeout")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                android.widget.Toast.makeText(context, R.string.voice_synthesis_failed, android.widget.Toast.LENGTH_SHORT).show()
            } finally { job = null }
        }
    }) {
        Icon(if (job == null) DroidanceIcons.Play else DroidanceIcons.Close, null, Modifier.size(16.dp))
        Spacer(Modifier.width(4.dp))
        Text(stringResource(if (job == null) R.string.voice_preview else R.string.voice_cancel))
    }
}

@Composable
private fun RecognitionTrial(settings: VoiceSettings) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    var result by remember { mutableStateOf("") }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { job?.cancel() }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) result = context.getString(R.string.voice_permission_missing)
        else if (job == null) job = scope.launch {
            result = ""
            try {
                result = testRecognition(context, settings)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: SystemRecognitionFailure) {
                result = context.getString(failure.messageId)
            } catch (_: Exception) {
                result = context.getString(R.string.voice_failed)
            } finally { job = null }
        }
    }
    Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        FilledIconButton(onClick = {
            if (job != null) job?.cancel() else permission.launch(Manifest.permission.RECORD_AUDIO)
        }, modifier = Modifier.size(60.dp), colors = IconButtonDefaults.filledIconButtonColors(
            containerColor = if (job != null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary)) {
            Icon(if (job == null) ImageVector.vectorResource(R.drawable.ic_live_wave) else DroidanceIcons.Close,
                stringResource(if (job == null) R.string.voice_try else R.string.voice_cancel))
        }
        Text(stringResource(if (job == null) R.string.voice_try else R.string.voice_listen))
        if (result.isNotEmpty()) Text(result)
    }
}
