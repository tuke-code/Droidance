// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.agent

import com.droidance.core.agent.*

import com.droidance.core.agent.event.ActionDeliveryEvidence
import com.droidance.core.agent.event.GoalProgressEvidence
import com.droidance.core.agent.event.StateTransitionEvidence
import com.droidance.core.agent.event.ToolExecutionResult
import com.droidance.core.agent.tools.ModelCoordinateMapper
import com.droidance.core.agent.tools.ScreenTargetPixels
import com.droidance.core.agent.tools.DeviceToolNames
import com.droidance.core.agent.tools.UnifiedDeviceToolProtocol
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

@Serializable
data class ObservationRecoveryPolicy(
    val attempts: Int,
    val maxFingerprintDistance: Int,
    val historyLimit: Int,
    val scopeHistoryLimit: Int,
    val coordinateTolerance: Int,
    val refreshAfterTools: Set<String>,
    val refreshAfterDiagnostics: Set<String>,
    val actions: Map<String, List<String>>,
    val maxCurrentFrameCrops: Int,
    val observationScopedActions: Set<String>,
    val effectChangeFraction: Double,
    val effectChannelDelta: Int,
    val maxOscillationCycles: Int = 2,
    /** At most this fraction of signature samples may differ for a later frame to show the same state again. */
    val revisitSameFraction: Double = 0.0005,
    /** Appearances of one state, counting its first, before its return is reported. */
    val revisitMinAppearances: Int = 3,
    val dragHistorySize: Int = 4,
    val unchangedDragLimit: Int = 2,
    val stationaryTapLimit: Int = 3,
    val maxTapCycleRejections: Int = 2,
    val unchangedTapTolerance: Int = 0
) {
    fun validate() {
        require(attempts > 0 && historyLimit > 0 && scopeHistoryLimit > 0)
        require(effectChangeFraction > 0.0 && effectChangeFraction < 1.0 && effectChannelDelta in 0..254)
        require(maxCurrentFrameCrops > 0)
        require(maxFingerprintDistance in 0..64 && coordinateTolerance > 0 && maxOscillationCycles > 0)
        require(revisitSameFraction >= 0.0 && revisitSameFraction < effectChangeFraction && revisitMinAppearances >= 2)
        require(stationaryTapLimit in 2..6 && maxTapCycleRejections > 0)
        require(unchangedTapTolerance in 0..coordinateTolerance)
        require(unchangedDragLimit in 2..dragHistorySize && dragHistorySize <= 16)
        require(actions.isNotEmpty() && refreshAfterDiagnostics.isNotEmpty())
        require(observationScopedActions.all { it in actions })
    }
}

