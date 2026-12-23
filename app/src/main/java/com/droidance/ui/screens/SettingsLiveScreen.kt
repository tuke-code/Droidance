// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.ui.screens

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.droidance.R
import com.droidance.ui.components.DroidanceDialog
import com.droidance.ui.icons.DroidanceIcons
import com.droidance.ui.theme.AppDimensions
import com.droidance.ui.viewmodel.ComposerModelOption
import com.droidance.ui.viewmodel.composerModelOptions
import com.droidance.voice.*
import com.droidance.voice.skydive.SkydiveAccount
import com.droidance.voice.skydive.SkydiveAccountProfile
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Composable
fun SettingsLiveScreen(
    onBack: () -> Unit,
    onOpenProviders: () -> Unit = {}
) {
    val context = LocalContext.current
    val app = context.applicationContext
    val scope = rememberCoroutineScope()
    val writer = remember { Mutex() }
    var settings by remember { mutableStateOf<VoiceSettings?>(null) }
    var menu by remember { mutableStateOf<VoiceKind?>(null) }
    var pickingModel by remember { mutableStateOf(false) }
    var editor by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableIntStateOf(0) }
    var systemServices by remember { mutableStateOf<Set<VoiceKind>?>(null) }
    var configuredModels by remember { mutableStateOf<List<ComposerModelOption>>(emptyList()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        scope.launch {
            val (services, models) = withContext(Dispatchers.IO) {
                val avail = VoiceKind.entries.filterTo(mutableSetOf()) {
                    runCatching { systemSpeechAvailable(app, it) }.getOrDefault(false)
                }
                val list = runCatching {
                    val manager = voiceProviders(app)
                    composerModelOptions(manager.getEnabledConfigs(), manager.presets)
                }.getOrDefault(emptyList())
                avail to list
            }
            systemServices = services
            configuredModels = models
        }
    }
    var installed by remember { mutableStateOf(emptySet<LocalModel>()) }
    var downloading by remember { mutableStateOf<LocalModel?>(null) }
    var percent by remember { mutableIntStateOf(0) }
    var downloadJob by remember { mutableStateOf<Job?>(null) }
    val skydiveProfile by SkydiveAccount.profile.collectAsState()
    val skydivePendingUrl by SkydiveAccount.pendingUrl.collectAsState()
    var skydiveSigningIn by remember { mutableStateOf(false) }
    var skydiveError by remember { mutableStateOf<String?>(null) }
    var skydiveCallbackText by remember { mutableStateOf("") }
    var skydiveLoginJob by remember { mutableStateOf<Job?>(null) }
    var confirmSignOut by remember { mutableStateOf(false) }
    var pendingSkydiveLogin by remember { mutableStateOf<Pair<Boolean, Boolean>?>(null) }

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
                SkydiveAccount.loadProfile(app)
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
            pickingModel -> pickingModel = false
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
    fun copyToClipboard(url: String) {
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        clipboard?.setPrimaryClip(ClipData.newPlainText("Skydive OAuth URL", url))
        Toast.makeText(app, R.string.skydive_link_copied, Toast.LENGTH_SHORT).show()
    }
    fun startSkydiveLogin(switching: Boolean, launchBrowser: Boolean) {
        if (skydiveSigningIn && launchBrowser) {
            SkydiveAccount.cancelPendingLogin()
            skydiveLoginJob?.cancel()
            skydiveSigningIn = false
            skydiveCallbackText = ""
            return
        }
        // Reuse the active PKCE session when the user only wants to copy the current link.
        if (skydiveSigningIn && !launchBrowser) {
            skydivePendingUrl?.let(::copyToClipboard)
            return
        }
        skydiveError = null
        skydiveCallbackText = ""
        skydiveSigningIn = true
        val hostActivity = generateSequence(context) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<Activity>().firstOrNull()
        val successText = app.getString(R.string.skydive_browser_success)
        val cancelText = app.getString(R.string.skydive_browser_cancelled)
        val returnHint = app.getString(R.string.skydive_browser_return)
        skydiveLoginJob = scope.launch {
            try {
                SkydiveAccount.login(
                    context = app,
                    activity = hostActivity,
                    switching = switching,
                    launchBrowser = launchBrowser,
                    titleSuccess = successText,
                    titleCancelled = cancelText,
                    returnHint = returnHint,
                    onLinkReady = { url ->
                        if (!launchBrowser) scope.launch(Dispatchers.Main) { copyToClipboard(url) }
                    }
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: SkydiveAccount.LoginError.Cancelled) {
                skydiveError = app.getString(R.string.skydive_error_cancelled)
            } catch (_: SkydiveAccount.LoginError.Timeout) {
                skydiveError = app.getString(R.string.skydive_error_timeout)
            } catch (_: SkydiveAccount.LoginError.BrowserUnavailable) {
                skydiveError = app.getString(R.string.skydive_error_browser)
            } catch (_: SkydiveAccount.LoginError.PortBusy) {
                skydiveError = app.getString(R.string.skydive_error_port_busy)
            } catch (failed: SkydiveAccount.LoginError.ExchangeFailed) {
                skydiveError = app.getString(R.string.skydive_error_exchange, failed.statusCode)
            } catch (_: Exception) {
                skydiveError = app.getString(R.string.skydive_error_connection)
            } finally {
                skydiveSigningIn = false
                skydiveCallbackText = ""
                skydiveLoginJob = null
            }
        }
    }
    fun requestSkydiveLogin(switching: Boolean, launchBrowser: Boolean) {
        if (skydiveSigningIn) startSkydiveLogin(switching, launchBrowser)
        else pendingSkydiveLogin = switching to launchBrowser
    }
    fun submitSkydiveCallback() {
        val accepted = SkydiveAccount.submitManualCallback(skydiveCallbackText)
        if (accepted) {
            skydiveError = null
        } else {
            skydiveError = app.getString(R.string.skydive_error_callback)
        }
    }
    fun reopenSkydiveBrowser() {
        val hostActivity = generateSequence(context) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<Activity>().firstOrNull()
        if (!SkydiveAccount.reopenPendingBrowser(app, hostActivity)) {
            skydiveError = app.getString(R.string.skydive_error_browser)
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            if (skydiveSigningIn) SkydiveAccount.cancelPendingLogin()
        }
    }
    BackHandler(enabled = menu != null || pickingModel, onBack = ::back)
    SubScreenScaffold(title = stringResource(when {
        editor != null -> R.string.voice_api
        menu == VoiceKind.INPUT -> R.string.voice_asr
        menu == VoiceKind.OUTPUT -> R.string.voice_tts
        pickingModel -> R.string.live_models_section
        else -> R.string.speech_models_title
    }), onBack = ::back, actions = {
        if (menu == null && !pickingModel) {
            var info by remember { mutableStateOf(false) }
            IconButton(onClick = { info = true }) {
                Icon(DroidanceIcons.Info, stringResource(R.string.voice_info))
            }
            if (info) DroidanceDialog(
                onDismissRequest = { info = false },
                title = stringResource(R.string.voice_info),
                text = stringResource(R.string.live_modes_comparison),
                confirmLabel = stringResource(R.string.common_confirm),
                onConfirm = { info = false }
            )
        }
    }) { padding ->
        val kind = menu
        val id = editor
        val current = settings
        val services = systemServices
        val scroll = key(kind, id, pickingModel) { rememberScrollState() }
        Column(Modifier.fillMaxSize().padding(padding).imePadding().verticalScroll(scroll)
            .padding(top = 10.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (error != 0) Text(stringResource(error), Modifier.padding(horizontal = 16.dp),
                color = MaterialTheme.colorScheme.error)
            when {
                current == null || services == null -> if (error == 0) LinearProgressIndicator(Modifier.fillMaxWidth())
                pickingModel -> LiveModelPicker(
                    settings = current,
                    configuredModels = configuredModels,
                    skydiveProfile = skydiveProfile,
                    onSelectSkydive = {
                        save(current.copy(mode = LiveMode.SKYDIVE))
                        pickingModel = false
                    },
                    onSelectModel = { option ->
                        save(
                            current.copy(
                                mode = LiveMode.CUSTOM,
                                customProviderId = option.providerId,
                                customModelId = option.modelId
                            )
                        )
                        pickingModel = false
                    },
                    onAddMoreModels = onOpenProviders
                )
                kind == null -> LiveOverview(
                    settings = current,
                    configuredModels = configuredModels,
                    installed = installed,
                    systemServices = services,
                    skydiveProfile = skydiveProfile,
                    skydiveSigningIn = skydiveSigningIn,
                    skydivePendingUrl = skydivePendingUrl,
                    skydiveCallbackText = skydiveCallbackText,
                    skydiveError = skydiveError,
                    onOpenModelPicker = { pickingModel = true },
                    onSignIn = { requestSkydiveLogin(switching = false, launchBrowser = true) },
                    onCopyLoginLink = { requestSkydiveLogin(switching = skydiveProfile != null, launchBrowser = false) },
                    onReopenBrowser = ::reopenSkydiveBrowser,
                    onCallbackTextChange = { skydiveCallbackText = it },
                    onSubmitCallback = ::submitSkydiveCallback,
                    onSwitchAccount = { requestSkydiveLogin(switching = true, launchBrowser = false) },
                    onSelectWorkspace = { workspaceId ->
                        scope.launch(Dispatchers.IO) { SkydiveAccount.selectWorkspace(app, workspaceId) }
                    },
                    onSignOut = { confirmSignOut = true },
                    save = ::save,
                    open = { menu = it }
                )
                id == null -> VoiceServices(current, kind, installed, kind in services, downloading, percent,
                    onDownload = ::download,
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
    val queuedLogin = pendingSkydiveLogin
    if (queuedLogin != null) {
        DroidanceDialog(
            onDismissRequest = { pendingSkydiveLogin = null },
            title = stringResource(R.string.skydive_risk_dialog_title),
            text = stringResource(R.string.skydive_risk_dialog_message),
            confirmLabel = stringResource(R.string.skydive_risk_dialog_continue),
            onConfirm = {
                pendingSkydiveLogin = null
                startSkydiveLogin(switching = queuedLogin.first, launchBrowser = queuedLogin.second)
            },
            dismissLabel = stringResource(R.string.common_cancel)
        )
    }
    if (confirmSignOut) {
        DroidanceDialog(
            onDismissRequest = { confirmSignOut = false },
            title = stringResource(R.string.skydive_sign_out_title),
            text = stringResource(R.string.skydive_sign_out_message),
            confirmLabel = stringResource(R.string.skydive_sign_out),
            onConfirm = {
                confirmSignOut = false
                skydiveError = null
                scope.launch(Dispatchers.IO) { SkydiveAccount.signOut(app) }
            },
            dismissLabel = stringResource(R.string.common_cancel),
            onDismiss = { confirmSignOut = false }
        )
    }
}

@Composable
private fun LiveSectionHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 20.dp)
    )
}

@Composable
private fun LiveModelOptionRow(
    title: String,
    subtitle: String? = null,
    leading: (@Composable () -> Unit)? = null,
    selected: Boolean,
    onClick: () -> Unit
) {
    val accent = MaterialTheme.colorScheme.onSurface
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .heightIn(min = AppDimensions.RowMinHeight)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (leading != null) leading()
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = accent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (selected) {
            Icon(DroidanceIcons.Check, contentDescription = null, modifier = Modifier.size(18.dp), tint = accent)
        }
    }
}

@Composable
private fun LiveModelPicker(
    settings: VoiceSettings,
    configuredModels: List<ComposerModelOption>,
    skydiveProfile: SkydiveAccountProfile?,
    onSelectSkydive: () -> Unit,
    onSelectModel: (ComposerModelOption) -> Unit,
    onAddMoreModels: () -> Unit
) {
    val accent = MaterialTheme.colorScheme.onSurface
    SettingsCardGroup {
        LiveModelOptionRow(
            title = stringResource(R.string.live_mode_skydive),
            subtitle = skydiveProfile?.label?.takeIf { it.isNotBlank() } ?: stringResource(R.string.skydive_experimental_signed_out),
            leading = {
                Icon(
                    DroidanceIcons.Bolt,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = accent
                )
            },
            selected = settings.mode == LiveMode.SKYDIVE,
            onClick = onSelectSkydive
        )
    }

    LiveSectionHeader(stringResource(R.string.live_models_configured))
    SettingsCardGroup {
        val activeMatch = configuredModels.firstOrNull {
            it.providerId == settings.customProviderId && it.modelId == settings.customModelId
        }
        configuredModels.forEachIndexed { index, option ->
            if (index > 0) SettingsInsetDivider()
            val selected = settings.mode == LiveMode.CUSTOM && (
                option == activeMatch || (activeMatch == null && index == 0)
            )
            LiveModelOptionRow(
                title = option.displayName,
                subtitle = option.providerName,
                selected = selected,
                onClick = { onSelectModel(option) }
            )
        }
        if (configuredModels.isNotEmpty()) SettingsInsetDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onAddMoreModels)
                .heightIn(min = AppDimensions.RowMinHeight)
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(DroidanceIcons.Add, contentDescription = null, modifier = Modifier.size(20.dp), tint = accent)
            Text(
                stringResource(R.string.live_add_more_models),
                style = MaterialTheme.typography.bodyLarge,
                color = accent,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Icon(
                DroidanceIcons.ChevronRight,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SkydivePendingLinkPanel(
    callbackText: String,
    onCallbackTextChange: (String) -> Unit,
    onSubmitCallback: () -> Unit,
    onCopyLink: () -> Unit,
    onReopenBrowser: () -> Unit
) {
    SettingsInsetDivider()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = onCopyLink,
                modifier = Modifier.weight(1f).height(38.dp),
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 10.dp)
            ) {
                Text(stringResource(R.string.skydive_copy_link), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            OutlinedButton(
                onClick = onReopenBrowser,
                modifier = Modifier.weight(1f).height(38.dp),
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 10.dp)
            ) {
                Text(stringResource(R.string.skydive_reopen_browser), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = callbackText,
                onValueChange = onCallbackTextChange,
                modifier = Modifier.weight(1f),
                singleLine = true,
                placeholder = {
                    Text(
                        stringResource(R.string.skydive_callback_placeholder),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall
                    )
                },
                shape = RoundedCornerShape(10.dp),
                textStyle = MaterialTheme.typography.bodySmall
            )
            Button(
                onClick = onSubmitCallback,
                enabled = callbackText.isNotBlank(),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.height(50.dp),
                contentPadding = PaddingValues(horizontal = 14.dp)
            ) {
                Text(stringResource(R.string.skydive_verify_callback), maxLines = 1)
            }
        }
    }
}

@Composable
private fun SkydiveSettingsSection(
    settings: VoiceSettings,
    profile: SkydiveAccountProfile?,
    signingIn: Boolean,
    pendingUrl: String?,
    callbackText: String,
    errorText: String?,
    onSignIn: () -> Unit,
    onCopyLoginLink: () -> Unit,
    onReopenBrowser: () -> Unit,
    onCallbackTextChange: (String) -> Unit,
    onSubmitCallback: () -> Unit,
    onSwitchAccount: () -> Unit,
    onSelectWorkspace: (String) -> Unit,
    onSignOut: () -> Unit,
    save: (VoiceSettings) -> Unit
) {
    if (profile == null) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            DroidanceIcons.Person,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            stringResource(R.string.skydive_account_title),
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            stringResource(if (signingIn) R.string.skydive_waiting_browser else R.string.skydive_signed_out),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Text(
                    stringResource(R.string.skydive_disclosure),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(
                    onClick = onSignIn,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (signingIn) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.onSurface,
                        contentColor = if (signingIn) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.surface
                    )
                ) {
                    if (signingIn) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.common_cancel), fontWeight = FontWeight.Medium)
                    } else {
                        Icon(DroidanceIcons.Link, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.skydive_sign_in_browser), fontWeight = FontWeight.Medium)
                    }
                }
                if (pendingUrl == null) {
                    OutlinedButton(
                        onClick = onCopyLoginLink,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(42.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(stringResource(R.string.skydive_copy_link), fontWeight = FontWeight.Medium)
                    }
                }
            }
            if (pendingUrl != null) {
                SkydivePendingLinkPanel(
                    callbackText = callbackText,
                    onCallbackTextChange = onCallbackTextChange,
                    onSubmitCallback = onSubmitCallback,
                    onCopyLink = onCopyLoginLink,
                    onReopenBrowser = onReopenBrowser
                )
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                val initial = profile.label.firstOrNull()?.uppercaseChar()?.toString() ?: "C"
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.onSurface),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        initial,
                        color = MaterialTheme.colorScheme.surface,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            profile.displayName.ifBlank { profile.email.ifBlank { stringResource(R.string.skydive_account_title) } },
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (profile.planType.isNotBlank()) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    profile.planType.uppercase(),
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 0.4.sp,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                    val subtitle = profile.email.takeIf { it.isNotBlank() && profile.displayName.isNotBlank() }
                        ?: profile.workspaceName.ifBlank { profile.accountId.orEmpty().take(16) }
                    if (subtitle.isNotBlank()) {
                        Text(
                            subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF10B981))
                )
            }
            if (profile.workspaces.size > 1) {
                profile.workspaces.forEach { ws ->
                    SettingsInsetDivider(startIndent = 16.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectWorkspace(ws.id) }
                            .heightIn(min = AppDimensions.RowMinHeight)
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(ws.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (ws.role.isNotBlank()) {
                                Text(
                                    ws.role,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        if (ws.id == profile.accountId) {
                            Icon(DroidanceIcons.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
            SettingsInsetDivider()
            SettingsNavItem(
                title = stringResource(R.string.skydive_switch_account),
                value = if (signingIn) stringResource(R.string.skydive_waiting_browser) else profile.workspaceName.ifBlank { null },
                icon = DroidanceIcons.Refresh,
                onClick = onSwitchAccount
            )
            if (pendingUrl != null) {
                SkydivePendingLinkPanel(
                    callbackText = callbackText,
                    onCallbackTextChange = onCallbackTextChange,
                    onSubmitCallback = onSubmitCallback,
                    onCopyLink = onCopyLoginLink,
                    onReopenBrowser = onReopenBrowser
                )
            }
            SettingsInsetDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onSignOut)
                    .heightIn(min = AppDimensions.RowMinHeight)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    stringResource(R.string.skydive_sign_out),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }

    if (!errorText.isNullOrBlank()) {
        Text(
            errorText,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
    }
}

@Composable
private fun LiveOverview(
    settings: VoiceSettings,
    configuredModels: List<ComposerModelOption>,
    installed: Set<LocalModel>,
    systemServices: Set<VoiceKind>,
    skydiveProfile: SkydiveAccountProfile?,
    skydiveSigningIn: Boolean,
    skydivePendingUrl: String?,
    skydiveCallbackText: String,
    skydiveError: String?,
    onOpenModelPicker: () -> Unit,
    onSignIn: () -> Unit,
    onCopyLoginLink: () -> Unit,
    onReopenBrowser: () -> Unit,
    onCallbackTextChange: (String) -> Unit,
    onSubmitCallback: () -> Unit,
    onSwitchAccount: () -> Unit,
    onSelectWorkspace: (String) -> Unit,
    onSignOut: () -> Unit,
    save: (VoiceSettings) -> Unit,
    open: (VoiceKind) -> Unit
) {
    val activeModelLabel = if (settings.mode == LiveMode.SKYDIVE) {
        stringResource(R.string.live_mode_skydive)
    } else {
        configuredModels.firstOrNull {
            it.providerId == settings.customProviderId && it.modelId == settings.customModelId
        }?.displayName
            ?: configuredModels.firstOrNull()?.displayName
            ?: stringResource(R.string.speech_models_none)
    }
    val modelDotColor = if (settings.mode == LiveMode.SKYDIVE) {
        if (skydiveProfile != null) Color(0xFF10B981)
        else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
    } else null

    SettingsCardGroup {
        SettingsNavItem(
            title = stringResource(R.string.live_models_section),
            value = activeModelLabel,
            valueLeadingDotColor = modelDotColor,
            icon = if (settings.mode == LiveMode.SKYDIVE) DroidanceIcons.Bolt else DroidanceIcons.Bot,
            onClick = onOpenModelPicker
        )
    }
    if (settings.mode == LiveMode.SKYDIVE) {
        SettingsCardGroup {
            SkydiveSettingsSection(
                settings = settings,
                profile = skydiveProfile,
                signingIn = skydiveSigningIn,
                pendingUrl = skydivePendingUrl,
                callbackText = skydiveCallbackText,
                errorText = skydiveError,
                onSignIn = onSignIn,
                onCopyLoginLink = onCopyLoginLink,
                onReopenBrowser = onReopenBrowser,
                onCallbackTextChange = onCallbackTextChange,
                onSubmitCallback = onSubmitCallback,
                onSwitchAccount = onSwitchAccount,
                onSelectWorkspace = onSelectWorkspace,
                onSignOut = onSignOut,
                save = save
            )
        }
    }
    LiveSectionHeader(stringResource(R.string.live_voice_section))
    // Shared voice configuration (ASR, TTS, speed, interrupt, reply readout) for all models.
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
                else -> settings.apiLabel(kind, id)
            }
            SettingsNavItem(title = stringResource(if (input) R.string.voice_asr else R.string.voice_tts),
                value = name, icon = ImageVector.vectorResource(if (input) R.drawable.ic_live_mic else R.drawable.ic_live_sound),
                onClick = { open(kind) })
        }
    }
    val isSkydive = settings.mode == LiveMode.SKYDIVE
    val ready = when {
        settings.systemPlayback -> VoiceKind.OUTPUT in systemServices
        else -> settings.playback != null
    }
    val activeSpeed = if (isSkydive) settings.skydiveSystemSpeed else settings.playbackSpeed
    val activeReadReplies = if (isSkydive) settings.skydiveReadReplies else settings.readReplies
    val previewSettings = if (isSkydive) settings.copy(systemSpeed = settings.skydiveSystemSpeed) else settings
    SettingsCardGroup {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.weight(1f)) {
                SpeedControl(activeSpeed) { speed ->
                    save(if (isSkydive) settings.copy(skydiveSystemSpeed = speed) else settings.withSpeed(speed))
                }
            }
            key(previewSettings) {
                PreviewButton(previewSettings.takeIf { ready }, onMissing = { open(VoiceKind.OUTPUT) })
            }
        }
    }
    SettingsCardGroup {
        SettingsSwitchItem(stringResource(R.string.voice_interrupt), checked = settings.allowInterrupt) {
            save(settings.copy(allowInterrupt = !settings.allowInterrupt))
        }
        SettingsInsetDivider()
        SettingsSwitchItem(stringResource(R.string.voice_read_replies), checked = activeReadReplies) {
            if (isSkydive) {
                save(settings.copy(skydiveReadReplies = !settings.skydiveReadReplies))
            } else if (ready || settings.readReplies) {
                save(settings.copy(readReplies = !settings.readReplies))
            } else {
                open(VoiceKind.OUTPUT)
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
                          onSelect: (String) -> Unit, onEdit: (String) -> Unit) {
    val input = kind == VoiceKind.INPUT
    val accent = MaterialTheme.colorScheme.onSurface
    SettingsCardGroup {
        if (input) {
            LocalPackRow(LocalModel.SENSE_VOICE, R.string.voice_local, R.string.voice_offline,
                settings.localModel == LocalModel.SENSE_VOICE, installed, downloading, percent, onDownload) {
                onSelect(LOCAL_VOICE)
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
