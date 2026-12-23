// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.ui.screens

import android.Manifest
import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.droidance.R
import com.droidance.ui.connection.connectionMethodLabel
import com.droidance.ui.icons.DroidanceIcons
import com.droidance.ui.mascot.AnimatedMascot
import com.droidance.ui.mascot.MascotFraming
import com.droidance.ui.theme.AppDimensions
import com.droidance.ui.theme.AppIconSize
import com.droidance.ui.theme.AppMotion
import com.droidance.ui.theme.AppShapes
import com.droidance.ui.theme.StatusSuccess
import com.droidance.ui.viewmodel.OnboardingViewModel
import com.droidance.ui.viewmodel.ScanResult

private enum class OnboardingStep(val number: Int) {
    ENVIRONMENT(1),
    MODEL_OR_LIVE(2),
    PERMISSIONS(3)
}

private enum class StepBadgeState {
    ACTIVE,
    DONE,
    UPCOMING,
    LOCKED
}

/**
 * Single-page 3-step onboarding:
 * 1. Execution environment (required)
 * 2. AI model or Live mode (either or both, skippable)
 * 3. Permissions & background settings (skippable)
 */
@Composable
fun OnboardingScreen(
    onComplete: () -> Unit,
    onNavigateToProviders: () -> Unit = {},
    onNavigateToLiveSettings: () -> Unit = {},
    onNavigateToAirPairing: () -> Unit = {},
    viewModel: OnboardingViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val isScanning by viewModel.isScanning.collectAsStateWithLifecycle()
    val scanResult by viewModel.scanResult.collectAsStateWithLifecycle()
    val isComplete by viewModel.isComplete.collectAsStateWithLifecycle()

    var refreshKey by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshKey++
                viewModel.refreshPermissionStatus()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val hasNotifAccess by remember(refreshKey) { derivedStateOf { isNotifListenerEnabled(context) } }
    val hasBatteryExemption by remember(refreshKey) { derivedStateOf { isBatteryOptimizationIgnored(context) } }
    val hasExactAlarm by remember(refreshKey) { derivedStateOf { canScheduleExactAlarms(context) } }
    val runtimePerms = remember { buildRuntimePermissions() }
    val grantedCount by remember(refreshKey) {
        derivedStateOf {
            runtimePerms.count {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            }
        }
    }
    val allRuntimeGranted = grantedCount == runtimePerms.size
    val allStep3Ready = hasBatteryExemption && hasNotifAccess && hasExactAlarm && allRuntimeGranted

    var permissionsRequested by rememberSaveable { mutableStateOf(false) }
    val runtimeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        permissionsRequested = true
        refreshKey++
    }

    var activeStepOrdinal by rememberSaveable { mutableIntStateOf(OnboardingStep.ENVIRONMENT.ordinal) }
    var initializedStep by rememberSaveable { mutableStateOf(false) }
    var previousDeviceReady by rememberSaveable { mutableStateOf(false) }
    var step2Skipped by rememberSaveable { mutableStateOf(false) }

    val activeStep = OnboardingStep.entries[activeStepOrdinal]

    LaunchedEffect(isComplete) {
        if (isComplete) onComplete()
    }

    LaunchedEffect(scanResult?.deviceReady, scanResult?.providerReady, scanResult?.liveReady) {
        val scan = scanResult ?: return@LaunchedEffect
        val step2Ready = scan.providerReady || scan.liveReady
        if (step2Ready) step2Skipped = false
        when {
            !initializedStep -> {
                activeStepOrdinal = when {
                    !scan.deviceReady -> OnboardingStep.ENVIRONMENT.ordinal
                    !step2Ready -> OnboardingStep.MODEL_OR_LIVE.ordinal
                    else -> OnboardingStep.PERMISSIONS.ordinal
                }
                initializedStep = true
            }
            !scan.deviceReady -> {
                activeStepOrdinal = OnboardingStep.ENVIRONMENT.ordinal
            }
            !previousDeviceReady && scan.deviceReady && activeStep == OnboardingStep.ENVIRONMENT -> {
                activeStepOrdinal = if (step2Ready) {
                    OnboardingStep.PERMISSIONS.ordinal
                } else {
                    OnboardingStep.MODEL_OR_LIVE.ordinal
                }
            }
        }
        previousDeviceReady = scan.deviceReady
    }

    val requestOtherPermissions: () -> Unit = {
        // A frozen system component must not crash setup; the row then offers app settings.
        if (permissionsRequested) {
            runCatching {
                context.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:${context.packageName}")
                    )
                )
            }
        } else {
            runCatching {
                val missing = runtimePerms.filter {
                    ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
                }.toTypedArray()
                if (missing.isNotEmpty()) runtimeLauncher.launch(missing)
            }.onFailure {
                permissionsRequested = true
                refreshKey++
            }
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        bottomBar = {
            val scan = scanResult
            if (!isScanning && scan != null) {
                val step2Ready = scan.providerReady || scan.liveReady
                val isCoreReady = scan.deviceReady && step2Ready
                val showSkip = when {
                    !scan.deviceReady -> false
                    activeStep == OnboardingStep.MODEL_OR_LIVE -> !step2Ready
                    activeStep == OnboardingStep.PERMISSIONS ->
                        !hasBatteryExemption || (!allRuntimeGranted && !permissionsRequested)
                    else -> false
                }
                val primaryLabel = when {
                    !scan.deviceReady -> R.string.air_pairing_title
                    activeStep == OnboardingStep.ENVIRONMENT -> R.string.onboarding_continue
                    activeStep == OnboardingStep.MODEL_OR_LIVE ->
                        if (step2Ready) R.string.onboarding_continue else R.string.onboarding_setup_model
                    !hasBatteryExemption -> R.string.onboarding_action_enable_background
                    !allRuntimeGranted && !permissionsRequested -> R.string.onboarding_grant_all
                    else -> R.string.onboarding_start
                }
                val onPrimaryClick: () -> Unit = {
                    when {
                        !scan.deviceReady -> onNavigateToAirPairing()
                        activeStep == OnboardingStep.ENVIRONMENT -> {
                            activeStepOrdinal = OnboardingStep.MODEL_OR_LIVE.ordinal
                        }
                        activeStep == OnboardingStep.MODEL_OR_LIVE -> {
                            if (step2Ready) {
                                activeStepOrdinal = OnboardingStep.PERMISSIONS.ordinal
                            } else {
                                onNavigateToProviders()
                            }
                        }
                        !hasBatteryExemption -> openBackgroundExecutionSettings(context)
                        !allRuntimeGranted && !permissionsRequested -> requestOtherPermissions()
                        else -> viewModel.completeOnboarding()
                    }
                }
                val onSkipClick: () -> Unit = {
                    if (activeStep == OnboardingStep.MODEL_OR_LIVE && !isCoreReady) {
                        step2Skipped = true
                        activeStepOrdinal = OnboardingStep.PERMISSIONS.ordinal
                    } else {
                        viewModel.completeOnboarding()
                    }
                }

                OnboardingBottomBar(
                    showSkip = showSkip,
                    onSkip = onSkipClick,
                    primaryLabel = stringResource(primaryLabel),
                    onPrimaryClick = onPrimaryClick
                )
            }
        }
    ) { contentPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AppDimensions.PageMargin),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 560.dp)
                    .fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Spacer(Modifier.height(16.dp))
                OnboardingHero()
                Spacer(Modifier.height(28.dp))

                if (isScanning || scanResult == null) {
                    OnboardingLoading()
                }

                AnimatedVisibility(
                    visible = !isScanning && scanResult != null,
                    enter = fadeIn(tween(AppMotion.ContentMillis, easing = AppMotion.Settle)) +
                        expandVertically(tween(AppMotion.ContentMillis, easing = AppMotion.Settle))
                ) {
                    scanResult?.let { scan ->
                        Column(Modifier.fillMaxWidth()) {
                            OnboardingSteps(
                                scan = scan,
                                activeStep = activeStep,
                                step2Skipped = step2Skipped,
                                hasBatteryExemption = hasBatteryExemption,
                                hasNotifAccess = hasNotifAccess,
                                hasExactAlarm = hasExactAlarm,
                                grantedCount = grantedCount,
                                totalRuntimePerms = runtimePerms.size,
                                allRuntimeGranted = allRuntimeGranted,
                                allStep3Ready = allStep3Ready,
                                permissionsRequested = permissionsRequested,
                                onSelectStep = { step ->
                                    if (step == OnboardingStep.ENVIRONMENT || scan.deviceReady) {
                                        activeStepOrdinal = step.ordinal
                                    }
                                },
                                onNavigateToAirPairing = onNavigateToAirPairing,
                                onNavigateToProviders = onNavigateToProviders,
                                onNavigateToLiveSettings = onNavigateToLiveSettings,
                                onOpenBackgroundSettings = { openBackgroundExecutionSettings(context) },
                                onOpenNotificationAccess = {
                                    runCatching {
                                        context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                                    }
                                },
                                onOpenExactAlarm = { openExactAlarmSettings(context) },
                                onRequestOtherPermissions = requestOtherPermissions
                            )
                        }
                    }
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun OnboardingBottomBar(
    showSkip: Boolean,
    onSkip: () -> Unit,
    primaryLabel: String,
    onPrimaryClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding(),
        color = MaterialTheme.colorScheme.background,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppDimensions.PageMargin, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            AnimatedVisibility(
                visible = showSkip,
                enter = fadeIn(tween(AppMotion.FeedbackMillis, easing = AppMotion.Settle)) +
                    expandVertically(tween(AppMotion.FeedbackMillis, easing = AppMotion.Settle)),
                exit = fadeOut(tween(AppMotion.FeedbackMillis, easing = AppMotion.Settle)) +
                    shrinkVertically(tween(AppMotion.FeedbackMillis, easing = AppMotion.Settle))
            ) {
                TextButton(
                    onClick = onSkip,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                    modifier = Modifier
                        .padding(bottom = 6.dp)
                        .heightIn(min = 32.dp)
                ) {
                    Text(
                        stringResource(R.string.onboarding_skip_step),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Button(
                onClick = onPrimaryClick,
                modifier = Modifier
                    .widthIn(max = 560.dp)
                    .fillMaxWidth()
                    .heightIn(min = AppDimensions.PrimaryActionMinHeight),
                colors = ButtonDefaults.buttonColors(),
                shape = AppShapes.Card
            ) {
                Text(
                    primaryLabel,
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.titleSmall
                )
            }
        }
    }
}

@Composable
private fun OnboardingHero() {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // The full-body artwork has transparent side margins inside its square canvas.
        Box(
            modifier = Modifier
                .width(76.dp)
                .height(104.dp),
            contentAlignment = Alignment.Center
        ) {
            AnimatedMascot(
                modifier = Modifier.requiredSize(104.dp),
                framing = MascotFraming.FULL
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(
            modifier = Modifier
                .weight(1f)
                .widthIn(max = 360.dp),
            horizontalAlignment = Alignment.Start
        ) {
            Text(
                stringResource(R.string.onboarding_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Start
            )
            Spacer(Modifier.height(6.dp))
            Text(
                stringResource(R.string.onboarding_subtitle_short),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Start
            )
        }
    }
}

@Composable
private fun OnboardingLoading() {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 40.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(18.dp),
            strokeWidth = 2.dp,
            color = MaterialTheme.colorScheme.onBackground
        )
        Spacer(Modifier.width(10.dp))
        Text(
            stringResource(R.string.onboarding_scanning),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.58f)
        )
    }
}

@Composable
private fun OnboardingSteps(
    scan: ScanResult,
    activeStep: OnboardingStep,
    step2Skipped: Boolean,
    hasBatteryExemption: Boolean,
    hasNotifAccess: Boolean,
    hasExactAlarm: Boolean,
    grantedCount: Int,
    totalRuntimePerms: Int,
    allRuntimeGranted: Boolean,
    allStep3Ready: Boolean,
    permissionsRequested: Boolean,
    onSelectStep: (OnboardingStep) -> Unit,
    onNavigateToAirPairing: () -> Unit,
    onNavigateToProviders: () -> Unit,
    onNavigateToLiveSettings: () -> Unit,
    onOpenBackgroundSettings: () -> Unit,
    onOpenNotificationAccess: () -> Unit,
    onOpenExactAlarm: () -> Unit,
    onRequestOtherPermissions: () -> Unit
) {
    val step2Ready = scan.providerReady || scan.liveReady
    val unlocked = scan.deviceReady
    val methodName = stringResource(connectionMethodLabel(scan.connectionMethod))

    // Step 1: Execution environment (required)
    OnboardingStepSection(
        step = OnboardingStep.ENVIRONMENT,
        badgeState = when {
            activeStep == OnboardingStep.ENVIRONMENT -> StepBadgeState.ACTIVE
            scan.deviceReady -> StepBadgeState.DONE
            else -> StepBadgeState.ACTIVE
        },
        title = stringResource(R.string.onboarding_step_env_title),
        guide = stringResource(R.string.onboarding_step_env_guide),
        status = if (scan.deviceReady) methodName else stringResource(R.string.onboarding_tag_required),
        statusDotSuccess = scan.deviceReady,
        expanded = activeStep == OnboardingStep.ENVIRONMENT,
        connectorHighlighted = scan.deviceReady,
        isLast = false,
        enabled = true,
        topConnectorHighlighted = false,
        onHeaderClick = { onSelectStep(OnboardingStep.ENVIRONMENT) }
    ) {
        SettingsCardGroup(modifier = Modifier.fillMaxWidth()) {
            OnboardingStepRow(
                icon = DroidanceIcons.Link,
                label = stringResource(R.string.air_pairing_title),
                value = if (scan.deviceReady) methodName else null,
                done = scan.deviceReady,
                onClick = onNavigateToAirPairing
            )
        }
    }

    // Step 2: Model or Live mode (either or both, skippable)
    OnboardingStepSection(
        step = OnboardingStep.MODEL_OR_LIVE,
        badgeState = when {
            !unlocked -> StepBadgeState.LOCKED
            activeStep == OnboardingStep.MODEL_OR_LIVE -> StepBadgeState.ACTIVE
            step2Ready -> StepBadgeState.DONE
            else -> StepBadgeState.UPCOMING
        },
        title = stringResource(R.string.onboarding_step_model_title),
        guide = stringResource(R.string.onboarding_step_model_guide),
        status = when {
            step2Ready -> stringResource(R.string.onboarding_tag_ready)
            step2Skipped -> stringResource(R.string.onboarding_tag_skipped)
            else -> stringResource(R.string.onboarding_tag_optional)
        },
        statusDotSuccess = false,
        expanded = activeStep == OnboardingStep.MODEL_OR_LIVE && unlocked,
        connectorHighlighted = step2Ready,
        isLast = false,
        enabled = unlocked,
        topConnectorHighlighted = scan.deviceReady,
        onHeaderClick = { onSelectStep(OnboardingStep.MODEL_OR_LIVE) }
    ) {
        SettingsCardGroup(modifier = Modifier.fillMaxWidth()) {
            OnboardingStepRow(
                icon = DroidanceIcons.Bot,
                label = stringResource(R.string.onboarding_setup_model_short),
                done = scan.providerReady,
                onClick = onNavigateToProviders
            )
            SettingsInsetDivider(startIndent = 64.dp, endIndent = 16.dp)
            OnboardingStepRow(
                icon = ImageVector.vectorResource(R.drawable.ic_live_mic),
                label = stringResource(R.string.onboarding_setup_live),
                done = scan.liveReady,
                onClick = onNavigateToLiveSettings
            )
        }
    }

    // Step 3: Permissions & background settings (skippable)
    OnboardingStepSection(
        step = OnboardingStep.PERMISSIONS,
        badgeState = when {
            !unlocked -> StepBadgeState.LOCKED
            activeStep == OnboardingStep.PERMISSIONS -> StepBadgeState.ACTIVE
            allStep3Ready -> StepBadgeState.DONE
            else -> StepBadgeState.UPCOMING
        },
        title = stringResource(R.string.onboarding_step_permissions_title),
        guide = stringResource(R.string.onboarding_step_permissions_guide),
        status = stringResource(
            if (allStep3Ready) R.string.onboarding_tag_done else R.string.onboarding_tag_optional
        ),
        statusDotSuccess = false,
        expanded = activeStep == OnboardingStep.PERMISSIONS && unlocked,
        connectorHighlighted = false,
        isLast = true,
        enabled = unlocked,
        topConnectorHighlighted = step2Ready,
        onHeaderClick = { onSelectStep(OnboardingStep.PERMISSIONS) }
    ) {
        SettingsCardGroup(modifier = Modifier.fillMaxWidth()) {
            OnboardingStepRow(
                icon = DroidanceIcons.Battery,
                label = stringResource(R.string.onboarding_setup_battery_short),
                done = hasBatteryExemption,
                onClick = onOpenBackgroundSettings
            )
            SettingsInsetDivider(startIndent = 64.dp, endIndent = 16.dp)
            OnboardingStepRow(
                icon = DroidanceIcons.Notifications,
                label = stringResource(R.string.onboarding_notification_access),
                done = hasNotifAccess,
                onClick = onOpenNotificationAccess
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                SettingsInsetDivider(startIndent = 64.dp, endIndent = 16.dp)
                OnboardingStepRow(
                    icon = DroidanceIcons.Alarm,
                    label = stringResource(R.string.settings_permission_exact_alarm),
                    done = hasExactAlarm,
                    onClick = onOpenExactAlarm
                )
            }
            SettingsInsetDivider(startIndent = 64.dp, endIndent = 16.dp)
            OnboardingStepRow(
                icon = DroidanceIcons.Sliders,
                label = stringResource(R.string.onboarding_setup_other_short),
                value = "$grantedCount/$totalRuntimePerms",
                done = allRuntimeGranted,
                onClick = onRequestOtherPermissions
            )
        }
        if (permissionsRequested && !allRuntimeGranted) {
            Text(
                stringResource(R.string.onboarding_permissions_settings_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 10.dp)
            )
        }
    }
}

@Composable
private fun OnboardingStepSection(
    step: OnboardingStep,
    badgeState: StepBadgeState,
    title: String,
    guide: String,
    status: String,
    statusDotSuccess: Boolean,
    expanded: Boolean,
    connectorHighlighted: Boolean,
    isLast: Boolean,
    enabled: Boolean,
    topConnectorHighlighted: Boolean,
    onHeaderClick: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val badgeSize = AppDimensions.StepBadgeSize
    val railColor = if (connectorHighlighted) colors.onSurface.copy(alpha = 0.28f) else colors.outlineVariant
    val topRailColor = if (topConnectorHighlighted) {
        colors.onSurface.copy(alpha = 0.28f)
    } else {
        colors.outlineVariant
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind {
                val x = (badgeSize / 2).toPx()
                val centerY = 20.dp.toPx()
                val gap = (badgeSize / 2 + 5.dp).toPx()
                val stroke = 1.dp.toPx()
                if (step != OnboardingStep.ENVIRONMENT) {
                    drawLine(
                        color = topRailColor,
                        start = Offset(x, 0f),
                        end = Offset(x, (centerY - gap).coerceAtLeast(0f)),
                        strokeWidth = stroke
                    )
                }
                if (!isLast) {
                    drawLine(
                        color = railColor,
                        start = Offset(x, centerY + gap),
                        end = Offset(x, size.height),
                        strokeWidth = stroke
                    )
                }
            }
    ) {
        Box(
            modifier = Modifier
                .padding(top = 8.dp)
                .size(badgeSize),
            contentAlignment = Alignment.Center
        ) {
            when (badgeState) {
                StepBadgeState.DONE -> Box(
                    modifier = Modifier
                        .size(badgeSize)
                        .background(colors.onSurface, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        DroidanceIcons.Check,
                        contentDescription = null,
                        tint = colors.surface,
                        modifier = Modifier.size(13.dp)
                    )
                }
                StepBadgeState.ACTIVE -> Box(
                    modifier = Modifier
                        .size(badgeSize)
                        .background(colors.primary, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        step.number.toString(),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onPrimary
                    )
                }
                StepBadgeState.UPCOMING, StepBadgeState.LOCKED -> Box(
                    modifier = Modifier
                        .size(badgeSize)
                        .border(1.dp, colors.outline, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        step.number.toString(),
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant.copy(alpha = if (badgeState == StepBadgeState.LOCKED) 0.5f else 0.9f)
                    )
                }
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .padding(start = 14.dp)
                .alpha(if (enabled) 1f else 0.5f)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(AppShapes.Control)
                    .clickable(enabled = enabled, onClick = onHeaderClick)
                    .heightIn(min = 40.dp)
                    .padding(horizontal = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = if (expanded) FontWeight.SemiBold else FontWeight.Medium,
                    color = colors.onSurface,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.width(8.dp))
                if (statusDotSuccess) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .background(StatusSuccess, CircleShape)
                    )
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    status,
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            AnimatedVisibility(
                visible = expanded,
                enter = fadeIn(tween(AppMotion.ContentMillis, easing = AppMotion.Settle)) +
                    expandVertically(tween(AppMotion.ContentMillis, easing = AppMotion.Settle)),
                exit = fadeOut(tween(AppMotion.FeedbackMillis, easing = AppMotion.Settle)) +
                    shrinkVertically(tween(AppMotion.ContentMillis, easing = AppMotion.Settle))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp)
                ) {
                    Text(
                        guide,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(start = 2.dp, bottom = 10.dp)
                    )
                    content()
                }
            }

            if (!isLast) {
                Spacer(Modifier.height(if (expanded) 22.dp else 14.dp))
            }
        }
    }
}