/** Blocks exhausted methods, never terminates the task. Similar pixels are not semantic success. */
class ObservationRecovery(
    private val policy: ObservationRecoveryPolicy,
    private val liveOperations: Set<String> = emptySet()
) {
    /** Short-lived evidence only, scoped to one uninterrupted display and turn. */
    private data class LiveReceipt(
        val observation: String,
        val signature: ScreenChangeSignature,
        val prefix: List<JsonObject>
    )

    private var liveReceipt: LiveReceipt? = null
    private data class Attempt(
        val fingerprint: Long,
        val firstObservationId: String,
        val firstArguments: JsonObject,
        var latestObservationId: String,
        var latestArguments: JsonObject,
        var signature: ScreenChangeSignature?,
        var count: Int = 0,
        var tapBefore: ScreenChangeSignature? = null
    )
    private data class PendingAttempt(
        val key: String,
        val observationId: String,
        val fingerprint: Long,
        val observationScoped: Boolean,
        val signature: ScreenChangeSignature?,
        val executions: Int = 1
    )
    private data class StateTransition(
        val fingerprint: Long,
        val observationId: String,
        val incomingActionKeys: Set<String>
    )
    private class VisualState(
        val signature: ScreenChangeSignature,
        val firstObservationId: String,
        var latestObservationId: String,
        var appearances: Int = 1
    )
    private data class Drag(
        val x: Int, val y: Int, val dx: Int, val dy: Int,
        val delivered: Long, val changed: Long, val before: ScreenChangeSignature?
    ) {
        val vertical get() = kotlin.math.abs(dy) >= kotlin.math.abs(dx)
        val distance get() = if (vertical) dy else dx
        val lane get() = if (vertical) x else y
        val origin get() = if (vertical) y else x
        fun covers(other: Drag, tolerance: Int): Boolean {
            if (vertical != other.vertical || distance * other.distance <= 0 ||
                kotlin.math.abs(lane - other.lane) > tolerance ||
                kotlin.math.abs(distance - other.distance) > tolerance) return false
            val overlap = minOf(maxOf(origin, origin + distance), maxOf(other.origin, other.origin + other.distance)) -
                maxOf(minOf(origin, origin + distance), minOf(other.origin, other.origin + other.distance))
            return overlap * 2 >= maxOf(kotlin.math.abs(distance), kotlin.math.abs(other.distance))
        }
    }

    private data class DeadTap(
        var x: Int,
        var y: Int,
        var count: Int,
        var signature: ScreenChangeSignature,
        var firstObservationId: String,
        var latestObservationId: String
    )

    private class ScopeHistory(policy: ObservationRecoveryPolicy) {
        val tapCycle = TapCycleGuard(policy)
        val routeCycle = RouteCycleGuard(policy)
        val scrolls = ScrollHistory(policy.maxOscillationCycles)
        val deadTaps = mutableListOf<DeadTap>()
        val drags = mutableListOf<Drag>()
        val stationarySteps = mutableListOf<List<String>>()
        var escalated = false
        fun stationaryPeriod(): Int? = (1..3).firstOrNull { period ->
            val n = stationarySteps.size
            n >= 2 * period && stationarySteps.takeLast(period) == stationarySteps.subList(n - 2 * period, n - period)
        }
        val attempts = linkedMapOf<String, Attempt>()
        var fingerprint: Long? = null
        var frameHash: String? = null
        var frameSize: Pair<Int, Int>? = null
        var signature: ScreenChangeSignature? = null
        var observationId: String? = null
        var pending: List<PendingAttempt> = emptyList()
        val stateTransitions = mutableListOf<StateTransition>()
        var oscillationCycles: Int = 0
        var oscillationPeriod: Int = 0
        var oscillationActionKeys: Set<String> = emptySet()
        /** Distinct post-action states, most recent last; a fine signature tells states apart. */
        val visualStates = mutableListOf<VisualState>()
        var revisited: VisualState? = null
    }
    private data class ActionKey(val key: String, val arguments: JsonObject, val observationScoped: Boolean)
    private data class FailedMethod(val scope: String?, val action: JsonObject, var count: Int, var diagnostic: String)
    private val failures = mutableListOf<FailedMethod>()
    private val scopes = linkedMapOf<String, ScopeHistory>()
    private var sessionIdentity: String? = null
    private var scope: String? = null
    private val current: ScopeHistory? get() = scopes[scope]
    private var pixels = ScreenTargetPixels(null)
    private var coordinateResolver: ((String, Int, Int) -> com.droidance.core.agent.tools.ModelCoordinateMapper.Point?)? = null

    fun bindCoordinateSources(observationId: String, contentRef: String, frameSize: Pair<Int, Int>?,
        images: List<com.droidance.core.agent.event.DetailAttachmentAddedEventPayload>) {
        pixels = ScreenTargetPixels(frameSize, images)
        coordinateResolver = { ref, x, y ->
            com.droidance.core.agent.tools.RetainedCoordinateResolver.resolve(ref, x, y, observationId, contentRef, images)?.normalized
        }
    }

    private var routineEscalated = false
    private var clearRounds = 0

    /** A stall can span alternating views. A single quiet round does not start a new episode. */
    fun allowRoutineEscalation(requested: Boolean): Boolean {
        if (!requested) {
            if (++clearRounds >= 2) routineEscalated = false
            return false
        }
        clearRounds = 0
        if (routineEscalated) return false
        routineEscalated = true
        return true
    }

    fun reset() {
        routineEscalated = false
        clearRounds = 0
        liveReceipt = null
        pixels = ScreenTargetPixels(null)
        coordinateResolver = null
        sessionIdentity = null
        scope = null
        scopes.clear()
        failures.clear()
    }

    fun observe(
        sessionIdentity: String,
        scope: String,
        observationId: String,
        fingerprint: Long?,
        frameHash: String?,
        changeSignature: ScreenChangeSignature? = null,
        frameSize: Pair<Int, Int>? = null
    ) {
        if (this.sessionIdentity != sessionIdentity) reset()
        pixels = ScreenTargetPixels(frameSize)
        coordinateResolver = null
        this.sessionIdentity = sessionIdentity
        // Different image geometry cannot settle an action on the previous geometry.
        // Preserve settled attempts so inspecting a crop cannot erase them.
        if (this.scope != scope) {
            liveReceipt = null
            current?.stationarySteps?.clear()
            current?.pending = emptyList()
            current?.drags?.clear()
        }
        this.scope = scope
        val history = scopes.remove(scope) ?: ScopeHistory(policy)
        if (scopes.size >= policy.scopeHistoryLimit) scopes.remove(scopes.keys.first())
        scopes[scope] = history
        // Encoded bytes can change for a caret, animation or clock. They identify evidence,
        // but must not erase repeated attempts on the same approximate viewport.
        if (changeSignature == null || history.signature?.changedFraction(changeSignature, policy.effectChannelDelta)
                ?.let { it <= policy.revisitSameFraction } != true) {
            history.stationarySteps.clear()
        }
        // Compare to the original pre-input samples, so gradual changes cannot accumulate
        // into a new view while keeping a stale delivery active.
        liveReceipt?.let { receipt ->
            if (frameHash == null || changeSignature == null || history.frameSize != frameSize ||
                receipt.signature.changedFraction(changeSignature, policy.effectChannelDelta)
                    ?.let { it <= policy.revisitSameFraction } != true ||
                receipt.prefix.any { action ->
                    val x = (action["x"] as? JsonPrimitive)?.intOrNull
                    val y = (action["y"] as? JsonPrimitive)?.intOrNull
                    x != null && y != null && !receipt.signature.unchangedAround(changeSignature,
                        x, y, policy.coordinateTolerance, policy.effectChannelDelta)
                }) liveReceipt = null
        }
        history.frameHash = frameHash
        history.frameSize = frameSize
        history.signature = changeSignature
        history.fingerprint = fingerprint
        history.observationId = observationId
        history.tapCycle.observe(observationId, frameHash, changeSignature)
        recordVisualState(history, observationId, changeSignature)
        // Unknown images cannot establish stagnation.
        if (fingerprint == null || frameHash == null) {
            history.pending = emptyList()
            history.stationarySteps.clear()
            history.drags.clear()
            history.deadTaps.clear()
            return
        }

        val lastTransition = history.stateTransitions.lastOrNull()
        if (lastTransition == null || !isSimilar(lastTransition.fingerprint, fingerprint)) {
            history.stateTransitions.add(StateTransition(
                fingerprint, observationId, history.pending
                    .filter { it.observationId != observationId }
                    .mapTo(mutableSetOf()) { it.key }
            ))
            if (history.stateTransitions.size > policy.historyLimit) {
                history.stateTransitions.removeAt(0)
            }
            val (detectedCycles, detectedPeriod) = detectOscillation(history.stateTransitions)
            history.oscillationCycles = detectedCycles
            history.oscillationPeriod = detectedPeriod
            // Only movements between states inside the detected suffix belong to this
            // cycle. Its first state's incoming action may have arrived from outside it.
            history.oscillationActionKeys = history.stateTransitions
                .takeLast(detectedCycles * detectedPeriod)
                .drop(1)
                .flatMapTo(mutableSetOf()) { it.incomingActionKeys }
        }

        // Compare whole observed batches, never individual keypresses inside one batch.
        // A change in the sampled viewport breaks the sequence. This is advisory only.
        val delivered = history.pending.filter { it.observationId != observationId }
        if (delivered.isNotEmpty()) {
            if (delivered.all { isSimilar(it.fingerprint, fingerprint) &&
                    it.signature?.changedFraction(changeSignature ?: return@all false, policy.effectChannelDelta)
                        ?.let { delta -> delta <= policy.revisitSameFraction } == true }) {
                history.stationarySteps.add(delivered.map { it.key })
                if (history.stationarySteps.size > 6) history.stationarySteps.removeAt(0)
            } else history.stationarySteps.clear()
        }
        if (stationaryTaps < policy.stationaryTapLimit && history.oscillationCycles < policy.maxOscillationCycles)
            history.escalated = false
        val settledKeys = mutableSetOf<String>()
        history.pending.forEach { pending ->
            if (pending.observationId != observationId) {
                history.attempts[pending.key]?.let {
                    // Count similar-view attempts, not failed effects or semantic stagnation. A
                    // material change, such as a digit appearing in a display, is a visible
                    // effect even when the coarse viewport fingerprint stays the same.
                    val similarViewport = java.lang.Long.bitCount(pending.fingerprint xor fingerprint) <= policy.maxFingerprintDistance
                    val visibleEffect = materiallyChanged(pending.signature, changeSignature)
                    val x = (it.latestArguments["x"] as? JsonPrimitive)?.intOrNull
                    val y = (it.latestArguments["y"] as? JsonPrimitive)?.intOrNull
                    val tapUnchanged = it.tapBefore != null && similarViewport && !visibleEffect &&
                        x != null && y != null && changeSignature != null &&
                        pending.signature?.unchangedAround(changeSignature, x, y, policy.coordinateTolerance,
                            policy.effectChannelDelta) == true
                    if (!tapUnchanged) it.tapBefore = null
                    if (tapUnchanged) {
                        val tx = checkNotNull(x)
                        val ty = checkNotNull(y)
                        val sig = checkNotNull(changeSignature)
                        val existing = history.deadTaps.firstOrNull { dead ->
                            kotlin.math.abs(dead.x - tx) <= policy.coordinateTolerance &&
                                kotlin.math.abs(dead.y - ty) <= policy.coordinateTolerance
                        }
                        if (existing != null) {
                            existing.x = tx
                            existing.y = ty
                            existing.count += pending.executions
                            existing.signature = sig
                            existing.latestObservationId = observationId
                        } else {
                            if (history.deadTaps.size >= 8) history.deadTaps.removeAt(0)
                            history.deadTaps.add(DeadTap(tx, ty, pending.executions, sig,
                                pending.observationId, observationId))
                        }
                    }
                    it.count = if (similarViewport && !visibleEffect) it.count + pending.executions else 0
                    it.latestObservationId = observationId
                    it.signature = changeSignature
                    settledKeys += pending.key
                }
            }
        }
        history.pending = emptyList()
        // A dead tap survives edits elsewhere on the same overlay/panel and clears only when its
        // own region changes visually or the whole screen transitions to a different view.
        if (changeSignature == null) {
            history.deadTaps.clear()
        } else {
            history.deadTaps.removeAll { dead ->
                dead.signature.changedFraction(changeSignature, policy.effectChannelDelta)?.let { it >= 0.30 } == true ||
                    dead.signature.unchangedAround(changeSignature, dead.x, dead.y, policy.coordinateTolerance,
                        policy.effectChannelDelta) != true
            }
        }
        // An exhausted method applies to the view it was exhausted on. Once that view changed
        // materially, through another action or by itself, the method is available again.
        history.attempts.forEach { (key, attempt) ->
            if (key in settledKeys || attempt.count == 0) return@forEach
            if (attempt.tapBefore != null) {
                val x = (attempt.latestArguments["x"] as? JsonPrimitive)?.intOrNull
                val y = (attempt.latestArguments["y"] as? JsonPrimitive)?.intOrNull
                if (x == null || y == null || changeSignature == null ||
                    attempt.signature?.unchangedAround(changeSignature, x, y, policy.coordinateTolerance,
                        policy.effectChannelDelta) != true) attempt.tapBefore = null
            }
            if (materiallyChanged(attempt.signature, changeSignature)) {
                attempt.count = 0
                attempt.signature = changeSignature
            }
        }
    }

    /**
     * A frame that shows a state already left once is a return, even when the coarse viewport
     * fingerprint never changed, such as a picker whose values move back and forth. Staying on
     * the current state is not a return; stationary attempts are counted separately.
     */
    private fun recordVisualState(history: ScopeHistory, observationId: String, signature: ScreenChangeSignature?) {
        history.revisited = null
        if (signature == null) return
        fun same(state: VisualState) = state.signature.changedFraction(signature, policy.effectChannelDelta)
            ?.let { it <= policy.revisitSameFraction } == true
        val latest = history.visualStates.lastOrNull()
        if (latest != null && same(latest)) return
        val earlier = history.visualStates.lastOrNull(::same)
        if (earlier == null) {
            history.visualStates.add(VisualState(signature, observationId, observationId))
            if (history.visualStates.size > policy.historyLimit) history.visualStates.removeAt(0)
            return
        }
        earlier.appearances++
        earlier.latestObservationId = observationId
        history.visualStates.remove(earlier)
        history.visualStates.add(earlier)
        if (earlier.appearances >= policy.revisitMinAppearances) history.revisited = earlier
    }

    private fun materiallyChanged(before: ScreenChangeSignature?, after: ScreenChangeSignature?): Boolean {
        if (before == null || after == null) return false
        val fraction = before.changedFraction(after, policy.effectChannelDelta) ?: return false
        return fraction >= policy.effectChangeFraction
    }

    private fun isSimilar(f1: Long, f2: Long): Boolean =
        java.lang.Long.bitCount(f1 xor f2) <= policy.maxFingerprintDistance

    private fun detectOscillation(transitions: List<StateTransition>): Pair<Int, Int> {
        val n = transitions.size
        if (n < 4) return 0 to 0
        for (p in listOf(2, 3)) {
            if (n < p * 2) continue
            val periodElementsDistinct = (0 until p).all { i ->
                (i + 1 until p).all { j ->
                    !isSimilar(transitions[n - 1 - i].fingerprint, transitions[n - 1 - j].fingerprint)
                }
            }
            if (!periodElementsDistinct) continue

            var cycles = 1
            while (n >= (cycles + 1) * p) {
                val matches = (0 until p).all { offset ->
                    isSimilar(transitions[n - 1 - offset].fingerprint, transitions[n - 1 - offset - cycles * p].fingerprint)
                }
                if (matches) {
                    cycles++
                } else {
                    break
                }
            }
            if (cycles >= 2) {
                return cycles to p
            }
        }
        return 0 to 0
    }

    private fun failureActions(tool: String, arguments: String): List<JsonObject> {
        if (tool != DeviceToolNames.SCREEN_ACT) return emptyList()
        val root = runCatching { Json.parseToJsonElement(arguments).jsonObject }.getOrNull() ?: return emptyList()
        if (UnifiedDeviceToolProtocol.operation(tool, arguments) != "batch") return emptyList()
        return (root["actions"] as? JsonArray).orEmpty().mapNotNull { element ->
            val action = element as? JsonObject ?: return@mapNotNull null
            val primitive = com.droidance.core.agent.tools.ScreenActionBatchProtocol.primitive(action) ?: return@mapNotNull null
            val local = try { pixels.point(primitive)?.normalized } catch (_: IllegalArgumentException) { return@mapNotNull null }
                ?: return@mapNotNull primitive
            val ref = (primitive["coordinate_ref"] as? JsonPrimitive)?.content
            val point = if (ref == null) local else coordinateResolver?.invoke(ref, local.x, local.y) ?: return@mapNotNull null
            JsonObject(primitive.filterKeys { it !in setOf("coordinate_ref", "x", "y") } + mapOf(
                "x" to JsonPrimitive(point.x), "y" to JsonPrimitive(point.y)))
        }
    }

    private fun sameFailedMethod(left: JsonObject, right: JsonObject): Boolean {
        val operation = (left["op"] as? JsonPrimitive)?.content ?: return false
        if (left["op"] != right["op"]) return false
        val fields = policy.actions["screen_act:$operation"] ?: return false
        return fields.all { field ->
            val a = (left[field] as? JsonPrimitive)?.intOrNull
            val b = (right[field] as? JsonPrimitive)?.intOrNull
            if (field in setOf("x", "y", "startX", "startY", "endX", "endY") && a != null && b != null)
                kotlin.math.abs(a.toLong() - b.toLong()) <= policy.coordinateTolerance
            else left[field] == right[field]
        }
    }

    private fun drag(action: JsonObject, delivered: Long, changed: Long, before: ScreenChangeSignature?): Drag? {
        if (action["op"] != JsonPrimitive("drag")) return null
        fun coordinate(field: String) = (action[field] as? JsonPrimitive)?.intOrNull?.takeIf { it in 0..1000 }
        val x = coordinate("startX") ?: return null
        val y = coordinate("startY") ?: return null
        return Drag(x, y, (coordinate("endX") ?: return null) - x, (coordinate("endY") ?: return null) - y,
            delivered, changed, before)
    }

    // A changed gesture, even in an otherwise identical view, breaks the stationary run.
    // Do not transfer a failed drag to a different panel or a later visit.
    private fun stalledDrag(tool: String, arguments: String): Drag? {
        val history = current ?: return null
        if (history.fingerprint == null || history.frameHash == null ||
            history.drags.size < policy.unchangedDragLimit) return null
        val frame = history.signature ?: return null
        val proposed = drag(failureActions(tool, arguments).singleOrNull() ?: return null, 0, 0, null) ?: return null
        return proposed.takeIf {
            history.drags.takeLast(policy.unchangedDragLimit).all { prior ->
                prior.changed == 0L && prior.covers(proposed, policy.coordinateTolerance) &&
                    prior.before?.changedFraction(frame, policy.effectChannelDelta)?.let { it <= policy.revisitSameFraction } == true
            }
        }
    }

    private fun recordDrags(actions: List<JsonObject>, result: com.droidance.core.agent.event.ToolExecutionResult) {
        val history = current ?: return
        if (result.executionStatus == com.droidance.core.agent.event.ToolExecutionStatus.NOT_EXECUTED) return
        val single = actions.singleOrNull()
        val delivered = result.metrics["action_1_drag_repeat_delivered"]
        val changed = result.metrics["action_1_drag_repeat_changed"]
        val sample = if (single != null && delivered != null && delivered > 0 && changed != null &&
            (changed == delivered || result.diagnosticCode == "DRAG_REPEAT_NO_CHANGE"))
            drag(single, delivered, changed, history.signature) else null
        if (sample == null) {
            history.drags.clear()
            return
        }
        if (history.drags.size >= policy.dragHistorySize) history.drags.removeAt(0)
        history.drags.add(sample)
    }

    /** Failed delivery does not depend on image similarity: a video must not renew retries. */
    fun settled(tool: String, arguments: String, result: com.droidance.core.agent.event.ToolExecutionResult) {
        val actions = failureActions(tool, arguments)
        if (result.diagnosticCode == "OBSERVATION_RECOVERY_REQUIRED" &&
            result.executionStatus == com.droidance.core.agent.event.ToolExecutionStatus.NOT_EXECUTED) {
            current?.tapCycle?.rejected(actions)
        }
        if (tool == DeviceToolNames.SCREEN_ACT || tool == DeviceToolNames.ANDROID_ACT) recordDrags(actions, result)
        if (result.executionStatus == com.droidance.core.agent.event.ToolExecutionStatus.SUCCEEDED &&
            (UnifiedDeviceToolProtocol.isScreenAction(tool) || tool == DeviceToolNames.ANDROID_ACT) &&
            !UnifiedDeviceToolProtocol.isObservationOnlyAction(tool, arguments)) {
            failures.removeAll { failure -> failure.scope == scope && actions.any { sameFailedMethod(failure.action, it) } }
            return
        }
        if (ToolRecovery.classify(result, policy.refreshAfterDiagnostics) != ToolRecovery.OBSERVE) return
        val attempted = result.metrics["batch_attempted_actions"]?.toInt()
        val batch = UnifiedDeviceToolProtocol.operation(tool, arguments) == "batch"
        // A one-primitive group can be rejected by the invocation's lease check before
        // the inner executor records an attempted index. Its sole method is still known.
        val failed = if (batch) attempted?.let { actions.getOrNull(it - 1) }
            ?: actions.singleOrNull() else actions.firstOrNull()
        failed ?: return
        // A target judged stale while part of the screen kept moving on its own, such as a playing
        // video, was not a failed method: the next fresh frame may ground it. Counting these would
        // exhaust a control on a video page for the whole turn.
        val movingKey = if (batch) "action_${attempted ?: 1}_pre_action_motion_moving" else "pre_action_motion_moving"
        if (result.diagnosticCode == "PRE_ACTION_OBSERVATION_CHANGED" && result.metrics[movingKey] == 1L) return
        val existing = failures.firstOrNull { it.scope == scope && sameFailedMethod(it.action, failed) }
        if (existing != null) {
            existing.count++
            existing.diagnostic = result.diagnosticCode.orEmpty()
        } else {
            if (failures.size >= policy.historyLimit) failures.removeAt(0)
            failures.add(FailedMethod(scope, failed, 1, result.diagnosticCode.orEmpty()))
        }
    }

    private fun blockedFailure(tool: String, arguments: String): FailedMethod? =
        failureActions(tool, arguments).firstNotNullOfOrNull { action ->
            failures.firstOrNull { it.scope == scope && it.count >= policy.attempts && sameFailedMethod(it.action, action) }
        }

    /** Delivery failures survive fresh frames and are facts for the same Agent's review. */
    fun failedMethodHistory(): JsonArray = JsonArray(failures.filter { it.scope == scope }.map { failed ->
        buildJsonObject {
            put("arguments", publicArguments(DeviceToolNames.SCREEN_ACT, failed.action))
            put("failed_attempts", failed.count)
            put("diagnostic_code", failed.diagnostic)
            put("attempt_limit", policy.attempts)
        }
    })

    private fun displayPoint(x: Int, y: Int) = ModelCoordinateMapper.Point(x, y)

    private fun displayCoordinates(x: Int, y: Int): JsonObject {
        val point = displayPoint(x, y)
        return buildJsonObject {
            put("x", point.x)
            put("y", point.y)
        }
    }

    private fun publicArguments(tool: String, action: JsonObject): JsonObject {
        if (tool != DeviceToolNames.SCREEN_ACT) return action
        val displayed = action.toMutableMap()
        fun project(xField: String, yField: String) {
            val x = (action[xField] as? JsonPrimitive)?.intOrNull ?: return
            val y = (action[yField] as? JsonPrimitive)?.intOrNull ?: return
            val point = displayPoint(x, y)
            displayed[xField] = JsonPrimitive(point.x)
            displayed[yField] = JsonPrimitive(point.y)
        }
        project("x", "y")
        project("startX", "startY")
        project("endX", "endY")
        return buildJsonObject { put("actions", JsonArray(listOf(JsonObject(displayed)))) }
    }

    private val stationaryTaps: Int
        get() = current?.stationarySteps?.takeLastWhile { step ->
            step.singleOrNull()?.startsWith("${DeviceToolNames.SCREEN_ACT}:click\u0000") == true
        }?.size ?: 0

    fun takeReplanRequest(): Boolean {
        val history = current ?: return false
        if (history.escalated || (stationaryTaps < policy.stationaryTapLimit &&
                history.oscillationCycles < policy.maxOscillationCycles)) return false
        history.escalated = true
        return true
    }

    val tapCycleBudgetExhausted: Boolean
        get() = (current?.tapCycle?.rejections ?: 0) >= policy.maxTapCycleRejections

    private fun tapCycleFacts(cycle: TapCycleGuard) = buildJsonObject {
        put("restriction_scope", "tap_area")
        put("tap_cycle_detected", true)
        put("observation_refs", JsonArray(cycle.observationIds.map { JsonPrimitive(it) }))
        cycle.lastPoint()?.let { point ->
            put("blocked_area_near", displayCoordinates(point.x, point.y))
        }
        put("rejected_repeats", cycle.rejections)
        put("goal_progress", "UNKNOWN")
    }

    /** A return alone is advisory. Two taps in one area that reversed each other restrict that area. */
    fun navigationFacts(): JsonObject {
        val history = current ?: return JsonObject(emptyMap())
        if (history.tapCycle.active) return tapCycleFacts(history.tapCycle)
        val oscillating = history.oscillationCycles >= policy.maxOscillationCycles
        val revisited = history.revisited
        val stationaryPeriod = history.stationaryPeriod()
        if (stationaryTaps < policy.stationaryTapLimit && stationaryPeriod == null && !oscillating && revisited == null && history.drags.isEmpty()) return JsonObject(emptyMap())
        return buildJsonObject {
            put("restriction_scope", "none")
            if (stationaryTaps >= policy.stationaryTapLimit) put("stationary_taps", stationaryTaps)
            stationaryPeriod?.let { put("stationary_sequence_period", it) }
            if (history.drags.isNotEmpty()) put("recent_drags", JsonArray(history.drags.map { drag ->
                buildJsonObject {
                    val start = displayPoint(drag.x, drag.y)
                    val end = displayPoint(drag.x + drag.dx, drag.y + drag.dy)
                    put("x", start.x)
                    put("y", start.y)
                    put("dx", end.x - start.x)
                    put("dy", end.y - start.y)
                    put("delivered", drag.delivered)
                    put("changed", drag.changed)
                }
            }))
            if (oscillating) {
                put("state_oscillation_detected", true)
                put("oscillation_cycles", history.oscillationCycles)
                put("oscillation_period", history.oscillationPeriod)
                put("observation_refs", JsonArray(history.stateTransitions
                    .takeLast(history.oscillationCycles * history.oscillationPeriod)
                    .map { JsonPrimitive(it.observationId) }))
            }
            revisited?.let { state ->
                put("current_state_revisited", true)
                put("state_appearances", state.appearances)
                put("first_appearance_ref", state.firstObservationId)
                put("distinct_states_seen", history.visualStates.size)
            }
            put("goal_progress", "UNKNOWN")
        }
    }

    private fun matchingDeadTap(history: ScopeHistory, actionKeys: List<ActionKey>): DeadTap? {
        val currentSig = history.signature ?: return null
        return actionKeys.firstNotNullOfOrNull { action ->
            if (action.arguments["op"] != JsonPrimitive("click")) return@firstNotNullOfOrNull null
            val x = (action.arguments["x"] as? JsonPrimitive)?.intOrNull ?: return@firstNotNullOfOrNull null
            val y = (action.arguments["y"] as? JsonPrimitive)?.intOrNull ?: return@firstNotNullOfOrNull null
            history.deadTaps.firstOrNull { dead ->
                dead.count >= 2 &&
                    kotlin.math.abs(dead.x - x) <= policy.coordinateTolerance &&
                    kotlin.math.abs(dead.y - y) <= policy.coordinateTolerance &&
                    dead.signature.changedFraction(currentSig, policy.effectChannelDelta)?.let { it < 0.04 } == true &&
                    dead.signature.unchangedAround(currentSig, dead.x, dead.y, policy.coordinateTolerance,
                        policy.effectChannelDelta)
            }
        }
    }

    private fun recordLiveDelivery(history: ScopeHistory, actions: List<JsonObject>, result: ToolExecutionResult) {
        if (liveOperations.isEmpty()) return
        liveReceipt = null
        val evidence = result.actionEvidence
        if (evidence?.goalProgress == GoalProgressEvidence.GOAL_PROGRESS ||
            evidence?.transition == StateTransitionEvidence.STATE_CHANGED) return
        // A failed batch can have a completed prefix. An attempted index alone proves nothing.
        val completed = result.metrics["batch_completed_actions"]?.toInt()
            ?: if (actions.size == 1 && evidence?.delivery == ActionDeliveryEvidence.ACTION_DELIVERED) 1 else return
        if (completed !in 1..actions.size ||
            result.metrics["batch_requested_actions"]?.let { it != actions.size.toLong() } == true) return
        val prefix = actions.take(completed)
        if (prefix.any { (it["op"] as? JsonPrimitive)?.content !in liveOperations }) return
        liveReceipt = LiveReceipt(history.observationId ?: return, history.signature ?: return, prefix)
    }

    // A nearby tap may correct a miss across a visible boundary. Preserve the same attempt key
    // so another unchanged delivery exhausts the area, even if proposals alternate across it.
    private fun correctsMiss(previous: JsonObject, proposed: JsonObject, before: ScreenChangeSignature?): Boolean {
        val after = current?.signature ?: return false
        if (before == null || previous["op"] != JsonPrimitive("click") || proposed["op"] != previous["op"]) return false
        val x = (previous["x"] as? JsonPrimitive)?.intOrNull ?: return false
        val y = (previous["y"] as? JsonPrimitive)?.intOrNull ?: return false
        val nextX = (proposed["x"] as? JsonPrimitive)?.intOrNull ?: return false
        val nextY = (proposed["y"] as? JsonPrimitive)?.intOrNull ?: return false
        if (maxOf(kotlin.math.abs(x - nextX), kotlin.math.abs(y - nextY)) <= policy.unchangedTapTolerance / 2) return false
        return before.crossesStableEdge(after, x, y, nextX, nextY, policy.effectChannelDelta)
    }

    private fun replay(tool: String, arguments: String): LiveReceipt? {
        val receipt = liveReceipt ?: return null
        if (receipt.observation == current?.observationId) return null
        val proposed = failureActions(tool, arguments)
        if (proposed.isEmpty()) return null
        if (receipt.prefix.size == 1 && proposed.size == 1 &&
            correctsMiss(receipt.prefix.single(), proposed.single(), receipt.signature) &&
            current?.attempts?.values?.any {
                it.count == 1 && it.tapBefore === receipt.signature && it.firstObservationId == receipt.observation
            } == true) return null
        // Compare the leading steps only. A different first action can change focus or
        // expose a different target at the same coordinates later in the group.
        return receipt.takeIf {
            receipt.prefix.zip(proposed).all { (left, right) ->
                sameFailedMethod(left, right) && left["method"] == right["method"]
            }
        }
    }

    private fun routePeriod(tool: String, arguments: String): Int? {
        val history = current ?: return null
        if (!history.routeCycle.hasCandidate) return null
        return history.routeCycle.period(failureActions(tool, arguments), history.signature, history.fingerprint)
    }

    fun blocked(tool: String, arguments: String): Boolean {
        if (routePeriod(tool, arguments) != null) return true
        if (replay(tool, arguments) != null) return true
        if (blockedFailure(tool, arguments) != null || stalledDrag(tool, arguments) != null) return true
        val history = current ?: return false
        if (history.tapCycle.active && history.tapCycle.blocks(failureActions(tool, arguments))) return true
        if (history.fingerprint == null || history.frameHash == null) return false
        val actionKeys = keys(history, tool, arguments)
        if (actionKeys.isEmpty()) return false
        // A delivered single tap with an unchanged post-frame is stronger evidence
        // than a coarse viewport match. Block near-identical replays immediately, and block
        // cross-step dead taps once the same unchanged control failed twice on the same view.
        if (policy.unchangedTapTolerance > 0 && actionKeys.any { action ->
                val attempt = history.attempts[action.key] ?: return@any false
                attempt.tapBefore != null && attempt.count > 0 && listOf("x", "y").all { axis ->
                    val before = (attempt.latestArguments[axis] as? JsonPrimitive)?.intOrNull
                    val next = (action.arguments[axis] as? JsonPrimitive)?.intOrNull
                    before != null && next != null &&
                        kotlin.math.abs(before.toLong() - next) <= policy.unchangedTapTolerance
                } && !(actionKeys.size == 1 && attempt.count == 1 &&
                    correctsMiss(attempt.latestArguments, action.arguments, attempt.tapBefore))
            }) return true
        if (matchingDeadTap(history, actionKeys) != null) return true
        // Only shorten the retry window for a whole repeated batch on two separately
        // sampled, stationary views. Movement, partial overlap and missing samples do not qualify.
        if (history.stationaryPeriod() == 1 &&
            history.stationarySteps.last() == actionKeys.map { it.key }.distinct() &&
            actionKeys.all { (history.attempts[it.key]?.count ?: 0) >= policy.maxOscillationCycles }) return true
        // Navigation cycles are advisory facts for the same Agent. Only stationary
        // repeated attempts and actual failed delivery exhaust a method here.
        return actionKeys.any { (history.attempts[it.key]?.count ?: 0) >= policy.attempts }
    }

    internal fun tapRecurrence() = current?.routeCycle?.recurrence()
    internal fun scrollFacts() = current?.scrolls?.facts()
    internal fun recordCheckpoint() = scopes.values.forEach {
        it.scrolls.reset()
        it.routeCycle.reset()
    }
    internal fun interceptScroll(tool: String, arguments: String): JsonObject? =
        if (tool == DeviceToolNames.SCREEN_ACT && current?.scrolls?.facts() != null)
            current?.scrolls?.intercept(failureActions(tool, arguments)) else null

    fun recoveryFacts(tool: String, arguments: String): JsonObject {
        routePeriod(tool, arguments)?.let { period ->
            return buildJsonObject {
                put("repeated_route_taps", period)
                put("latest_observation_ref", current?.observationId)
                put("goal_progress", "UNKNOWN")
            }
        }
        replay(tool, arguments)?.let { receipt ->
            return buildJsonObject {
                put("live_delivered_prefix", receipt.prefix.size)
                put("first_observation_ref", receipt.observation)
                put("latest_observation_ref", current?.observationId)
                put("goal_progress", "UNKNOWN")
            }
        }
        current?.tapCycle?.takeIf { it.active && it.blocks(failureActions(tool, arguments)) }?.let {
            return tapCycleFacts(it)
        }
        stalledDrag(tool, arguments)?.let {
            return buildJsonObject {
                put("restriction_scope", "method")
                put("diagnostic_code", "DRAG_REPEAT_NO_CHANGE")
                put("repeated_visual_attempts", policy.unchangedDragLimit)
                put("recent_drags", navigationFacts().getValue("recent_drags"))
            }
        }
        blockedFailure(tool, arguments)?.let { failed ->
            return buildJsonObject {
                put("restriction_scope", "method")
                put("repeated_failed_attempts", failed.count)
                put("diagnostic_code", failed.diagnostic)
                put("blocked_arguments", publicArguments(tool, failed.action))
                put("coordinate_tolerance", displayCoordinates(policy.coordinateTolerance, policy.coordinateTolerance))
                put("recovery_condition", "different_grounded_device_mutation_or_report_blocker")
            }
        }
        val history = current ?: return JsonObject(emptyMap())
        val matchedKeys = keys(history, tool, arguments)
        matchingDeadTap(history, matchedKeys)?.let { dead ->
            return buildJsonObject {
                put("restriction_scope", "tap_area")
                put("repeated_visual_attempts", dead.count)
                put("first_observation_ref", dead.firstObservationId)
                put("latest_observation_ref", dead.latestObservationId)
                put("blocked_area_near", displayCoordinates(dead.x, dead.y))
                put("recovery_condition", "different_control_dismiss_overlay_or_back")
            }
        }
        val action = matchedKeys.maxByOrNull { history.attempts[it.key]?.count ?: 0 }
        val attempt = action?.let { history.attempts[it.key] }
        val isOscillating = history.oscillationCycles >= policy.maxOscillationCycles
        return buildJsonObject {
            put("restriction_scope", "method")
            put("repeated_visual_attempts", attempt?.count ?: history.oscillationCycles)
            history.stationaryPeriod()?.let { put("stationary_sequence_period", it) }
            put("first_observation_ref", attempt?.firstObservationId ?: history.stateTransitions.firstOrNull()?.observationId.orEmpty())
            put("latest_observation_ref", attempt?.latestObservationId ?: history.observationId.orEmpty())
            attempt?.let {
                put("first_executed_arguments", publicArguments(tool, it.firstArguments))
                put("latest_executed_arguments", publicArguments(tool, it.latestArguments))
            }
            action?.let {
                put("blocked_arguments", publicArguments(tool, it.arguments))
            }
            put("coordinate_tolerance", displayCoordinates(policy.coordinateTolerance, policy.coordinateTolerance))
            put("max_fingerprint_distance", policy.maxFingerprintDistance)
            if (isOscillating) {
                put("state_oscillation_detected", true)
                put("oscillation_cycles", history.oscillationCycles)
                put("oscillation_period", history.oscillationPeriod)
                put("action_in_observed_cycle", action?.key in history.oscillationActionKeys)
            }
            history.fingerprint?.let { currentFp ->
                attempt?.fingerprint?.let { attemptFp ->
                    put("fingerprint_distance", java.lang.Long.bitCount(attemptFp xor currentFp))
                }
            }
        }
    }

    fun executed(tool: String, arguments: String, result: com.droidance.core.agent.event.ToolExecutionResult) {
        if (UnifiedDeviceToolProtocol.isObservationOnlyAction(tool, arguments)) return
        val history = current ?: return
        if (tool == DeviceToolNames.SCREEN_ACT || tool == DeviceToolNames.ANDROID_ACT) {
            val actions = failureActions(tool, arguments)
            recordLiveDelivery(history, actions, result)
            history.routeCycle.record(actions, result, history.signature, history.fingerprint)
            if (result.actionEvidence?.goalProgress == GoalProgressEvidence.GOAL_PROGRESS) {
                history.scrolls.reset()
            } else if (result.executionStatus == com.droidance.core.agent.event.ToolExecutionStatus.SUCCEEDED &&
                result.actionEvidence?.delivery == com.droidance.core.agent.event.ActionDeliveryEvidence.ACTION_DELIVERED) {
                history.scrolls.record(actions)
            }
            if (result.actionEvidence?.goalProgress == GoalProgressEvidence.GOAL_PROGRESS) {
                routineEscalated = false
                clearRounds = 0
            }
            val delivered = result.actionEvidence?.delivery == com.droidance.core.agent.event.ActionDeliveryEvidence.ACTION_DELIVERED
            if (delivered || result.tapCoordinates.isNotEmpty()) {
                val count = result.metrics["batch_attempted_actions"]?.toInt() ?: actions.size
                val inputs = actions.filterNot {
                    (it["op"] as? JsonPrimitive)?.content in setOf("wait", "screenshot")
                }
                history.tapCycle.delivered(if (count == actions.size) inputs else emptyList())
            }
        }
        val image = history.fingerprint ?: return
        val observationId = history.observationId ?: return
        val root = runCatching { Json.parseToJsonElement(arguments).jsonObject }.getOrNull() ?: return
        val actions = root["actions"] as? JsonArray
        val executedArguments = if (tool == DeviceToolNames.SCREEN_ACT && UnifiedDeviceToolProtocol.operation(tool, arguments) == "batch" && actions != null) {
            val attempted = result.metrics["batch_attempted_actions"]?.toInt()
                ?: if (actions.size == 1 && result.executionStatus != com.droidance.core.agent.event.ToolExecutionStatus.NOT_EXECUTED) 1 else 0
            JsonObject(root + ("actions" to JsonArray(actions.take(attempted.coerceIn(0, actions.size))))).toString()
        } else arguments
        val pending = keys(history, tool, executedArguments).map { action ->
            if (action.key !in history.attempts && history.attempts.size >= policy.historyLimit) {
                history.attempts.remove(history.attempts.keys.first())
            }
            val attempt = history.attempts.getOrPut(action.key) {
                Attempt(image, observationId, action.arguments, observationId, action.arguments, history.signature)
            }
            val deliveredTap = actions?.size == 1 &&
                action.arguments["op"] == JsonPrimitive("click") &&
                result.actionEvidence?.delivery == com.droidance.core.agent.event.ActionDeliveryEvidence.ACTION_DELIVERED &&
                result.actionEvidence?.transition in setOf(com.droidance.core.agent.event.StateTransitionEvidence.UNCHANGED,
                    com.droidance.core.agent.event.StateTransitionEvidence.RAW_CHANGED) &&
                result.actionEvidence?.goalProgress == com.droidance.core.agent.event.GoalProgressEvidence.NOT_PROVEN
            attempt.tapBefore = if (deliveredTap) history.signature else null
            attempt.latestArguments = action.arguments
            PendingAttempt(action.key, observationId, image, action.observationScoped, history.signature)
        }
        history.pending = (history.pending + pending).groupBy { it.key }.values.map { attempts ->
            // One before/after comparison cannot establish that every intermediate
            // viewport movement was stationary. Actual delivery failures remain separate.
            attempts.first().copy(executions = if (attempts.first().observationScoped) 1
                else attempts.sumOf { it.executions })
        }
    }

    private fun keys(history: ScopeHistory, tool: String, arguments: String): List<ActionKey> {
        val root = runCatching { Json.parseToJsonElement(arguments).jsonObject }.getOrNull() ?: return emptyList()
        if (tool == DeviceToolNames.SCREEN_ACT && UnifiedDeviceToolProtocol.operation(tool, arguments) == "batch") {
            return failureActions(tool, arguments).mapNotNull { key(history, tool, it.toString()) }
        }
        return listOfNotNull(key(history, tool, arguments))
    }

    private fun key(history: ScopeHistory, tool: String, arguments: String): ActionKey? {
        val args = runCatching { Json.parseToJsonElement(arguments).jsonObject }.getOrNull() ?: return null
        val effectiveTool = tool
        val effectiveArgs = args
        val op = (effectiveArgs["op"] as? JsonPrimitive)?.content
        if (op == "type_text" && effectiveArgs["x"] == null && effectiveArgs["y"] == null) {
            return null
        }
        val selector = if ("$effectiveTool:$op" in policy.actions) "$effectiveTool:$op" else effectiveTool
        val fields = policy.actions[selector] ?: return null
        val values = JsonObject(fields.associateWith { field ->
            effectiveArgs[field] ?: JsonNull
        })
        val prefix = "$selector\u0000"
        val matchedKey = history.attempts.keys.firstOrNull { stored ->
            val attempt = history.attempts.getValue(stored)
            val image = history.fingerprint
            if (!stored.startsWith(prefix) || image == null ||
                java.lang.Long.bitCount(attempt.fingerprint xor image) > policy.maxFingerprintDistance
            ) false else {
                val previous = attempt.firstArguments
                fields.all { field ->
                    val left = (previous[field] as? JsonPrimitive)?.intOrNull
                    val right = (values[field] as? JsonPrimitive)?.intOrNull
                    if (field in setOf("x", "y", "startX", "startY", "endX", "endY") && left != null && right != null) {
                        kotlin.math.abs(left.toLong() - right.toLong()) <= policy.coordinateTolerance
                    } else previous[field] == values[field]
                }
            }
        } ?: prefix + values.toString() + "\u0000" + history.fingerprint
        return ActionKey(matchedKey, values, selector in policy.observationScopedActions)
    }
}
