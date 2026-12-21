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
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.droidance.R
import com.droidance.ui.icons.DroidanceIcons
import com.droidance.ui.theme.AccentBlue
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
    var packs by remember { mutableStateOf(emptySet<VoiceKind>()) }
    var downloading by remember { mutableStateOf<VoiceKind?>(null) }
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
                VoiceSettings.read(app) to buildSet {
                    if (LocalModel.installed(app)) add(VoiceKind.INPUT)
                    if (KokoroModel.installed(app)) add(VoiceKind.OUTPUT)
                }
            }
        }.onSuccess { (saved, installed) -> settings = saved; packs = installed }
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
    fun download(kind: VoiceKind) {
        if (downloading == kind) { downloadJob?.cancel(); return }
        if (downloading != null) return
        error = 0
        percent = 0
        downloading = kind
        downloadJob = scope.launch {
            try {
                val progress: (Float) -> Unit = { percent = (it * 100).roundToInt().coerceIn(0, 100) }
                when (kind) {
                    VoiceKind.INPUT -> LocalModel.download(app, progress)
                    VoiceKind.OUTPUT -> KokoroModel.download(app, progress)
                }
                packs = packs + kind
                if (menu == kind && editor == null) select(kind, LOCAL_VOICE)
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
            if (info) AlertDialog(onDismissRequest = { info = false },
                title = { Text(stringResource(R.string.voice_info)) },
                text = { Text(stringResource(R.string.combo_disclosure)) },
                confirmButton = { TextButton(onClick = { info = false }) { Text(stringResource(R.string.common_confirm)) } })
        }
    }) { padding ->
        val kind = menu
        val id = editor
        val current = settings
        val scroll = key(kind, id) { rememberScrollState() }
        Column(Modifier.fillMaxSize().padding(padding).imePadding().verticalScroll(scroll)
            .padding(top = 10.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (error != 0) Text(stringResource(error), Modifier.padding(horizontal = 16.dp),
                color = MaterialTheme.colorScheme.error)
            when {
                current == null -> if (error == 0) LinearProgressIndicator(Modifier.fillMaxWidth())
                kind == null -> LiveOverview(current, packs, ::save) { menu = it }
                id == null -> VoiceServices(current, kind, kind in packs, downloading, percent,
                    onLocal = { if (kind in packs) select(kind, LOCAL_VOICE) else download(kind) },
                    onSelect = { select(kind, it) }, onEdit = { editor = it })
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
private fun LiveOverview(settings: VoiceSettings, packs: Set<VoiceKind>, save: (VoiceSettings) -> Unit,
                         open: (VoiceKind) -> Unit) {
    SettingsCardGroup {
        VoiceKind.entries.forEach { kind ->
            val input = kind == VoiceKind.INPUT
            if (!input) SettingsInsetDivider(startIndent = 50.dp)
            val name = if (settings.selected(kind) == LOCAL_VOICE)
                stringResource(if (kind in packs) R.string.voice_offline else R.string.voice_not_downloaded)
            else settings.apiLabel(kind, settings.selected(kind))
            SettingsNavItem(title = stringResource(if (input) R.string.voice_asr else R.string.voice_tts),
                value = name, icon = ImageVector.vectorResource(if (input) R.drawable.ic_live_mic else R.drawable.ic_live_sound),
                onClick = { open(kind) })
        }
    }
    val ready = if (settings.localPlayback) VoiceKind.OUTPUT in packs else settings.playback != null
    val output = settings.profile(VoiceKind.OUTPUT)
    if (settings.localPlayback || output != null) SettingsCardGroup {
        Column(Modifier.padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.voice_timbre), Modifier.weight(1f))
                key(settings) {
                    PreviewButton(settings.takeIf { ready }, onMissing = { open(VoiceKind.OUTPUT) })
                }
            }
            if (settings.localPlayback) {
                Row(Modifier.fillMaxWidth().selectableGroup().padding(bottom = 12.dp)) {
                    OfflineVoice.entries.forEach { voice ->
                        VoiceOrb(voice, settings.offlineVoice == voice, Modifier.weight(1f)) {
                            save(settings.copy(offlineVoice = voice))
                        }
                    }
                }
            } else if (output != null) {
                ApiVoicePicker(output) { voice ->
                    save(settings.edit(VoiceKind.OUTPUT, settings.outputSource, output.copy(voice = voice)))
                }
            }
            SettingsInsetDivider(0.dp, 0.dp)
            SpeedControl(settings.playbackSpeed) { save(settings.withSpeed(it)) }
        }
    }
    MaterialTheme(colorScheme = MaterialTheme.colorScheme.copy(primary = AccentBlue, onPrimary = Color.White)) {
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
                    Box(Modifier.fillMaxWidth((value - 0.5f) / 1.5f).fillMaxHeight().background(AccentBlue, CircleShape))
                }
            }, modifier = Modifier.weight(1f))
        Text(stringResource(R.string.voice_rate, value), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun VoiceOrb(voice: OfflineVoice, selected: Boolean, modifier: Modifier, select: () -> Unit) {
    val (label, colors, levels) = remember(voice) {
        when (voice) {
            OfflineVoice.FEMALE -> Triple(R.string.voice_female, listOf(Color(0xffffcad8), Color(0xffe88bca), Color(0xff8052e7)), listOf(5,12,18,10,24,16,7))
            OfflineVoice.MALE -> Triple(R.string.voice_male, listOf(Color(0xff97edf5), Color(0xff589afa), Color(0xff325ae8)), listOf(7,17,23,15,9,15,6))
            OfflineVoice.CARTOON -> Triple(R.string.voice_cartoon, listOf(Color(0xffffe38a), Color(0xffff9140), Color(0xffea5863)), listOf(6,18,11,22,9,16,6))
        }
    }
    val surface = MaterialTheme.colorScheme.surface
    Column(modifier.selectable(selected, role = Role.RadioButton, onClick = select),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.size(66.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) {
                if (selected) {
                    drawCircle(AccentBlue, 32.dp.toPx())
                    drawCircle(surface, 30.dp.toPx())
                }
                drawCircle(Brush.linearGradient(colors), 27.dp.toPx())
                levels.forEachIndexed { i, height ->
                    val offset = Offset(center.x + ((i - 3) * 4.6f).dp.toPx(), center.y)
                    val half = Offset(0f, height.dp.toPx() / 2)
                    drawLine(Color.White, offset - half, offset + half, 2.6.dp.toPx(), StrokeCap.Round)
                }
            }
            if (selected) Icon(DroidanceIcons.Check, null, Modifier.align(Alignment.BottomEnd)
                .size(21.dp).background(surface, CircleShape).padding(2.dp)
                .background(AccentBlue, CircleShape).padding(2.dp), tint = Color.White)
        }
        Text(stringResource(label), style = MaterialTheme.typography.bodyMedium,
            color = if (selected) AccentBlue else MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
private fun VoiceServices(settings: VoiceSettings, kind: VoiceKind, installed: Boolean,
                          downloading: VoiceKind?, percent: Int, onLocal: () -> Unit,
                          onSelect: (String) -> Unit, onEdit: (String) -> Unit) {
    val input = kind == VoiceKind.INPUT
    SettingsCardGroup {
        Row(Modifier.fillMaxWidth().clickable(enabled = installed || downloading == null || downloading == kind,
            onClick = onLocal).heightIn(min = 60.dp).padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.voice_offline))
                Text(stringResource(if (input) R.string.voice_local else R.string.voice_kokoro),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            when {
                downloading == kind -> Text(stringResource(R.string.voice_downloading, percent), color = AccentBlue)
                !installed -> Text(stringResource(R.string.voice_download, if (input) 240 else 176), color = AccentBlue)
                settings.selected(kind) == LOCAL_VOICE -> Icon(DroidanceIcons.Check, null, tint = AccentBlue)
            }
        }
        if (downloading == kind) LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
        val ids = settings.profiles(kind).keys + settings.selected(kind)
        for (id in ids) {
            if (settings.profile(kind, id) == null) continue
            SettingsInsetDivider()
            val name = settings.apiLabel(kind, id)
            Row(Modifier.fillMaxWidth().clickable {
                if (settings.resolve(kind, id) != null) onSelect(id) else onEdit(id)
            }.heightIn(min = 56.dp).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (id == settings.selected(kind)) Icon(DroidanceIcons.Check, null, tint = AccentBlue)
                IconButton(onClick = { onEdit(id) }) {
                    Icon(DroidanceIcons.Pencil, stringResource(R.string.voice_edit, name), Modifier.size(18.dp))
                }
            }
        }
        SettingsInsetDivider()
        Row(Modifier.fillMaxWidth().clickable { onEdit(UUID.randomUUID().toString()) }
            .heightIn(min = 56.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(DroidanceIcons.Add, null, Modifier.size(20.dp), tint = AccentBlue)
            Text(stringResource(R.string.voice_add_api), color = AccentBlue)
        }
    }
    val ready = if (settings.selected(kind) == LOCAL_VOICE) installed else settings.resolve(kind) != null
    if (ready && input) key(settings) { RecognitionTrial(settings) }
}

@Composable
internal fun PreviewButton(settings: VoiceSettings?, onMissing: (() -> Unit)? = null) {
    val context = LocalContext.current
    val sample = stringResource(R.string.voice_sample)
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { job?.cancel() }
    TextButton(colors = ButtonDefaults.textButtonColors(contentColor = AccentBlue),
        enabled = settings != null || onMissing != null, onClick = {
        if (job != null) job?.cancel()
        else if (settings == null) onMissing?.invoke()
        else job = scope.launch {
            try {
                withTimeoutOrNull(45_000) { speakReply(context, settings, sample, media = true) }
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
            containerColor = if (job != null) AccentBlue else MaterialTheme.colorScheme.primary)) {
            Icon(if (job == null) ImageVector.vectorResource(R.drawable.ic_live_wave) else DroidanceIcons.Close,
                stringResource(if (job == null) R.string.voice_try else R.string.voice_cancel))
        }
        Text(stringResource(if (job == null) R.string.voice_try else R.string.voice_listen))
        if (result.isNotEmpty()) Text(result)
    }
}
