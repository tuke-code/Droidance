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
import com.droidance.ui.components.DroidanceDropdownMenu
import com.droidance.ui.icons.DroidanceIcons
import com.droidance.ui.theme.AppShapes
import com.droidance.voice.LiveMode
import com.droidance.voice.VoiceProvider
import com.droidance.voice.VoiceSettings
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

    fun save() {
        val next = draft
        val clearing = saved?.keyFor(next.provider)?.isNotBlank() == true && next.keyFor(next.provider).isEmpty()
        if (!next.valid() || (!next.configured && !clearing)) {
            error = R.string.speech_models_invalid
            return
        }
        error = 0
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { VoiceSettings.save(appContext, if (clearing) next.copy(readReplies = false) else next) } }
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
                val mode = draft.liveMode
                val provider = draft.provider
                TabRow(selectedTabIndex = mode.ordinal) {
                    LiveMode.entries.forEach { option ->
                        Tab(selected = option == mode, onClick = { update(draft.copy(liveMode = option)) },
                            text = { Text(stringResource(if (option == LiveMode.COMBO)
                                R.string.combo_title else R.string.live_native)) })
                    }
                }
                VoiceCard {
                    val labels = listOf(stringResource(R.string.voice_doubao), stringResource(R.string.voice_openai))
                    if (mode == LiveMode.COMBO) {
                        Text(labels.first(), style = MaterialTheme.typography.titleMedium)
                    } else {
                        VoiceProviderMenu(labels[provider.ordinal], labels) {
                            update(draft.copy(realtimeProvider = VoiceProvider.entries[it]))
                        }
                    }
                    key(provider) {
                        var edit by remember { mutableStateOf(false) }
                        if (draft.isModelKey(provider) && !edit) {
                            TextButton(onClick = { edit = true }) {
                                Text(stringResource(R.string.voice_reusing_key))
                            }
                        } else {
                            KeyField(if (draft.isModelKey(provider)) "" else draft.keyFor(provider)) {
                                update(draft.withKey(provider, it))
                            }
                            if (draft.hasModelKey(provider)) {
                                TextButton(onClick = { edit = false; update(draft.useModelKey(provider)) }) {
                                    Text(stringResource(R.string.voice_use_model_key))
                                }
                            }
                        }
                    }
                    Text(if (mode == LiveMode.COMBO) stringResource(R.string.combo_disclosure)
                        else stringResource(R.string.live_disclosure, provider.endpoint.model, provider.host),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                VoiceCard {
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
private fun KeyField(value: String, change: (String) -> Unit) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = { change(it.trim()) },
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
