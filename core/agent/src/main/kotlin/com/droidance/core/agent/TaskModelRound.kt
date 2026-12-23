// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.agent

import kotlinx.serialization.encodeToString

import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int

import com.droidance.core.agent.event.AgentEventKind
import com.droidance.core.agent.event.ToolCallEventPayload
import com.droidance.core.agent.tools.DeviceToolNames
import com.droidance.core.agent.workspace.TaskExecutionProgress
import com.droidance.core.agent.workspace.TaskRunMemory
import com.droidance.core.agent.workspace.TaskWorkspace
import com.droidance.core.agent.workspace.WorkspaceBrowsingProgress

import com.droidance.core.agent.harness.RepairPurpose
import com.droidance.core.agent.context.ContextCheckpointDecision
import com.droidance.core.agent.context.DurableContextMessageProjector
import com.droidance.core.agent.context.DurableContextCheckpointCoordinator
import com.droidance.core.agent.event.ToolExecutionStatus
import com.droidance.core.agent.event.DetailAttachmentAddedEventPayload
import com.droidance.core.agent.event.MemoryContextLoadedEventPayload
import com.droidance.core.agent.event.MemoryContextScope
import com.droidance.core.model.llm.DeferredToolUsage
import com.droidance.core.model.llm.ProviderErrorCategory
import com.droidance.core.model.llm.providerHttpException
import com.droidance.core.model.llm.models.ChatMessage
import com.droidance.core.model.llm.models.Role
import com.droidance.core.model.llm.models.ToolCall
import com.droidance.core.model.llm.models.ToolDefinition
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.coroutines.coroutineContext

/** A single provider call may overlap late rendering, but nothing escapes before validation. */
internal suspend fun <T : Any> checkedDecision(checkFrame: (suspend () -> Boolean)?, request: suspend () -> T): T? {
    if (checkFrame == null) return request()
    return coroutineScope {
        val candidate = async { request() }
        if (checkFrame()) candidate.await() else {
            candidate.cancel()
            null
        }
    }
}