@Composable
private fun OnboardingStepRow(
    icon: ImageVector,
    label: String,
    done: Boolean,
    value: String? = null,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .heightIn(min = AppDimensions.RowMinHeight)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            modifier = Modifier.size(36.dp),
            shape = AppShapes.Control,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(AppIconSize.Action)
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (!value.isNullOrBlank()) {
            Spacer(Modifier.width(8.dp))
            Text(
                value,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1
            )
        }
        Spacer(Modifier.width(8.dp))
        if (done) {
            Surface(
                modifier = Modifier.size(22.dp),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.09f)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        DroidanceIcons.Check,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(13.dp)
                    )
                }
            }
        } else {
            Icon(
                DroidanceIcons.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                modifier = Modifier.size(AppIconSize.Inline)
            )
        }
    }
}

// ====== 权限检查辅助 ======

private fun isBatteryOptimizationIgnored(context: Context): Boolean =
    context.getSystemService(android.os.PowerManager::class.java)
        .isIgnoringBatteryOptimizations(context.packageName)

private fun openBackgroundExecutionSettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(
                if (isBatteryOptimizationIgnored(context)) Settings.ACTION_APPLICATION_DETAILS_SETTINGS
                else Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:${context.packageName}")
            )
        )
    }
}

private fun canScheduleExactAlarms(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        runCatching {
            context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
        }.getOrDefault(false)

private fun openExactAlarmSettings(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
    runCatching {
        context.startActivity(
            Intent(
                Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                Uri.parse("package:${context.packageName}")
            )
        )
    }
}

private fun isNotifListenerEnabled(context: Context): Boolean = try {
    val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
    nm.isNotificationListenerAccessGranted(
        android.content.ComponentName(context, com.droidance.automation.NotificationWatcher::class.java)
    )
} catch (_: Exception) { false }

private fun buildRuntimePermissions(): List<String> = buildList {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        add(Manifest.permission.READ_MEDIA_IMAGES)
        add(Manifest.permission.READ_MEDIA_VIDEO)
        add(Manifest.permission.READ_MEDIA_AUDIO)
    } else {
        add(Manifest.permission.READ_EXTERNAL_STORAGE)
    }
    add(Manifest.permission.READ_CONTACTS)
    add(Manifest.permission.WRITE_CONTACTS)
    add(Manifest.permission.READ_SMS)
    add(Manifest.permission.SEND_SMS)
    add(Manifest.permission.RECEIVE_SMS)
    add(Manifest.permission.READ_CALL_LOG)
    add(Manifest.permission.WRITE_CALL_LOG)
    add(Manifest.permission.CALL_PHONE)
    add(Manifest.permission.READ_CALENDAR)
    add(Manifest.permission.WRITE_CALENDAR)
}