internal suspend fun TaskTurnSession.runModelRound(repairPurpose: RepairPurpose): ModelRoundOutcome {
    val roundSetupStartedNs = System.nanoTime()
    val inputs = eventStore.eventsForTurn(durableTurn.scope.turnId)
    val previousReasoningMetadata = inputs.asReversed().asSequence()
        .filter { it.eventKind == AgentEventKind.MODEL_ROUND_COMPLETED }
        .map { Json.decodeFromString<com.droidance.core.agent.event.ModelRoundCompletedEventPayload>(it.payloadJson).finishMetadata }
        .firstOrNull { "reasoning_next_effort" in it }
        .orEmpty()
    reasoningControl.restore(previousReasoningMetadata)
    val latestInput = inputs.lastOrNull { it.eventKind == AgentEventKind.USER_STEER }
    val latestMemory = inputs.lastOrNull { it.eventKind == AgentEventKind.MEMORY_CONTEXT_LOADED }
    val foregroundPackage = evidenceLedger.latestGroundedObservation()?.foregroundPackage?.takeIf(String::isNotBlank)
    val userInputs = inputs.filter { it.eventKind in setOf(AgentEventKind.USER_MESSAGE, AgentEventKind.USER_STEER) }
    val memoryQuery by lazy {
        userInputs.joinToString("\n") { Json.decodeFromString<com.droidance.core.agent.event.UserTextEventPayload>(it.payloadJson).text }
    }
    try {
        if (latestInput != null && latestInput.sequence > maxOf(latestMemory?.sequence ?: 0L, lastMemoryRefreshInput)) {
            lastMemoryRefreshInput = latestInput.sequence
            lastMemoryRefreshPackage = foregroundPackage
            refreshMemoryContext(memoryQuery, foregroundPackage)?.let { payload ->
                eventStore.recordMemoryContextLoaded(durableTurn.scope, payload, latestInput.sequence)
            }
        } else if (foregroundPackage != null && foregroundPackage != lastMemoryRefreshPackage &&
            experienceContextRefreshes < harnessPolicy.memoryContext.experienceRefreshMax) {
            // A newly observed App can match methods its user wording did not. Replacing the
            // memory context resets the provider prefix, so record it only for unseen methods.
            lastMemoryRefreshPackage = foregroundPackage
            val shown = latestMemory?.let { Json.decodeFromString<MemoryContextLoadedEventPayload>(it.payloadJson) }
                ?.items.orEmpty().filter { it.scope == MemoryContextScope.EXPERIENCE }.map { it.ref }.toSet()
            refreshMemoryContext(memoryQuery, foregroundPackage)?.takeIf { payload ->
                payload.items.any { it.scope == MemoryContextScope.EXPERIENCE && it.ref !in shown }
            }?.let { payload ->
                experienceContextRefreshes++
                eventStore.recordMemoryContextLoaded(durableTurn.scope, payload.copy(contextKey = "package:$foregroundPackage"),
                    userInputs.lastOrNull()?.sequence)
            }
        }
    } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
    catch (error: Exception) { debugLogManager.appendEvent("Memory refresh unavailable: ${error.javaClass.simpleName}") }
    val live = onStreamContent is LiveVoiceStream
    val optionalLiveFrame = live && !initialScreenRequired && rounds == 1 &&
        initialScreenFrame?.isNotEmpty() == true && llmRouter.canSendVisionMessages()
    val preparationStartedNs = System.nanoTime()
    val toolCallsMap = mutableMapOf<Int, ToolCallBuilder>()
    var fullContent = ""
    var fullReasoning = ""
    suspend fun prepareModelObservation(): ModelRoundOutcome? {
        if (localKnowledge) return null
        if ((initialScreenRequired || optionalLiveFrame) && rounds == 1 && toolExecutor.pendingScreenshotBase64 == null) {
            // Use the first frame only in its own frozen execution context. Passive live
            // observation must not turn a conversational reply into a device task.
            ensureDurableExecutionBinding(repairPurpose)
            val preparedObservation = initialScreenFrame
                ?.takeIf(ByteArray::isNotEmpty)
                ?.let { frame ->
                    try {
                        toolExecutor.stagePreparedObservation(frame)
                    } catch (cancellation: kotlinx.coroutines.CancellationException) {
                        throw cancellation
                    } catch (error: Exception) {
                        debugLogManager.appendEvent(
                            "prepared initial frame rejected: ${error.message.orEmpty().take(160)}"
                        )
                        null
                    }
                }
            val preparedFrameReady = preparedObservation?.isVerifiedSuccess == true
            if (preparedFrameReady) {
                latestScreenStateForReflector = preparedObservation?.outputText
                groundedTextObservation = preparedObservation?.outputText
                evidenceRecorder.recordObservedState(taskGoal, "observe_screen", checkNotNull(preparedObservation).outputText)
                completionGroundingGate.recordFreshGroundedObservation()
                debugLogManager.appendEvent(
                    if (optionalLiveFrame) "Live preflight frame ready"
                    else "⚡ reused app_takeover preflight frame for the first model round"
                )
            } else if (initialScreenRequired) {
                freshObservationRequired = true
                forceFreshObservationCapture = false
                debugLogManager.appendEvent(
                    "⚡ prepared frame unavailable; initial screen fallback capture armed"
                )
            }
        }
        // 只等待上一动作已安排的观测，不因为“进入下一轮”就主动读取当前屏幕。
        // 新任务的虚拟 display 可能仍显示上一任务的 App；无条件补帧会把旧页面注入当前目标。
        val pendingObservationReady = if (freshObservationRequired && forceFreshObservationCapture) {
            false
        } else {
            toolExecutor.awaitPendingScreenshot(1500)
        }
        if (freshObservationRequired) {
            freshObservationRequired = false
            if (forceFreshObservationCapture) {
                // 坐标协议失败或计划拒绝后，待消费 envelope 可能仍是失败动作之前的画面。
                // 只在这些恢复路径丢弃旧 envelope；普通状态变化优先复用动作后的 settled frame。
                toolExecutor.invalidatePendingObservation()
                forceFreshObservationCapture = false
            }
            if (!pendingObservationReady && toolExecutor.pendingScreenshotBase64 == null) {
                // 人工接管期间界面可能已变化，恢复后必须先取得同一执行空间的新帧。
                try {
                    ensureExecutionStarted(DeviceToolNames.ANDROID_READ)
                    // This is a synthetic observation call, so its durable call/observation
                    // identity must be unique. Reusing a fixed id makes context projection
                    // bind different screenshots to one observation and abort the turn.
                    val autoResult = executeAuxiliaryObservation(
                        ToolCall(
                            id = "auto_refresh_${java.util.UUID.randomUUID()}",
                            name = DeviceToolNames.ANDROID_READ,
                            arguments = """{"op":"screen"}"""
                        )
                    )
                    totalToolCalls += 1
                    lastExecutionDiagnostic = autoResult.diagnosticCode.takeUnless { autoResult.isVerifiedSuccess }
                    executedToolNames.add(DeviceToolNames.ANDROID_READ)
                    if (autoResult.diagnosticCode == "VIRTUAL_SPACE_EMPTY" &&
                        autoResult.executionStatus == ToolExecutionStatus.FAILED) {
                        retainEmptyDisplayObservation(autoResult)
                        return null
                    }
                    val recoveryHandoff = ruleConfigManager.harnessPolicy().humanAssistance.recoveryHandoffs[autoResult.diagnosticCode]
                    if (recoveryHandoff != null) {
                        onManualTakeoverNeeded(fallbackText(recoveryHandoff))
                        if (!isPaused()) return ModelRoundOutcome.Terminal(groundedGuardStop())
                        waitForActiveExecution()
                        currentObservationLease = null
                        toolExecutor.invalidateModelFrameBinding()
                        toolExecutor.invalidatePendingObservation()
                        freshObservationRequired = true
                        forceFreshObservationCapture = true
                        return ModelRoundOutcome.RestartRound
                    }
                    if (looksLikeRootUnavailable(autoResult)) {
                        groundedTextObservation = null
                        channelUnavailableRepeats += 1
                        messages.add(
                            ChatMessage(
                                role = Role.SYSTEM,
                                content = guardText("channel_unavailable_hint") + "\n" + autoResult.outputText.take(800)
                            )
                        )
                        if (channelUnavailableRepeats >= channelUnavailableStopRepeats) {
                            return ModelRoundOutcome.Terminal(TurnResult(
                                hasToolCalls = true,
                                toolNames = executedToolNames.toList(),
                                summary = guardText("channel_unavailable_stop"),
                                evidenceText = evidenceLedger.buildOperatorEvidenceText(),
                                operatorOutput = finalOutput,
                                rounds = rounds - 1,
                                failureReason = TurnFailureReason.CHANNEL_DOWN,
                                terminal = TurnTerminal.SYSTEM_ERROR
                            ))
                        }
                    } else if (autoResult.isVerifiedSuccess) {
                        emptyDisplayObservation = null
                        latestScreenStateForReflector = autoResult.outputText
                        groundedTextObservation = autoResult.outputText
                        evidenceRecorder.recordObservedState(taskGoal, "observe_screen", autoResult.outputText)
                        completionGroundingGate.recordFreshGroundedObservation()
                        // The recovery observation already published a frame. Consume it
                        // in this same round so the next model action is grounded immediately
                        // instead of spending one extra round on the stale-observation guard.
                        toolExecutor.consumePendingObservation()?.let { observation ->
                            currentObservationLease = observation
                            toolExecutor.bindModelFrame(observation)
                        }
                    } else {
                        groundedTextObservation = null
                    }
                } catch (paused: ManualToolPauseException) {
                    waitForActiveExecution()
                    takeManualResumeInstruction()?.let {
                        resetAfterManualResume(it, "manual pause interrupted observation")
                    }
                    freshObservationRequired = true
                    return ModelRoundOutcome.RestartRound
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) { /* Required initial observation is checked below. */ }
            }
            if (currentObservationLease == null && toolExecutor.pendingScreenshotBase64 == null) {
                return ModelRoundOutcome.Terminal(groundedGuardStop())
            }
        } else if (rounds == 1 && toolExecutor.pendingScreenshotBase64 == null) {
            debugLogManager.appendEvent("⚡ first-round auto observe skipped; model chooses entry action")
        }
        return null
    }
    prepareModelObservation()?.let { return it }
    val observationPreparedNs = System.nanoTime()
    val newerObservation = if (localKnowledge) null else toolExecutor.consumePendingObservation()
    if (newerObservation != null) {
        emptyDisplayObservation = null
        currentObservationLease = newerObservation
        completionGroundingGate.recordFreshGroundedObservation()
    }
    val pendingObservation = currentObservationLease
    if (initialScreenRequired && rounds == 1 && pendingObservation == null) {
        return ModelRoundOutcome.Terminal(TurnResult(
            hasToolCalls = totalToolCalls > 0,
            toolNames = executedToolNames.toList(),
            summary = fallbackText("termination_channel_down"),
            evidenceText = evidenceLedger.buildOperatorEvidenceText(),
            operatorOutput = "",
            rounds = 0,
            failureReason = TurnFailureReason.CHANNEL_DOWN,
            terminal = TurnTerminal.SYSTEM_ERROR
        ))
    }
    val pendingScreenshot = pendingObservation?.imageBase64
    val pendingScreenshotMode = pendingObservation?.mode
        ?: com.droidance.core.agent.tools.ObservationModes.NONE
    val pendingFrameScale = pendingObservation?.frameScale ?: 1f
    val pendingFrameSize = pendingObservation?.frameSize
    val pendingPhysicalFrameSize = pendingObservation?.physicalFrameSize
    val pendingFrameOrigin = pendingObservation?.frameOrigin ?: (0 to 0)
    val pendingRotationDegrees = pendingObservation?.rotationDegrees
    if (pendingObservation != null) {
        toolExecutor.bindModelFrame(pendingObservation)
    }
    // Public progress already belongs to durable assistant history. Cumulative
    // source-linked objects below are the working collection; avoid injecting the
    // same narration again as research facts on every decision.
    val reusePostActionObservationThisRound =
        avoidRedundantObservationPromptForNextRound && !reusablePostActionObservation.isNullOrBlank()
    avoidRedundantObservationPromptForNextRound = false
    if (!reusePostActionObservationThisRound) {
        reusablePostActionObservation = null
    } else {
        debugLogManager.appendEvent("⚡ post-action ScreenState attached; prompting model to avoid redundant observation this round")
    }
    val imageEvents = eventStore.eventsForTurn(durableTurn.scope.turnId)
    val finishedForImages = imageEvents.filter { it.eventKind == com.droidance.core.agent.event.AgentEventKind.TOOL_FINISHED }
    val latestFinishedRound = finishedForImages.lastOrNull()?.roundId
    val reviewSourceRefs = CompletionReviewImages.resolve(
        imageEvents, durableTurn.scope.threadId,
        durableTurn.scope.turnId, completionReviewGate.pendingSources())
    val imageResults = finishedForImages.map {
        it to Json.decodeFromString<com.droidance.core.agent.event.ToolFinishedEventPayload>(it.payloadJson).result
    }
    val latestResults = imageResults.filter { it.first.roundId == latestFinishedRound }.map { it.second }
    val recentCaptureBytes = imageResults.asReversed().firstNotNullOfOrNull { (_, result) ->
        result.metrics["capture_largest_observed_bytes"]?.takeIf { it > 0 }
    } ?: 0L
    val scrollImages = if (thresholds.contextCaptureHistoryMaxImages > 0)
        RetainedReviewSources.scrollHistory(imageEvents) else emptyList()
    // Explicit screenshots form the working set; the capture history limits bound resending.
    val collectionCalls = if (thresholds.contextCaptureHistoryMaxImages > 0)
        RetainedReviewSources.collectionCaptureCalls(imageEvents) else emptySet()
    val captureCandidates = imageResults.filter { it.first.roundId != latestFinishedRound && it.first.callId in collectionCalls }
        .flatMap { it.second.batchScreenshots }.map { it.attachment } + scrollImages
    val captureRefs = captureCandidates.mapTo(mutableSetOf()) { it.contentRef }
    val orderedCaptures = if (captureRefs.isEmpty()) emptyList() else imageEvents.filter { it.eventKind == AgentEventKind.DETAIL_ATTACHMENT_ADDED }
        .map { Json.decodeFromString<DetailAttachmentAddedEventPayload>(it.payloadJson) }
        .filter { it.contentRef in captureRefs }
    // The newest batch is always delivered in full. Only fill unused history slots
    // with older pages, which remain addressable through their evidence references.
    val currentCaptures = latestResults.flatMap { it.batchScreenshots }.map { it.attachment }
    val currentRefs = currentCaptures.mapTo(hashSetOf()) { it.contentRef }
    val captureHistory = RetainedReviewSources.captureHistory(
        orderedCaptures.filterNot { it.contentRef in currentRefs },
        (thresholds.contextCaptureHistoryMaxImages - currentRefs.size).coerceAtLeast(0),
        thresholds.contextCaptureHistoryMaxBytes)
    val captureBudgetContext = "<capture_batch_budget>" + com.droidance.core.agent.tools.ScreenBatchCaptureBudget.nextResponseFacts(
        ruleConfigManager.harnessPolicy().screenActionBatch, recentCaptureBytes) + "</capture_batch_budget>" +
        "\n<capture_history>" + captureHistory.facts() + "</capture_history>"
    // A native marked PNG remains available by reference. Coordinates already describe
    // submitted taps. Do not automatically upload another full frame for a missed tap.
    // A retained read is an input to the next accepted model decision, not to the
    // remainder of the task. Retrying a failed model response can still use that read.
    val rejectedImageReadRounds = if (observationReplanContext.protocolRepair) {
        imageEvents.filter {
            it.eventKind == com.droidance.core.agent.event.AgentEventKind.TOOL_CALL_REJECTED
        }.mapTo(hashSetOf()) { it.roundId }
    } else emptySet()
    val lastAcceptedDecision = imageEvents.lastOrNull { event ->
        event.eventKind == com.droidance.core.agent.event.AgentEventKind.MODEL_ROUND_COMPLETED &&
            event.roundId !in rejectedImageReadRounds &&
            Json.decodeFromString<com.droidance.core.agent.event.ModelRoundCompletedEventPayload>(
                event.payloadJson).terminalDiagnosticCode == null
    }?.sequence ?: 0L
    val explicitHistoricalRefs = imageResults
        .filter { (event, result) -> event.sequence > lastAcceptedDecision && result.isVerifiedSuccess }
        .mapNotNull { (_, result) -> result.historicalAttachment }
        .flatMap { image ->
            // Show where the crop came from using the same compact parent view
            // the model used to select it. Keep the original addressable for review.
            val parent = image.sourceContentRef?.let { parentRef ->
                RetainedReviewSources.resolveImage(imageEvents, durableTurn.scope,
                    image.sourceObservationId ?: parentRef)?.takeIf { it.contentRef == parentRef }
            }
            listOfNotNull(parent?.modelContentRef, image.modelContentRef ?: image.contentRef)
        } + reviewSourceRefs.values.distinct().take(reviewImageBatchLimit)
    val captureImages = (captureHistory.images + currentCaptures).distinctBy { it.contentRef }
    // Automatic history uses the retained model representation. An explicit original
    // read replaces that representation, so one source is never attached twice.
    val captureImageRefs = captureImages.filter {
        it.contentRef !in explicitHistoricalRefs && it.modelContentRef !in explicitHistoricalRefs
    }.mapTo(linkedSetOf()) { it.modelContentRef ?: it.contentRef }
    val captureSourceRefs = imageResults.flatMap { (_, result) -> result.batchScreenshots.flatMap {
        listOfNotNull(it.attachment.contentRef, it.attachment.modelContentRef)
    } }.toSet() + scrollImages.flatMap { listOfNotNull(it.contentRef, it.modelContentRef) }
    val requestedHistoricalRefs = captureImageRefs + explicitHistoricalRefs
    val recentHistoricalRead = requestedHistoricalRefs.isNotEmpty()
    val liveRoundContext = roundContext()
    // Explicit image reads must all be budgeted before compaction and provider assembly.
    val historicalImageLimit = thresholds.contextRecentImageLimit
    val userSuppliedImages = imageEvents.any {
        it.eventKind == com.droidance.core.agent.event.AgentEventKind.USER_STEER &&
            Json.decodeFromString<com.droidance.core.agent.event.UserTextEventPayload>(it.payloadJson).attachments.isNotEmpty()
    }
    val streamRequestPlan = llmRouter.planStreamChat(
        messages = messages,
        hasImage = pendingScreenshot != null || recentHistoricalRead || userSuppliedImages
    )
    reasoningControl.fixedEffort = streamRequestPlan.reasoningPreference
    // Only enable native computer tools when the active provider/model explicitly confirms
    // support in the capability catalog; unknown or older models remain on screen_act.
    val screenActionBatchEnabled = llmRouter.supportsNativeComputerTool()
    val canAttachScreenshot = streamRequestPlan.imageIncluded && pendingScreenshot != null
    val runtimeReadableObservation = pendingObservation?.readableText
    val textObservationForRound = PageObservationComposer.composeForModel(
        modelObservations = listOfNotNull(
            groundedTextObservation,
            reusablePostActionObservation.takeIf { reusePostActionObservationThisRound },
            runtimeReadableObservation
        )
    ).takeIf(String::isNotBlank)
    val hasCurrentScreenContext = canAttachScreenshot ||
        reusePostActionObservationThisRound ||
        !textObservationForRound.isNullOrBlank()
    // Register the raw current screen before constructing the request. Its id is visible
    // beside the current frame, while the same reserved detail id is completed after the model
    // responds. A prior screen can therefore never certify a newer terminal screen.
    val detailId = java.util.UUID.randomUUID().toString().replace("-", "").take(8)
    val decisionFrameText = textObservationForRound
        ?: pendingObservation
            ?.takeIf { canAttachScreenshot && !pendingScreenshot.isNullOrBlank() }
            ?.let { observation ->
                "Current Android screen frame: " +
                    "execution_id=${observation.executionId}; " +
                    "backend_session_id=${observation.backendSessionId}; " +
                    "display_id=${observation.displayId}; " +
                    "rotation_degrees=${observation.rotationDegrees}; " +
                    "sequence=${observation.sequence}"
            }
    val decisionFrameBytes = pendingScreenshot
        ?.takeIf { canAttachScreenshot }
        ?.let { pendingObservation?.modelImageBytes ?: decodeModelFrame(it) }
    val decisionFrameSha256 = pendingScreenshot?.takeIf { canAttachScreenshot }?.let {
        pendingObservation?.nativeFrameSha256 ?: (pendingObservation?.nativeImagePng ?: decisionFrameBytes)?.let { bytes ->
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
        }
    }
    val decisionFrameObservation = evidenceRecorder.recordDecisionFrame(
        taskGoal = taskGoal,
        rawText = decisionFrameText,
        screenshotRef = detailId,
        observationId = pendingObservation?.observationId.takeIf { canAttachScreenshot },
        frameHash = decisionFrameSha256,
        executionScope = pendingObservation?.let { "${it.executionId}:${it.backendSessionId}:${it.displayId}" }
    )
    terminalObservationRefVisibleToModel = decisionFrameObservation?.id
    pendingObservation?.let { observation ->
        val decodedFallback by lazy {
            decisionFrameBytes ?: observation.modelImageBytes ?: pendingScreenshot?.let(::decodeModelFrame)
        }
        val fingerprint = observation.nativeVisualFingerprint ?: decodedFallback?.let { bytes ->
            runCatching { toolExecutor.screenVisualFingerprint(bytes) }.getOrNull()
        }
        val changeSignature = observation.nativeChangeSignature
            ?: (observation.nativeImagePng ?: decodedFallback)?.let { bytes ->
                runCatching { toolExecutor.screenChangeSignature(bytes) }.getOrNull()
            }
        observationRecovery.observe(
            sessionIdentity = "${observation.executionId}:${observation.backendSessionId}:${observation.displayId}",
            scope = "${observation.rotationDegrees}:${observation.frameOrigin}:${observation.frameSize}:${observation.frameScale}",
            observationId = decisionFrameObservation?.id ?: observation.observationId,
            fingerprint = fingerprint,
            frameHash = decisionFrameSha256 ?: observation.nativeFrameSha256 ?: decodedFallback?.let { bytes ->
                java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it) }
            },
            changeSignature = changeSignature,
            frameSize = observation.frameSize
        )
    }
    val focusedRecovery = observationReplanContext.active && !observationReplanContext.protocolRepair
    val finalizationRepair = observationReplanContext.protocolRepair &&
        observationReplanContext.candidateToolName in com.droidance.core.agent.tools.ToolCatalog.finalizationToolNames
    val focusedReview = completionReviewContext.active && !observationReplanContext.active
    // Persist the selected source before projecting history and its checkpoint budget.
    // Its first model request must not leave a reference to be backfilled into an
    // already dispatched tool receipt on the following round.
    val currentEvidenceStartedNs = System.nanoTime()
    decisionFrameObservation?.let { observation ->
        persistPendingPostActionEvidence(
            observationId = observation.id,
            frameBytes = pendingObservation?.nativeImagePng?.takeIf { canAttachScreenshot } ?: decisionFrameBytes,
            frameText = decisionFrameText,
            modelImageBytes = decisionFrameBytes.takeIf { pendingObservation?.nativeImagePng != null }
        )
    }
    val currentEvidenceNanos = System.nanoTime() - currentEvidenceStartedNs
    val turnEventsForContext = eventStore.eventsForTurn(durableTurn.scope.turnId)
    pendingObservation?.let { observation ->
        val images = turnEventsForContext.filter { it.eventKind == AgentEventKind.DETAIL_ATTACHMENT_ADDED }
            .map { Json.decodeFromString<com.droidance.core.agent.event.DetailAttachmentAddedEventPayload>(it.payloadJson) }
        images.lastOrNull { it.observationId == observation.observationId && it.sourceContentRef == null }?.let { source ->
            observationRecovery.bindCoordinateSources(observation.observationId, source.contentRef, observation.frameSize, images)
        }
    }
    val titleRequest = conversationTitles.request(turnEventsForContext,
        eligible = repairPurpose == RepairPurpose.NONE && !focusedReview && !focusedRecovery &&
            !observationReplanContext.protocolRepair)
    val taskTitleRequested = taskTitle == null && repairPurpose == RepairPurpose.NONE &&
        !focusedReview && !focusedRecovery && !observationReplanContext.protocolRepair
    val titleContext = titleRequest.context + "\n<task_title_state>" + buildJsonObject {
        put("requested", JsonPrimitive(taskTitleRequested))
        put("current_title", JsonPrimitive(taskTitle))
    } + "</task_title_state>"
    val requestMemoryText = turnEventsForContext.lastOrNull {
        it.eventKind == AgentEventKind.MEMORY_CONTEXT_LOADED
    }?.let { event ->
        val payload = Json.decodeFromString<com.droidance.core.agent.event.MemoryContextLoadedEventPayload>(event.payloadJson)
        com.droidance.core.agent.memory.MemoryContextPromptRenderer.render(payload, harnessPolicy.memoryContext.turnIndexMaxChars)
    }.orEmpty()
    // Route targets and inventory queries come from explicit tool arguments,
    // independently. A label search is not the name of a route target.
    val explicitAppArguments = turnEventsForContext.asReversed().asSequence()
        .filter { it.eventKind == AgentEventKind.TOOL_CALL }
        .map { Json.decodeFromString<ToolCallEventPayload>(it.payloadJson) }
        .filter { it.source == com.droidance.core.agent.event.ToolCallSource.MODEL_REQUESTED &&
            it.name in setOf(DeviceToolNames.ANDROID_ACT, DeviceToolNames.ANDROID_READ) }
        .mapNotNull { call -> runCatching { Json.parseToJsonElement(call.argumentsJson).jsonObject }
            .getOrNull()?.let { call.name to it } }.toList()
    val capabilityTarget = explicitAppArguments.firstOrNull { (name, args) ->
        !(name == DeviceToolNames.ANDROID_READ &&
            (args["op"] as? JsonPrimitive)?.contentOrNull == "apps") &&
            listOf("package_name", "app_name").any {
            !(args[it] as? JsonPrimitive)?.contentOrNull.isNullOrBlank()
        }
    }?.second
    val inventoryTarget = explicitAppArguments.firstOrNull { (name, args) ->
        name == DeviceToolNames.ANDROID_READ &&
            (args["op"] as? JsonPrimitive)?.contentOrNull == "apps" ||
            listOf("package_name", "app_name").any {
                !(args[it] as? JsonPrimitive)?.contentOrNull.isNullOrBlank()
            }
    }?.second
    val inventoryPackageName = (inventoryTarget?.get("package_name") as? JsonPrimitive)?.contentOrNull.orEmpty()
    val inventoryQuery = (inventoryTarget?.get(
        if ((inventoryTarget?.get("op") as? JsonPrimitive)?.contentOrNull == "apps") "query" else "app_name"
    ) as? JsonPrimitive)?.contentOrNull.orEmpty()
    val capabilityPolicyJson = Json.parseToJsonElement(
        ruleConfigManager.readMarkdownSection("device_tools.md", "capability_context_policy")
    ).jsonObject
    val fullCapabilityContextLimit = capabilityPolicyJson.getValue("maxChars").jsonPrimitive.int
        .also { require(it in 1024..32768) }
    val untargetedLiveEntry = live && capabilityTarget == null &&
        inventoryPackageName.isBlank() && inventoryQuery.isBlank()
    val capabilityContextLimit = if (untargetedLiveEntry) {
        (capabilityPolicyJson["liveEntryMaxChars"] as? JsonPrimitive)?.int?.takeIf { it in 1024..fullCapabilityContextLimit }
            ?: fullCapabilityContextLimit
    } else fullCapabilityContextLimit
    val rawCapabilityContext = run {
        try {
            toolExecutor.capabilityContext(
                (capabilityTarget?.get("package_name") as? JsonPrimitive)?.contentOrNull,
                (capabilityTarget?.get("app_name") as? JsonPrimitive)?.contentOrNull,
                inventoryPackageName,
                inventoryQuery,
                capabilityContextLimit,
                memoryQuery.take(256))
        } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (failure: Exception) {
            debugLogManager.appendEvent("Capability context unavailable: ${failure.javaClass.simpleName}")
            "{\"source_kind\":\"local_capability_catalog\",\"status\":\"unavailable\"}"
        }
    }
    // The index is decision context for choosing an entry route. Once delivered unchanged,
    // repeating it every round only grows the request; launch and apps reads resolve names.
    val capabilityContext = if (rawCapabilityContext == previousCapabilityContext) "" else rawCapabilityContext
    previousCapabilityContext = rawCapabilityContext
    val activeWorkspaceContext = workspaceContextReader.activeContext(
        turnEventsForContext, durableTurn.scope, workspaceContextPolicy.maxActiveChars)
    val pendingCompletionFacts = completionReviewGate.candidateTool()?.let { tool ->
        CompletionSubmissionProtocol.currentCandidateFacts(workspaceContextReader, durableTurn.scope, tool)
    }
    modelRecordRepairs = com.droidance.core.agent.event.ModelRecordRepairs.project(
        turnEventsForContext, durableTurn.scope.threadId, durableTurn.scope.turnId)
    val workspaceBrowsingFacts = WorkspaceBrowsingProgress.project(
        turnEventsForContext, durableTurn.scope, workspaceContextPolicy)
    val memory = TaskRunMemory()
    val executionProgressForRound = TaskExecutionProgress.project(
        turnEventsForContext, durableTurn.scope, recoveryPolicy.refreshAfterDiagnostics, memory)
    val imageHash = pendingObservation?.nativeFrameSha256?.takeIf(String::isNotBlank)
        ?: pendingScreenshot?.takeIf { canAttachScreenshot }?.let { imageDigestCache.sha256(it) }.orEmpty()
    val sameViewVisits = memory.visits(imageHash)
    val progressReview = memory.reviewDue(taskExecutionPolicy) || sameViewVisits >= recoveryPolicy.revisitMinAppearances
    val settledHistoryRetainedEarly = !focusedReview && !focusedRecovery && !finalizationRepair &&
        turnEventsForContext.none { it.eventKind == AgentEventKind.CONTEXT_CHECKPOINT }
    // Only an exhausted turn resource budget restricts mutations here. Model-authored
    // plans, reviews and working-record checkpoints never grant execution authority.
    val executionMutationBlock = executionProgressForRound.mutationBlockCode(taskExecutionPolicy)
    val restrictMutations = !takeoverManaged && executionMutationBlock != null
    // Results delivered with report_result are already visible to the user. Naming them in
    // the decision tail keeps the completion from restating them.
    val deliveredResultHeadings = turnEventsForContext.filter { it.eventKind == AgentEventKind.TOOL_FINISHED }
        .mapNotNull { it.callId }.toSet().let { settled ->
            turnEventsForContext.filter { it.eventKind == AgentEventKind.TOOL_CALL && it.callId in settled }
                .map { Json.decodeFromString<ToolCallEventPayload>(it.payloadJson) }
                .filter { it.name == com.droidance.core.agent.tools.ReportResultTool.NAME }
                .mapNotNull { call -> runCatching {
                    (Json.parseToJsonElement(call.argumentsJson).jsonObject["text"] as? JsonPrimitive)?.contentOrNull
                }.getOrNull()?.lineSequence()?.map { it.trim().trimStart('#', ' ') }?.firstOrNull(String::isNotBlank)?.take(120) }
        }
    // Stay on the compact visual tool set once visual interaction is underway and the model has not
    // asked for deferred tool help or hit an unknown-tool/replan boundary, keeping the tool prefix
    // stable across visual rounds so provider prompt caching stays hot.
    val lastCall = turnEventsForContext.lastOrNull { it.eventKind == AgentEventKind.TOOL_CALL }
        ?.let { Json.decodeFromString<ToolCallEventPayload>(it.payloadJson) }
    val unlockedDeferredTools = turnEventsForContext.asSequence()
        .filter { it.eventKind == AgentEventKind.TOOL_CALL }
        .map { Json.decodeFromString<ToolCallEventPayload>(it.payloadJson) }
        .filter { it.name == com.droidance.core.agent.tools.LoadToolsTool.NAME }
        .flatMap { call ->
            runCatching {
                (Json.parseToJsonElement(call.argumentsJson).jsonObject["names"] as? kotlinx.serialization.json.JsonArray)
                    .orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
            }.getOrDefault(emptyList()).asSequence()
        }.toSet()
    val requestedHelp = lastCall?.name == "workspace" &&
        runCatching { Json.parseToJsonElement(lastCall.argumentsJson).jsonObject["op"] }.getOrNull() == JsonPrimitive("help")
    val unknownToolHit = latestResults.any { it.diagnosticCode == "UNKNOWN_TOOL" }
    val basePrimary = Json.decodeFromString<Set<String>>(
        ruleConfigManager.readMarkdownSection("tool_context.md", "visual_tools"))
    val visualWindow = (canAttachScreenshot || live) && !focusedReview &&
        !requestedHelp && !unknownToolHit &&
        ((live && lastCall == null) ||
            (lastCall != null && (lastCall.name in basePrimary ||
                lastCall.name == com.droidance.core.agent.tools.LoadToolsTool.NAME ||
                lastCall.name in unlockedDeferredTools)))
    val toolsForRound = if (visualWindow) {
        val hasEffectKey = turnEventsForContext.any {
            it.eventKind == AgentEventKind.TOOL_CALL && it.payloadJson.contains("effect_key")
        }
        val primary = basePrimary.toMutableSet()
        primary.addAll(unlockedDeferredTools)
        if (hasEffectKey) primary.add("effect_checkpoint")
        if (activeWorkspaceContext?.hasMore == true || activeWorkspaceContext?.taskNotes?.hasMore == true) {
            primary.add("workspace")
        }
        if (tools.any { it.name !in primary && it.name != com.droidance.core.agent.tools.LoadToolsTool.NAME }) {
            primary.add(com.droidance.core.agent.tools.LoadToolsTool.NAME)
        }
        val subset = tools.filter { it.name in primary }.takeIf { s ->
            s.any { it.name == DeviceToolNames.SCREEN_ACT } && s.any { it.name == "done" }
        }
        if (subset != null) {
            val (unlocked, core) = subset.partition { it.name in unlockedDeferredTools }
            val compactedCore = com.droidance.core.agent.tools.VisualToolSchema.compact(
                tools = core,
                takeoverManaged = takeoverManaged,
                // Keep done's schema invariant across visual rounds so creating a plan mid-turn
                // never invalidates the provider KV-cache prefix.
                hasTaskMemo = false,
                hasEffectKey = hasEffectKey,
                slimOptionalOps = com.droidance.core.agent.tools.LoadToolsTool.NAME in primary
            ).associateBy { it.name }
            val fullUnlocked = unlocked.associateBy { it.name }
            subset.map { fullUnlocked[it.name] ?: compactedCore.getValue(it.name) }
        } else tools
    } else tools
    val presentedToolNames = toolsForRound.mapTo(linkedSetOf(), ToolDefinition::name)
    val titleToolsPresented = toolsForRound.any { "task_title" in it.parameters || "conversation_title" in it.parameters }
    val effectiveTitleContext = titleContext.takeIf { titleToolsPresented }.orEmpty()
    val slimVisualTail = visualWindow && !restrictMutations && !finalizationRepair
    val workingState = if (slimVisualTail) {
        memory.renderLedger(imageHash, progressReview).takeIf(String::isNotBlank)
    } else {
        memory.snapshot(imageHash).takeIf {
            it.isNotEmpty() && !focusedReview &&
                (progressReview || !settledHistoryRetainedEarly || memory.hasActionableState(imageHash))
        }?.toString()
    }
    // Reasoning facts accompany the effort hint only when this Turn's frozen tools offer it.
    val reasoningHintsOffered = !slimVisualTail && toolsForRound.any { ReasoningEffortProtocol.ARGUMENT in it.parameters }
    val hasActiveCaptureBudget = currentCaptures.isNotEmpty() || captureHistory.images.isNotEmpty()
    val taskWorkspaceContext = listOfNotNull(
        reasoningControl.context().takeIf { reasoningHintsOffered },
        previousReasoningMetadata.filterKeys { it in setOf("sent_reasoning_effort", "reasoning_fallback_reason", "supported_reasoning_efforts") }
            .takeIf { it.isNotEmpty() && reasoningHintsOffered }?.let { "<previous_reasoning_transport>${Json.encodeToString(it)}</previous_reasoning_transport>" },
        captureBudgetContext.takeIf { !slimVisualTail || hasActiveCaptureBudget },
        deliveredResultHeadings.takeIf { it.isNotEmpty() }?.let { headings ->
            "<delivered_results>" + Json.encodeToString(headings) + "\n" +
                ruleConfigManager.readMarkdownSection("agent_core.md", "delivered_results_context") + "</delivered_results>"
        },
        if (modelRecordRepairs.pending.isNotEmpty()) ruleConfigManager.readMarkdownSection(
            "workspace.md", "record_repair") + "\n" + buildJsonObject {
                put("repair_suggested", JsonPrimitive(modelRecordRepairs.active(modelRecordRepairPolicy.maxRepairRounds)))
                put("rounds_used", JsonPrimitive(modelRecordRepairs.roundsSinceRejection))
                put("max_rounds", JsonPrimitive(modelRecordRepairPolicy.maxRepairRounds))
            }.toString() else null,
        workingRecordInitializationFailure?.takeIf { activeWorkspaceContext == null }?.let {
            "<working_record_initialization>\n$it\n" +
                ruleConfigManager.readMarkdownSection("workspace.md", "initialization_unavailable") +
                "\n</working_record_initialization>"
        },
        pendingCompletionFacts?.let { "<pending_completion_candidate>\n$it\n</pending_completion_candidate>" },
        capabilityContext.takeIf(String::isNotBlank)?.let {
            ruleConfigManager.readMarkdownSection("device_tools.md", "capability_context") +
                "\n<available_capability_index>\n$it\n</available_capability_index>"
        },
        executionProgressForRound.render().takeIf {
            !slimVisualTail || executionProgressForRound.plan != null ||
                executionProgressForRound.planBeforeCorrection.isNotEmpty() || executionProgressForRound.failedMethods.isNotEmpty()
        },
        observationRecovery.failedMethodHistory().takeIf { it.isNotEmpty() }?.let {
            "<failed_delivery_methods>\n$it\n</failed_delivery_methods>"
        },
        observationRecovery.tapRecurrence()?.let {
            "$it\n" + ruleConfigManager.readMarkdownSection("live_recovery.md", "tap_recurrence")
        },
        observationRecovery.scrollFacts()?.let {
            "$it\n" + ruleConfigManager.readMarkdownSection("live_recovery.md", "scroll")
        },
        observationRecovery.navigationFacts().takeIf { it.isNotEmpty() }?.let {
            "<navigation_repetition>\n$it\n" +
                ruleConfigManager.readMarkdownSection("observation_recovery.md", "navigation_facts") +
                "\n</navigation_repetition>"
        },
        if (!slimVisualTail && (progressReview || executionProgressForRound.reviewDue(taskExecutionPolicy)))
            ruleConfigManager.readMarkdownSection("workspace.md", "execution_review_advisory") else null,
        if (workspaceBrowsingFacts.reviewDue(workspaceContextPolicy) && (progressReview || observationRecovery.scrollFacts() != null))
            ruleConfigManager.readMarkdownSection("workspace.md", "browsing_review") else null,
        executionMutationBlock?.takeIf { restrictMutations }?.let { code ->
            "<execution_checkpoint>" + buildJsonObject {
                put("code", JsonPrimitive(code))
                put("instruction", JsonPrimitive(ruleConfigManager.readMarkdownSection("workspace.md", "execution_checkpoint")))
            } + "</execution_checkpoint>"
        },
        workspaceBrowsingFacts.takeIf { it.browseCallsSinceRecordChange > 0 || (!slimVisualTail && it.deviceCallsSinceRecordChange > 0) }?.let {
            "<workspace_browsing_facts>\n${it.facts()}\n</workspace_browsing_facts>"
        }).joinToString("\n")
    // Without a checkpoint or a focused projection, every settled call and receipt is already
    // in the request history; the tail then carries only state that history does not hold.
    val settledHistoryRetained = !focusedReview && !focusedRecovery && !finalizationRepair &&
        turnEventsForContext.none { it.eventKind == AgentEventKind.CONTEXT_CHECKPOINT }
    val taskExecutionFacts = if (slimVisualTail && settledHistoryRetained) {
        com.droidance.core.agent.workspace.TaskWorkspace.overview(
            turnEventsForContext, durableTurn.scope, MAX_TASK_NOTE_CHARS
        )
    } else listOf(com.droidance.core.agent.event.TaskExecutionFacts.render(
        turnEventsForContext,
        durableTurn.scope.threadId,
        durableTurn.scope.turnId,
        recentLimit = ruleConfigManager.readMarkdownSection("model_context.md", "recent_tool_feedback_limit")
            .trim().toInt().also { require(it > 0) },
        historyRetained = settledHistoryRetained
    ), com.droidance.core.agent.event.TaskContinuationContext.render(
        turnEventsForContext, durableTurn.scope.threadId, durableTurn.scope.turnId,
        includeModelAuthoredMemo = !observationReplanContext.active || observationReplanContext.protocolRepair,
        historyRetained = settledHistoryRetained
    ), com.droidance.core.agent.workspace.TaskWorkspace.overview(
        turnEventsForContext, durableTurn.scope, MAX_TASK_NOTE_CHARS
    )).filter(String::isNotBlank).joinToString("\n")
    val workspaceContent = activeWorkspaceContext?.takeIf { it.totalChars > 0 || it.taskNotes != null }?.render().orEmpty()
    val modelRoundWorkingMemory = listOfNotNull(taskExecutionFacts, workingState, taskWorkspaceContext, workspaceContent)
        .filter(String::isNotBlank)
        .joinToString("\n")
    if (pendingScreenshot != null && !canAttachScreenshot && !visionUnavailableNotified) {
        visionUnavailableNotified = true
        debugLogManager.appendEvent("vision_off_screenshots_not_sent")
    }
    val systemPrompt = durableTurn.stablePrefix.systemPrompt
    // A pending computer call always needs the current frame, even if its pixels are unchanged.
    val requestImageMode = if (canAttachScreenshot) pendingScreenshotMode
        else com.droidance.core.agent.tools.ObservationModes.NONE
    val deferredToolFacts = buildString {
        if (toolsForRound.size < tools.size && (live || !slimVisualTail || sameViewVisits >= 2 || memory.lastDeviceActionStalled)) {
            append("[deferred_tools=")
            append(tools.filterNot { it.name in presentedToolNames }.joinToString(",") { it.name })
            if (com.droidance.core.agent.tools.LoadToolsTool.NAME in presentedToolNames) {
                append(" (call load_tools to unlock)")
            }
            append("]\n")
        }
    }
    val liveHint = if (live && rounds == 1 && canAttachScreenshot && latestInput == null) {
        coroutineContext[LiveLookahead]?.consume(pendingScreenshot).orEmpty()
    } else ""
    val freshScreenStateForRound = textObservationForRound
    var contextCapacityText = ""
    val taskRequirements = com.droidance.core.agent.event.TaskRequirementPlan.modelContext(
        turnEventsForContext, durableTurn.scope.threadId, durableTurn.scope.turnId
    )
    val reviewSourceIndex = if (completionReviewContext.active || observationReplanContext.active)
        com.droidance.core.agent.event.SessionEvidenceProjector.sourceIndex(
            turnEventsForContext,
            durableTurn.scope.threadId, durableTurn.scope.turnId, limit = 32, includeTextContent = false,
            preferredRefs = completionReviewGate.candidateSourceRefs(), requester = durableTurn.scope
        ).toString() else ""
    // Source projections discard execution history and summaries. Budget their real
    // request below; ordinary decisions retain the durable checkpoint lifecycle.
    var preparedHistory: DurableContextCheckpointCoordinator.History? = null
    val durableContextDecision = if (focusedReview || focusedRecovery) null else runCatching {
        checkpointContext(ContextRoundInput(
            workingMemory = modelRoundWorkingMemory,
            screenState = freshScreenStateForRound,
            hasAttachedImage = canAttachScreenshot,
            requiredImageCount = requestedHistoricalRefs.distinct().size,
            additionalContext = liveRoundContext + liveHint + messages.filter { it.role == Role.SYSTEM }.joinToString("\n") { it.content } +
                requestMemoryText + reviewSourceIndex + taskRequirements + effectiveTitleContext,
            systemPrompt = systemPrompt,
            tools = toolsForRound
        ), onHistory = { events, history ->
            // The request was built at turnEventsForContext. Never mix a newer steering
            // message or attachment into just the projected part of that request.
            if (events == turnEventsForContext) preparedHistory = history
        }) { capacity ->
            contextCapacityText = capacity.render()
            debugLogManager.appendEvent(contextCapacityText)
        }
    }.onFailure { error ->
        if (error is kotlinx.coroutines.CancellationException) {
            if (coroutineContext.isActive && isPaused()) {
                waitForActiveExecution()
                takeManualResumeInstruction()?.let {
                    resetAfterManualResume(it, "manual pause interrupted context compaction")
                }
                return ModelRoundOutcome.RestartRound
            }
            throw error
        }
        debugLogManager.appendEvent(
            "context checkpoint failed closed: ${error::class.simpleName}: ${error.message?.take(240)}"
        )
    }.getOrElse { error ->
        val imageInputRejected = error.providerHttpException()?.category in setOf(
            ProviderErrorCategory.IMAGE_UNSUPPORTED,
            ProviderErrorCategory.IMAGE_INPUT_UNAVAILABLE
        )
        if (error is com.droidance.core.agent.context.ContextCompactionUnavailable && !imageInputRejected) {
            val output = fallbackText("termination_context_compaction_failed")
            return ModelRoundOutcome.Terminal(TurnResult(
                hasToolCalls = totalToolCalls > 0,
                toolNames = executedToolNames.toList(),
                summary = output,
                evidenceText = evidenceLedger.buildOperatorEvidenceText(),
                operatorOutput = output,
                rounds = rounds - 1,
                failureReason = TurnFailureReason.CONTEXT_COMPACTION_FAILED,
                terminal = TurnTerminal.NEED_MORE_INFO
            ))
        }
        return ModelRoundOutcome.Terminal(TurnResult(
            hasToolCalls = totalToolCalls > 0,
            toolNames = executedToolNames.toList(),
            summary = if (imageInputRejected) fallbackText("termination_model_image_unavailable") else guardText(
                "context_checkpoint_failed",
                mapOf("error" to error::class.simpleName.orEmpty())
            ),
            evidenceText = evidenceLedger.buildOperatorEvidenceText(),
            operatorOutput = finalOutput,
            rounds = rounds - 1,
            runtimeFailureSummary = fallbackText("termination_model_image_unavailable").takeIf { imageInputRejected },
            failureReason = if (imageInputRejected) TurnFailureReason.MODEL_UNAVAILABLE else TurnFailureReason.RUNTIME_EXCEPTION,
            terminal = TurnTerminal.SYSTEM_ERROR
        ))
    }
    if (durableContextDecision is ContextCheckpointDecision.Unchanged &&
        durableContextDecision.reason == com.droidance.core.agent.context.ContextUnchangedReason.COMPACTION_DEFERRED
    ) {
        debugLogManager.appendEvent("context compaction deferred; original history retained below hard input limit")
    }
    if (durableContextDecision is ContextCheckpointDecision.CheckpointReady) {
        requestHistory.reset()
        // A Responses previous_response_id would otherwise retain the compacted
        // provider-side history. Reset that transport epoch so the next request is
        // rebuilt from the same bounded EventStore projection as generic chat.
        llmRouter.resetResponsesSessionAfterContextCheckpoint()
        debugLogManager.appendEvent(
            "durable context checkpoint committed: " +
                "source=${durableContextDecision.payload.sourceThroughSequence} " +
                "retained=${durableContextDecision.payload.retainedUnits.size} " +
                "dropped=${durableContextDecision.payload.droppedUnits.size}"
        )
    }
    if (durableContextDecision is ContextCheckpointDecision.ContextLimitExceeded) {
        stoppedReplyContextAvailable = false
        debugLogManager.appendEvent(
            "durable context limit exceeded: ${durableContextDecision.reason}"
        )
        return ModelRoundOutcome.Terminal(TurnResult(
            hasToolCalls = totalToolCalls > 0,
            toolNames = executedToolNames.toList(),
            summary = guardText("context_limit_exceeded"),
            evidenceText = evidenceLedger.buildOperatorEvidenceText(),
            operatorOutput = finalOutput,
            rounds = rounds - 1,
            failureReason = TurnFailureReason.MODEL_PROTOCOL_ERROR,
            terminal = TurnTerminal.SYSTEM_ERROR
        ))
    }
    val postCheckpointEvents = if (durableContextDecision is ContextCheckpointDecision.CheckpointReady) {
        eventStore.eventsForTurn(durableTurn.scope.turnId)
    } else {
        turnEventsForContext
    }
    // A committed checkpoint changes the projection boundary, including retained sources.
    val durableProjection = (preparedHistory?.takeUnless { durableContextDecision is ContextCheckpointDecision.CheckpointReady }
        ?: DurableContextCheckpointCoordinator.History(postCheckpointEvents)).projection
    val retainedImagesStartedNs = System.nanoTime()
    val historicalImages = if (durableProjection != null && streamRequestPlan.imageIncluded) {
        withContext(Dispatchers.IO) {
            HistoricalObservationImages(blobStore).load(
                durableProjection, historicalImageLimit, pendingScreenshot,
                requestedHistoricalRefs.filter { ref -> ref !in captureSourceRefs && durableProjection.observations.any {
                    (it.contentRef == ref || it.modelContentRef == ref) &&
                        it.mode == com.droidance.core.agent.context.ObservationProjectionMode.IMAGE
                } }.toSet(), deduplicateCurrentImage = canAttachScreenshot, excludedContentRefs = captureSourceRefs
            )
        }
    } else HistoricalObservationImages.Loaded(emptyMap(), emptyMap())
    val activeLoadedRefs = historicalImages.imageContentRefs.values.toSet() +
        historicalImages.currentImageRefs
    val restoredReviewSources = if (streamRequestPlan.imageIncluded) withContext(Dispatchers.IO) {
        RetainedReviewSources.load(postCheckpointEvents, durableTurn.scope,
            requestedHistoricalRefs.toSet() - activeLoadedRefs, blobStore,
            currentImage = pendingScreenshot.takeIf { canAttachScreenshot })
    } else RetainedReviewSources.Loaded(emptyList(), emptySet(),
        requestedHistoricalRefs.associateWith { "MODEL_IMAGE_UNSUPPORTED" })
    val retainedImagesNanos = System.nanoTime() - retainedImagesStartedNs
    val inputEvents = postCheckpointEvents
    val lastInputBoundary = inputEvents.lastOrNull {
        it.eventKind == com.droidance.core.agent.event.AgentEventKind.MODEL_ROUND_STARTED
    }?.sequence ?: 0L
    val steerEvents = inputEvents.filter { it.eventKind == com.droidance.core.agent.event.AgentEventKind.USER_STEER }
    val representedInputs = durableProjection?.units.orEmpty().flatMap { it.items }
        .filterIsInstance<com.droidance.core.agent.context.UserInputAgentItem>().mapTo(mutableSetOf()) { it.itemId }
    val retainedUserImages = steerEvents.filter { it.eventId in representedInputs }.associate { event ->
        val input = Json.decodeFromString<com.droidance.core.agent.event.UserTextEventPayload>(event.payloadJson)
        event.eventId to input.attachments.map {
            blobStore.readBase64(it.contentRef, 8 * 1024 * 1024)
        }
    }
    val projectedMemoryMessages: List<ChatMessage>
    if (durableProjection != null) {
        // Compact in blocks to avoid invalidating a provider prefix on every new action.
        val block = thresholds.contextReceiptBlockSize
        val olderThrough = finishedForImages.getOrNull((finishedForImages.size / block - 1) * block - 1)?.sequence
        val reasoningByRoundId = if (focusedReview || focusedRecovery || finalizationRepair) {
            emptyMap()
        } else {
            if (visualWindow) DurableContextMessageProjector.reasoningByRoundId(postCheckpointEvents, maxCharsPerRound = 384)
            else DurableContextMessageProjector.reasoningByRoundId(postCheckpointEvents)
        }
        val rawHistory = DurableContextMessageProjector.build(
            projection = durableProjection,
            firstTaskPrompt = stepPrompt,
            imagesByObservationSequence = historicalImages.images,
            imageContentRefsByObservationSequence = historicalImages.imageContentRefs,
            imagesByUserItemId = retainedUserImages,
            reasoningByRoundId = reasoningByRoundId,
            memoryContextText = requestMemoryText,
        )
        val rebuilt = if (focusedReview || finalizationRepair) rawHistory
            else CompactExecutionHistory.project(rawHistory, durableProjection, olderThrough)
        // The durable projector owns memory SYSTEM messages. Keep them request-local;
        // only runtime directives belong to the mutable loop history.
        projectedMemoryMessages = rebuilt.filter { it.role == Role.SYSTEM }
        val runtimeDirectives = messages.filter { it.role == Role.SYSTEM }
        messages.clear()
        messages.addAll(rebuilt.filterNot { it.role == Role.SYSTEM })
        messages.addAll(runtimeDirectives)
        if (historicalImages.failures.isNotEmpty() || historicalImages.requiredFailures.isNotEmpty()) messages.add(ChatMessage(
            role = Role.USER,
            content = "historical_image_load_failures=" + historicalImages.failures.toString() +
                " required_reference_failures=" + historicalImages.requiredFailures.toString()
        ))
        debugLogManager.appendEvent(
            "durable context rebuilt: units=${durableProjection.units.size} " +
                "messages=${rebuilt.size} runtime_directives=${runtimeDirectives.size}"
        )
    } else {
        // Before the first closed round, only the committed memory event is available.
        projectedMemoryMessages = requestMemoryText.takeIf(String::isNotBlank)
            ?.let { text -> listOf(ChatMessage(Role.SYSTEM, text)) }.orEmpty()
    }
    val visualReadMessages = restoredReviewSources.messages + listOfNotNull(
        restoredReviewSources.failures.takeIf { it.isNotEmpty() }?.let { failures -> ChatMessage(Role.USER,
            "required_source_load_failures=$failures. " +
                ruleConfigManager.readMarkdownSection("completion_recovery.md", "source_unavailable"))
        }
    )
    steerEvents.filter { it.eventId !in representedInputs && it.sequence > lastInputBoundary }.forEach { event ->
        val input = Json.decodeFromString<com.droidance.core.agent.event.UserTextEventPayload>(event.payloadJson)
        messages.add(ChatMessage(Role.USER, input.text, imageBase64List = input.attachments.map {
            blobStore.readBase64(it.contentRef, 8 * 1024 * 1024)
        }))
    }
    val modelHistoryForRound = if (focusedReview) completionReviewContext.project(
        originalRequest = taskGoal,
        userSteers = inputEvents
            .filter { it.eventKind == com.droidance.core.agent.event.AgentEventKind.USER_STEER }
            .map { Json.decodeFromString<com.droidance.core.agent.event.UserTextEventPayload>(it.payloadJson).text },
        history = messages,
        instruction = ruleConfigManager.readMarkdownSection("completion_recovery.md", "focused_source_review"),
        priorConversation = additionalContext,
        sourceIndex = reviewSourceIndex,
        taskRequirements = taskRequirements
    ) else if (focusedRecovery) observationReplanContext.project(
        originalRequest = taskGoal,
        userSteers = inputEvents
            .filter { it.eventKind == com.droidance.core.agent.event.AgentEventKind.USER_STEER }
            .map { Json.decodeFromString<com.droidance.core.agent.event.UserTextEventPayload>(it.payloadJson).text },
        history = messages,
        instruction = observationRecoveryDirective?.content
            ?: if (recordRecoveryPending) ruleConfigManager.readMarkdownSection("workspace.md", "record_recovery")
            else observationReplanInstruction(),
        priorConversation = additionalContext,
        sourceIndex = reviewSourceIndex,
        taskRequirements = taskRequirements
    ).let { recoveryHistory ->
        // Method recovery still needs the frozen Skill catalog and environment.
        // Earlier model assertions stay outside this focused source projection.
        listOfNotNull(turnContext.takeIf(String::isNotBlank)?.let { ChatMessage(Role.SYSTEM, it) }) +
            recoveryHistory
    } else if (finalizationRepair) observationReplanContext.project(
        originalRequest = taskGoal, userSteers = emptyList(), history = messages.filterNot { it === observationRecoveryDirective } +
            listOfNotNull(taskRequirements.takeIf(String::isNotBlank)?.let {
                ChatMessage(Role.USER, buildJsonObject { put("model_derived_task_requirements", JsonPrimitive(it)) }.toString())
            }),
        instruction = ruleConfigManager.readMarkdownSection("utility_prompts.md", "protocol_repair")
    ) else if (observationReplanContext.protocolRepair) messages.filterNot { it === observationRecoveryDirective }
    else messages
    // An ordinary call's field repair keeps the cacheable history and appends its exact
    // rejection; only completion repairs withhold earlier completion proposals.
    val fieldRepairFeedback = if (observationReplanContext.protocolRepair && !finalizationRepair)
        observationReplanContext.repairFeedback(ruleConfigManager.readMarkdownSection("utility_prompts.md", "protocol_repair"))
        else null
    val isolatedHistory = focusedReview || focusedRecovery || finalizationRepair
    val cacheableHistory = if (isolatedHistory) {
        requestHistory.reset()
        projectedMemoryMessages + modelHistoryForRound.filterNot { it.historicalImage }
    } else requestHistory.prepare(
        durable = modelHistoryForRound.filter { it.role != Role.SYSTEM && !it.historicalImage },
        directives = modelHistoryForRound.filter { it.role == Role.SYSTEM },
        memory = projectedMemoryMessages.singleOrNull()
    )
    val voicePrefix = liveRoundContext.takeIf { live && it.isNotBlank() }?.let {
        ChatMessage(Role.SYSTEM, it, cacheablePrefix = !isolatedHistory)
    }
    val tapDetail = if (canAttachScreenshot && pendingObservation != null && !focusedReview &&
        !finalizationRepair && currentCaptures.isEmpty() && explicitHistoricalRefs.isEmpty()) {
        latestResults.lastOrNull()?.metrics?.get("tap_detail_sequence")?.let { sequence ->
            toolExecutor.consumeTapDetail(pendingObservation, sequence)
        }
    } else null
    var messagesForLLM = modelContextAssembler.buildMessagesForModel(
        messages = listOfNotNull(voicePrefix) + cacheableHistory.map { it.copy(cacheablePrefix = !isolatedHistory) } +
            modelHistoryForRound.filter { it.historicalImage } + visualReadMessages +
            listOfNotNull(taskRequirements.takeIf(String::isNotBlank)?.let {
                ChatMessage(Role.USER, buildJsonObject { put("model_derived_task_requirements", JsonPrimitive(it)) }.toString())
            }) + listOfNotNull(
            fieldRepairFeedback,
            tapDetail?.let {
                ChatMessage(Role.USER, ruleConfigManager.readMarkdownSection("live_recovery.md", "tap_detail") +
                    "\n[tap_detail ${it.facts}]", imageBase64 = it.imageBase64)
            },
            emptyDisplayObservation?.let { result -> ChatMessage(Role.SYSTEM,
                ruleConfigManager.readMarkdownSection("observation_recovery.md", "empty_display") +
                    "\n" + result.outputText)
            }
        ),
        taskGoal = taskGoal,
        userUpdates = steerEvents.map { Json.decodeFromString<com.droidance.core.agent.event.UserTextEventPayload>(it.payloadJson).text },
        imageBase64 = pendingScreenshot.takeIf { canAttachScreenshot },
        imageBase64List = emptyList(),
        imageMode = requestImageMode,
        frameSize = pendingFrameSize.takeIf { canAttachScreenshot },
        frameOrigin = pendingFrameOrigin.takeIf { canAttachScreenshot } ?: (0 to 0),
        freshScreenState = freshScreenStateForRound.takeUnless { focusedReview },
        taskWorkingMemory = workingState,
        // Ordinary decisions and method recovery retain bounded, source-linked
        // findings without requiring a file write. Candidate review uses originals.
        taskResearchNote = null,
        rawObservationId = decisionFrameObservation?.id,
        taskExecutionFacts = listOf(
            taskExecutionFacts.takeUnless { focusedReview }.orEmpty(),
            liveRoundContext.takeUnless { live }.orEmpty(),
            if (live) "current_time=" + java.time.ZonedDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.MINUTES).toString() else "",
            liveHint,
            deferredToolFacts
        ).filter(String::isNotBlank).joinToString("\n"),
        taskWorkspaceContext = listOf(taskWorkspaceContext, workspaceContent).filter(String::isNotBlank).joinToString("\n"),
        screenUnchanged = false,
        lastTapMarker = pendingObservation?.lastTapMarker?.takeIf { canAttachScreenshot }
    ) + listOfNotNull(effectiveTitleContext.takeIf(String::isNotBlank)?.let { ChatMessage(Role.SYSTEM, it) })
    val schemaParameters = run {
        val budget = durableContextCheckpointCoordinator.requestCapacity(
            activeTurn = durableTurn, systemPrompt = systemPrompt, tools = toolsForRound,
            messages = messagesForLLM, providerContextWindowTokens = llmRouter.currentContextWindowTokens(),
            compressionTriggerPercent = thresholds.contextBudgetPercent,
            recentScreenshotLimit = thresholds.contextRecentImageLimit, maxOutputTokens = modelOutputBudget)
        var actualCapacity = budget.capacity()
        // Include the capacity footer itself; repeated estimation converges once its
        // decimal token counts stop changing length. No request content is truncated.
        do {
            contextCapacityText = actualCapacity.render()
            val next = budget.capacity(contextCapacityText)
            val changed = next != actualCapacity
            actualCapacity = next
        } while (changed)
        debugLogManager.appendEvent(contextCapacityText)
        if (actualCapacity.estimatedInputTokens > actualCapacity.usableInputTokens) {
            stoppedReplyContextAvailable = false
            debugLogManager.appendEvent(if (focusedReview || focusedRecovery)
                "isolated source request exceeds hard input capacity" else "model request exceeds hard input capacity")
            return ModelRoundOutcome.Terminal(TurnResult(
                hasToolCalls = totalToolCalls > 0, toolNames = executedToolNames.toList(),
                summary = guardText("context_limit_exceeded"),
                evidenceText = evidenceLedger.buildOperatorEvidenceText(), operatorOutput = finalOutput,
                rounds = rounds - 1, failureReason = TurnFailureReason.MODEL_PROTOCOL_ERROR,
                terminal = TurnTerminal.SYSTEM_ERROR))
        }
        messagesForLLM = messagesForLLM + ChatMessage(Role.USER, contextCapacityText)
        budget.request.parameters
    }
    val schemaLengths = toolsForRound.mapIndexed { i, tool ->
        tool.description.length + schemaParameters[i].toString().length
    }
    val observationPreparationNanos = observationPreparedNs - preparationStartedNs
    val loadedReviewRefs = activeLoadedRefs + restoredReviewSources.refs
    val deliveredReviewSources = reviewSourceRefs.filterValues { it in loadedReviewRefs }.keys +
        setOfNotNull(decisionFrameObservation?.id.takeIf { decisionFrameBytes != null })
    val prefixFacts = if (isolatedHistory) mapOf(
        "local_prefix_reused" to "false", "local_prefix_reused_messages" to "0",
        "local_prefix_reset_reason" to "isolated_source_projection", "duplicate_directives_removed" to "0"
    ) else requestHistory.preparationFacts()
    val liveFacts = if (live && rounds == 1) mapOf(
        "live_initial_frame_attached" to canAttachScreenshot.toString(),
        "live_hint_used" to liveHint.isNotBlank().toString()
    ) else emptyMap()
    val observationInputMetadata = prefixFacts + liveFacts + mapOf(
        "completion_review_candidate_id" to completionReviewGate.candidateId().orEmpty(),
        "completion_review_result_ids" to completionReviewGate.reviewedResultIds().joinToString(","),
        "completion_review_context" to if (focusedReview) "original_sources" else "execution_history",
        "execution_mutation_block" to executionMutationBlock.orEmpty(),
        "progress_review_due" to progressReview.toString(),
        "working_state_chars" to workingState.orEmpty().length.toString(),
        "same_frame_visits_since_record" to sameViewVisits.toString(),
        "detected_action_cycle" to memory.detectedActionCycle.orEmpty(),
        "device_mutations_allowed" to (!restrictMutations).toString(),
        "source_context_isolated" to (isolatedHistory || restrictMutations).toString(),
        "protocol_repair_active" to observationReplanContext.protocolRepair.toString(),
        "observation_replan_context" to if (focusedRecovery) "original_sources" else "execution_history",
        "capability_context_chars" to capabilityContext.length.toString(),
        // Stable prefix size facts: provider-independent JSON schema text, not provider tokens.
        "system_prompt_chars" to systemPrompt.length.toString(),
        "tool_schema_chars" to (toolsForRound.sumOf { it.name.length } + schemaLengths.sum()).toString(),
        "tool_schema_chars_by_name" to toolsForRound.indices.joinToString(",") { i ->
            toolsForRound[i].name + ":" + schemaLengths[i]
        },
        "capability_context_target" to listOf("package_name", "app_name").mapNotNull { key ->
            (capabilityTarget?.get(key) as? JsonPrimitive)?.contentOrNull
        }.joinToString("|"),
        "inventory_context_package" to inventoryPackageName,
        "inventory_context_query" to inventoryQuery,
        "active_workspace_path" to activeWorkspaceContext?.path.orEmpty(),
        "active_workspace_content_ref" to activeWorkspaceContext?.contentRef.orEmpty(),
        "active_workspace_delivered_chars" to (activeWorkspaceContext?.deliveredChars ?: 0).toString(),
        "active_workspace_has_more" to (activeWorkspaceContext?.hasMore ?: false).toString(),
        "browse_calls_since_record_change" to workspaceBrowsingFacts.browseCallsSinceRecordChange.toString(),
        "device_calls_since_record_change" to workspaceBrowsingFacts.deviceCallsSinceRecordChange.toString(),
        "completion_review_source_ids" to deliveredReviewSources
            .intersect(completionReviewGate.pendingSources()).joinToString(","),
        "assembled_history_text_bytes" to messagesForLLM.sumOf {
            it.content.toByteArray(Charsets.UTF_8).size +
                (it.reasoningContent?.toByteArray(Charsets.UTF_8)?.size ?: 0) +
                it.toolCalls.orEmpty().sumOf { call -> call.arguments.toByteArray(Charsets.UTF_8).size }
        }.toString(),
        "replayed_reasoning_rounds" to messagesForLLM.count { !it.reasoningContent.isNullOrBlank() }.toString(),
        "deferred_tool_count" to (tools.size - toolsForRound.size).toString(),
        "automatic_history_images" to captureHistory.images.size.toString(),
        "feedback_bytes_retained_locally" to latestResults.flatMap { it.actionFeedback }.filterNot {
            it.contentRef in requestedHistoricalRefs
        }.sumOf { it.sizeBytes }.toString(),
        "assembled_image_base64_bytes" to messagesForLLM.sumOf {
            it.imageBase64List.ifEmpty { listOfNotNull(it.imageBase64) }.sumOf(String::length)
        }.toString(),
        "historical_image_sequences" to historicalImages.images.keys.joinToString(","),
        "historical_image_failures" to historicalImages.failures.entries.joinToString(",") { "${it.key}:${it.value}" },
        "historical_required_image_failures" to (historicalImages.requiredFailures + restoredReviewSources.failures).entries.joinToString(",") { "${it.key}:${it.value}" },
        "model_input_prepared_at_ms" to System.currentTimeMillis().toString(),
        "current_observation_id" to decisionFrameObservation?.id.orEmpty(),
        "current_observation_diagnostic" to emptyDisplayObservation?.diagnosticCode.orEmpty(),
        "current_observation_execution" to pendingObservation?.executionId.orEmpty(),
        "current_observation_display" to pendingObservation?.displayId?.toString().orEmpty(),
        "current_observation_captured_elapsed_ms" to pendingObservation?.capturedAtElapsedMs?.toString().orEmpty(),
        "current_frame_produced_at_ms" to pendingObservation?.producedAtMs?.toString().orEmpty(),
        "current_frame_age_ms" to pendingObservation?.producedAtMs?.let {
            (System.currentTimeMillis() - it).coerceAtLeast(0).toString()
        }.orEmpty(),
        "current_observation_age_ms" to pendingObservation?.let {
            (runtimeInfo.elapsedRealtimeMs() - it.capturedAtElapsedMs).toString()
        }.orEmpty(),
        "native_source_sha256" to (pendingObservation?.nativeFrameSha256
            ?: pendingObservation?.nativeImagePng?.let { bytes ->
                java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            }).orEmpty(),
        "current_image_sha256" to pendingScreenshot?.let { encoded ->
            imageDigestCache.sha256(encoded)
        }.orEmpty(),
        "assembled_image_sha256" to messagesForLLM.flatMap {
            it.imageBase64List.ifEmpty { listOfNotNull(it.imageBase64) }
        }.joinToString(",") { encoded ->
            imageDigestCache.sha256(encoded)
        },
        "assembled_image_count" to messagesForLLM.sumOf { it.imageBase64List.ifEmpty { listOfNotNull(it.imageBase64) }.size }.toString()
    ) + run {
        // Disjoint preparation wall-time slices, including metadata digest calculation.
        // Context includes checkpoint/compaction; manual-pause waiting below is excluded.
        val preparationNanos = System.nanoTime() - preparationStartedNs
        mapOf(
            "preparation_history_memory_ms" to ((preparationStartedNs - roundSetupStartedNs) / 1_000_000).toString(),
            "preparation_observation_ms" to (observationPreparationNanos / 1_000_000).toString(),
            "preparation_retained_images_ms" to (retainedImagesNanos / 1_000_000).toString(),
            "preparation_current_evidence_ms" to (currentEvidenceNanos / 1_000_000).toString(),
            "preparation_context_other_ms" to ((preparationNanos - observationPreparationNanos -
                retainedImagesNanos - currentEvidenceNanos).coerceAtLeast(0) / 1_000_000).toString()
        )
    }

    val requestCancellationGeneration = llmRouter.currentCancellationGeneration()
    waitForActiveExecution()
    coroutineContext.ensureActive()
    val manualResumeInstructionBeforeRequest = takeManualResumeInstruction()
    if (manualResumeInstructionBeforeRequest != null) {
        resetAfterManualResume(
            manualResumeInstructionBeforeRequest,
            "manual takeover resumed before request registration; reset loop guards and forcing fresh observation"
        )
        return ModelRoundOutcome.RestartRound
    }
    stateFlow?.value = AgentState.THINKING

    requestMetrics = emptyMap()
    modelRecoveryBudget.start()
    val llmStarted = System.currentTimeMillis()
    var firstEventAt: Long = 0L
    val roundTimeoutMs = modelRecoveryBudget.requestTimeoutMs(RoundTimeoutBudgetPolicy.bound(
        requestedTimeoutMs = RoundTimeoutBudgetPolicy.forOutputBudget(
            baseTimeoutMs = thresholds.llmRoundTimeoutMs,
            baseTokens = thresholds.llmActionMaxOutputTokens,
            requestedTokens = modelOutputBudget
        ),
        taskWallMs = maxDeviceTaskWallMs,
        activeElapsedMs = activeElapsedMs(),
        finalReply = false
    ))
    if (maxDeviceTaskWallMs > 0L && activeElapsedMs() >= maxDeviceTaskWallMs) {
        finalOutput = finalOutput.ifBlank { wallStopMessage(activeElapsedMs()) }
        return ModelRoundOutcome.Terminal(finalReplyProtocolFailure(failureReason = TurnFailureReason.TASK_TIME_LIMIT))
    }
    if (roundTimeoutMs <= 0L) {
        settlePendingDurableRound("LLM_RECOVERY_BUDGET_EXHAUSTED")
        return ModelRoundOutcome.Terminal(modelTimeoutTerminal(""))
    }
    // Record the model-round boundary before the Provider request, but defer backend
    // preparation until the response actually selects a DEVICE_BOUND tool.
    beginDurableRound(repairPurpose)
    if (!isolatedHistory) requestHistory.recordSent(cacheableHistory)
    var reviewRequestCompleted = false
    val streamProgress = OperatorStreamProgress().apply {
        registeredTools = operatorTooling.registeredTools
    }
    try {
        val imageBytes = pendingScreenshot?.takeIf { canAttachScreenshot }?.length ?: 0
        debugLogManager.appendEvent("LLM(operator) call started: hasImage=$canAttachScreenshot, imageBase64Chars=${imageBytes}, msgCount=${messagesForLLM.size}, toolDefs=${toolsForRound.size}")
        // The exact schema text behind tool_schema_chars, once per turn, for prefix reviews.
        if (rounds == 1) debugLogManager.appendEvent("operator tool schemas: " + buildJsonObject {
            toolsForRound.forEachIndexed { i, tool -> put(tool.name, buildJsonObject {
                put("description", JsonPrimitive(tool.description))
                tool.parameters.keys.forEach { name -> put(name, schemaParameters[i].getValue(name)) }
            }) }
        })
        // Keep routine checkpoints on the steady low-effort prefix so provider KV-cache stays hot;
        // elevate to medium only on genuine stalls, revisits, action cycles, or focused recovery.
        val elevateReasoning = when {
            focusedReview -> completionReviewContext.deliveredRounds == 0
            focusedRecovery || finalizationRepair -> observationReplanContext.deliveredRounds == 0
            else -> observationRecovery.allowRoutineEscalation(
                observationRecovery.takeReplanRequest() || sameViewVisits >= 2 ||
                    memory.lastDeviceActionStalled || memory.detectedActionCycle != null
            )
        }
        val routineVisual = visualWindow && !progressReview && !restrictMutations &&
            currentCaptures.isEmpty() &&
            modelOutputTruncations == 0 && !memory.lastDeviceActionStalled &&
            previousReasoningMetadata["reasoning_suggestion_status"] !in setOf("accepted", "unchanged")
        val roundEffort = reasoningControl.effortFor(focusedRound = elevateReasoning, routineVisual = routineVisual)
        val effectiveMaxOutputTokens = if (routineVisual && !focusedReview && !focusedRecovery &&
            !finalizationRepair && !elevateReasoning &&
            roundEffort <= com.droidance.core.model.llm.models.ReasoningEffort.LOW
        ) {
            minOf(modelOutputBudget, 2048)
        } else {
            modelOutputBudget
        }
        val lateCheck = pendingObservation?.takeIf { canAttachScreenshot }?.let(toolExecutor::inferenceCheck)
        val pendingRoundId = checkNotNull(roundSession.pending).scope.roundId
        val voice = (onStreamContent as? LiveVoiceStream)?.takeIf {
            !executionStarted && totalToolCalls == 0 && !focusedReview && !focusedRecovery &&
                !finalizationRepair && !restrictMutations && lateCheck == null &&
                (pendingObservation == null || optionalLiveFrame)
        }?.let { LivePhrases(pendingRoundId, it) }
        suspend fun collectResponse() =
            operatorStreamCollector.collect(
                diagnosticScope = checkNotNull(roundSession.pending).scope.let {
                    com.droidance.core.model.llm.ModelDiagnosticScope(it.threadId, it.turnId, it.roundId)
                },
                requestPlan = streamRequestPlan,
                reasoningEffort = roundEffort,
                messages = messagesForLLM,
                tools = toolsForRound,
                systemPrompt = systemPrompt,
                hasImage = messagesForLLM.any { !it.imageBase64.isNullOrBlank() || it.imageBase64List.isNotEmpty() },
                timeoutMs = roundTimeoutMs,
                deadlines = ModelStreamDeadlinePolicy(thresholds.llmFirstEventTimeoutMs,
                    thresholds.llmStreamIdleTimeoutMs, thresholds.llmFirstOutputTimeoutMs),
                cancellationGeneration = requestCancellationGeneration,
                maxOutputTokens = effectiveMaxOutputTokens,
                enableComputerTool = screenActionBatchEnabled && !restrictMutations,
                computerFrameSize = pendingFrameSize,
                isolatedContext = focusedReview || focusedRecovery || finalizationRepair || restrictMutations,
                startedAt = llmStarted,
                onMetrics = { requestMetrics = it },
                // Live previews are separate from committed text and stop at the first tool delta.
                onContent = { delta ->
                    if (voice != null && streamProgress.toolCalls.isEmpty()) voice.append(delta)
                },
                progress = streamProgress
            )
        val usageTail = DeferredToolUsage(kotlinx.coroutines.CoroutineScope(coroutineContext))
        val streamCapture = UserSteerSignal.run(host.userSteerPending) {
            checkedDecision(lateCheck) {
                withContext(usageTail) { collectResponse() }
            }
        }
        if (lateCheck != null) requestMetrics = requestMetrics + ("late_frame_check" to
            if (streamCapture == null) "discarded" else "confirmed")
        if (streamCapture == null) {
            settlePendingDurableRound("STALE_OBSERVATION")
            requestHistory.reset()
            modelRecoveryBudget.reset()
            groundedTextObservation = null
            latestScreenStateForReflector = null
            toolExecutor.invalidateModelFrameBinding()
            currentObservationLease = null
            freshObservationRequired = true
            forceFreshObservationCapture = true
            return ModelRoundOutcome.RestartRound
        }

        reviewRequestCompleted = true
        if (focusedReview) completionReviewContext.recordDeliveredRound()
        if (focusedRecovery || finalizationRepair) observationReplanContext.recordDeliveredRound()
        fullContent = streamCapture.content
        fullReasoning = streamCapture.reasoning
        toolCallsMap.putAll(streamCapture.toolCalls)
        firstEventAt = streamCapture.firstEventAt
        // Keep the task's expanded budget after a successful response.
    } catch (e: TimeoutCancellationException) {
        if ((isPaused() || host.userSteerPending?.value == true) && coroutineContext.isActive) {
            waitForActiveExecution()
            takeManualResumeInstruction()?.let { instruction ->
                settlePendingDurableRound("USER_STEER")
                resetAfterManualResume(instruction, "model timeout arrived during manual control")
                return ModelRoundOutcome.RestartRound
            }
        }
        firstEventAt = streamProgress.firstEventAt
        // No tool executes before this request completes. A truncated stream is
        // transport evidence, never an actionable call or a completion candidate.
        fullContent = ""
        fullReasoning = streamProgress.reasoning
        requestMetrics = requestMetrics + mapOf(
            "discarded_partial_tool_calls" to streamProgress.toolCalls.size.toString(),
            "discarded_partial_content_chars" to streamProgress.content.length.toString()
        )
        if (maxDeviceTaskWallMs > 0 &&
            activeElapsedMs() >= maxDeviceTaskWallMs
        ) {
            settlePendingDurableRound("MAX_DEVICE_TASK_WALL_STOP")
            return ModelRoundOutcome.Terminal(finalReplyProtocolFailure(fullContent, TurnFailureReason.TASK_TIME_LIMIT))
        }
        val firstByteMs = if (firstEventAt > 0) firstEventAt - llmStarted else -1
        val phase = when {
            streamProgress.firstReasoningAt > 0L && streamProgress.firstContentAt == 0L && streamProgress.firstToolAt == 0L -> "provider reasoning without actionable output"
            firstEventAt == 0L -> "no first byte received"
            streamProgress.toolCalls.isEmpty() && streamProgress.content.isBlank() -> "first byte arrived but no content/tool_call followed"
            else -> "partial content received"
        }
        debugLogManager.appendEvent("⚠️ Operator LLM timeout: ${roundTimeoutMs}ms image=$canAttachScreenshot, phase=「$phase」, firstByte=${firstByteMs}ms, discardedToolCalls=${streamProgress.toolCalls.size}, discardedContentLen=${streamProgress.content.length}")
        if (retryModelRequest("LLM_TIMEOUT_RETRY", e)) return ModelRoundOutcome.RestartRound
        settlePendingDurableRound("LLM_TIMEOUT")
        return ModelRoundOutcome.Terminal(modelTimeoutTerminal(fullContent))
    } catch (e: Exception) {
        firstEventAt = streamProgress.firstEventAt
        fullContent = streamProgress.content
        fullReasoning = streamProgress.reasoning
        toolCallsMap.putAll(streamProgress.toolCalls)
        val requestWasInterrupted =
            e is kotlinx.coroutines.CancellationException ||
                llmRouter.wasCancellationRequestedSince(requestCancellationGeneration)
        if (requestWasInterrupted) {
            if (isPaused() && coroutineContext.isActive) waitForActiveExecution()
            val steerInstruction = takeManualResumeInstruction()
            if (steerInstruction != null && coroutineContext.isActive) {
                settlePendingDurableRound("USER_STEER")
        resetAfterManualResume(
                    steerInstruction,
                    "user steer interrupted active model request; restarting with fresh observation"
                )
                return ModelRoundOutcome.RestartRound
            }
            if (e is kotlinx.coroutines.CancellationException) throw e
            throw kotlinx.coroutines.CancellationException("model request cancelled").also {
                it.initCause(e)
            }
        }
        waitForActiveExecution()
        val manualResumeInstruction = takeManualResumeInstruction()
        if (manualResumeInstruction != null) {
            settlePendingDurableRound("MANUAL_RESUME")
        resetAfterManualResume(
                manualResumeInstruction,
                "manual takeover resumed after model response ended; reset loop guards and forcing fresh observation"
            )
            return ModelRoundOutcome.RestartRound
        }
        debugLogManager.appendEvent("❌ Operator LLM exception: ${e::class.java.simpleName}: ${e.message?.take(2000)}")
        val transportTimeout = isLlmTransportTimeout(e)
        // 详细打印发往 LLM 的 messages 结构（截短），方便定位 400
        runCatching {
            val structure = messagesForLLM.joinToString(" → ") { m ->
                val tcCount = m.toolCalls?.size ?: 0
                val tcId = if (tcCount > 0) "/tc=${tcCount}" else ""
                val tcrId = if (!m.toolCallId.isNullOrBlank()) "/id=${m.toolCallId!!.take(8)}" else ""
                "${m.role}${tcId}${tcrId}"
            }
            debugLogManager.appendEvent("messages before failure: $structure")
        }
        // No tool executes until collection and normalization finish. A failed stream's
        // fragments are not committed actions, including an almost-complete done call.
        // Discard them before bounded retry, just as for coroutine request timeouts.
        requestMetrics = requestMetrics + mapOf(
            "discarded_partial_tool_calls" to toolCallsMap.size.toString(),
            "discarded_partial_content_chars" to fullContent.length.toString()
        )
        fullContent = ""
        fullReasoning = ""
        toolCallsMap.clear()
        val nothingConsumed = toolCallsMap.isEmpty() && fullContent.isBlank()
        val actionableOutput = toolCallsMap.isNotEmpty() || fullContent.isNotBlank()
        if (transportTimeout && !actionableOutput) {
            if (e is ModelStreamTimeoutException && e.phase == "first_output") {
                settlePendingDurableRound("LLM_NO_ACTIONABLE_OUTPUT")
                return ModelRoundOutcome.Terminal(modelTimeoutTerminal(fullContent))
            }
            if (retryModelRequest("TRANSPORT_TIMEOUT_RETRY", e)) return ModelRoundOutcome.RestartRound
            settlePendingDurableRound("TRANSPORT_TIMEOUT")
            return ModelRoundOutcome.Terminal(modelTimeoutTerminal(fullContent))
        }
        val providerFailure = e.providerHttpException()
        val imageInputRejected = streamRequestPlan.imageIncluded &&
            providerFailure?.category in setOf(
                ProviderErrorCategory.IMAGE_UNSUPPORTED,
                ProviderErrorCategory.IMAGE_INPUT_UNAVAILABLE
            )
        val permanentError = providerFailure?.let { failure ->
            imageInputRejected || failure.category in setOf(
                ProviderErrorCategory.AUTHENTICATION,
                ProviderErrorCategory.PERMISSION_DENIED,
                ProviderErrorCategory.CONTEXT_LIMIT,
                ProviderErrorCategory.REQUEST_REJECTED
            ) || (failure.statusCode in 400..499 &&
                !ModelRoundRetryPolicy.isTransientFailure(failure) &&
                failure.category != ProviderErrorCategory.IMAGE_UNSUPPORTED)
        } == true
        val incomplete = e as? com.droidance.core.model.llm.OpenAIResponsesIncompleteException
        val chatFormat = e as? com.droidance.core.model.llm.ChatCompletionsStreamFormatException
        val failureClass = when {
            incomplete?.outputLimitReached == true || chatFormat?.outputLimitReached == true -> "MODEL_OUTPUT_TRUNCATED"
            incomplete != null || e is com.droidance.core.model.llm.OpenAIResponsesUnterminatedException ||
                chatFormat != null ||
                e is kotlinx.serialization.SerializationException -> "MODEL_RESPONSE_FORMAT"
            providerFailure != null -> "PROVIDER_${providerFailure.category.name}"
            generateSequence(e as Throwable?) { it.cause }.take(8).any { it is java.io.IOException } -> "NETWORK"
            else -> "LOCAL_RUNTIME"
        }
        if (failureClass == "MODEL_OUTPUT_TRUNCATED") modelOutputTruncations++
        val truncationRetriesExhausted = failureClass == "MODEL_OUTPUT_TRUNCATED" &&
            modelOutputTruncations > thresholds.llmOutputTruncationRetries
        if (!truncationRetriesExhausted && ModelRoundRetryPolicy.shouldRetry(
                hasActionableOutput = !nothingConsumed,
                permanentFailure = permanentError || failureClass == "LOCAL_RUNTIME",
                retriesUsed = llmTransientRetries,
                retryLimit = llmTransientRetryLimit
            )
        ) {
            modelOutputBudget = (e as? com.droidance.core.model.llm.OpenAIResponsesIncompleteException)
                ?.expandedOutputBudget(modelOutputBudget, thresholds.llmRetryMaxOutputTokens)
                ?: modelOutputBudget
            if (retryModelRequest("${failureClass}_RETRY", e)) return ModelRoundOutcome.RestartRound
        }
        settlePendingDurableRound("LLM_EXCEPTION")
        return ModelRoundOutcome.Terminal(TurnResult(
            hasToolCalls = totalToolCalls > 0,
            toolNames = executedToolNames.toList(),
            summary = "LLM call failed: ${e.message?.take(800)}",
            runtimeFailureSummary = when {
                imageInputRejected -> fallbackText("termination_model_image_unavailable")
                providerFailure?.category == ProviderErrorCategory.PERMISSION_DENIED ->
                    providerFailure.publicReason?.let { reason ->
                        fallbackText("termination_model_permission_denied_reason", mapOf("reason" to reason))
                    } ?: fallbackText("termination_model_permission_denied")
                else -> fallbackText(modelFailureNoticeKey(e))
            },
            evidenceText = evidenceLedger.buildOperatorEvidenceText(),
            operatorOutput = fullContent,
            rounds = rounds,
            failureReason = TurnFailureReason.MODEL_UNAVAILABLE,
            stopDiagnostic = providerFailure?.let { "PROVIDER_${it.category.name}_HTTP_${it.statusCode}" } ?: failureClass,
            terminal = TurnTerminal.SYSTEM_ERROR
        ))
    }
    // A late Provider response can arrive after the user takes control. Hold every
    // response, including zero-tool completion, until explicit resume or cancellation.
    waitForActiveExecution()
    coroutineContext.ensureActive()
    takeManualResumeInstruction()?.let { instruction ->
        settlePendingDurableRound("USER_CONTEXT_CHANGED")
        resetAfterManualResume(instruction, "User context changed during model request; discarded unexecuted response")
        return ModelRoundOutcome.RestartRound
    }
    if (reviewRequestCompleted && focusedReview) {
        val deliveredSources = deliveredReviewSources.associateWith { source ->
            reviewSourceRefs[source] ?: checkNotNull(decisionFrameBytes).let { bytes ->
                "sha256:" + java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it) }
            }
        }
        completionRejectionCycleGuard.recordReviewedSources(deliveredSources, completionReviewGate.pendingSources())
        completionReviewGate.recordDeliveredSources(deliveredSources)
    }
    return ModelRoundOutcome.Ready(
        ModelRoundOutput(
            response = streamProgress.prepared ?: prepareToolResponse(
                toolCallsMap.values.map { it.snapshot() }, operatorTooling.registeredTools),
            content = fullContent,
            reasoning = fullReasoning,
            decisionFrameBytes = decisionFrameBytes,
            nativeFrameBytes = pendingObservation?.nativeImagePng?.takeIf { canAttachScreenshot },
            sourceObservationId = decisionFrameObservation?.id,
            pendingFrameSize = pendingFrameSize,
            pendingPhysicalFrameSize = pendingPhysicalFrameSize,
            canAttachScreenshot = canAttachScreenshot,
            presentedToolNames = presentedToolNames,
            inputMetadata = observationInputMetadata + requestMetrics + mapOf(
                "runtime_build_version" to runtimeInfo.buildVersion
            ),
            textObservation = textObservationForRound,
            detailId = detailId,
            reusePostActionObservation = reusePostActionObservationThisRound,
            durableRound = checkNotNull(roundSession.pending),
            titleRequest = titleRequest,
            taskTitleRequested = taskTitleRequested,
            mutationsRestricted = restrictMutations
        )
    )
    }
