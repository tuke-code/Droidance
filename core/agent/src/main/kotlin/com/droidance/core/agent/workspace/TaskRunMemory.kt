// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.agent.workspace

import com.droidance.core.agent.event.*
import com.droidance.core.agent.tools.DeviceToolNames
import kotlinx.serialization.json.*

/** Zero-schema execution state folded from committed events, including before checkpoints. */
class TaskRunMemory {
    private val outcomes = ArrayDeque<JsonObject>()
    private var callsSinceUpdate = 0
    private var lastRecordSequence = 0L
    private var frame = ""
    private var lastActionFrame = ""
    private val departures = mutableMapOf<String, Int>()
    private var unresolved = false

    internal fun round(event: AgentEventEnvelope) {
        val meta = Json.decodeFromString<ModelRoundCompletedEventPayload>(event.payloadJson).finishMetadata
        frame = meta["current_image_sha256"].orEmpty()
        if (meta["model_observations"]?.let { it.isNotBlank() && it != "[]" } == true) {
            record(event.sequence)
        }
    }

    internal fun steer() {
        lastRecordSequence = 0L
        unresolved = false
        outcomes.clear()
        callsSinceUpdate = 0
        departures.clear()
        frame = ""
        lastActionFrame = ""
    }

    internal fun settled(call: ToolCallEventPayload, result: ToolExecutionResult, event: AgentEventEnvelope) {
        if (result.isVerifiedSuccess && (
                call.name == com.droidance.core.agent.tools.NotesTool.NAME ||
                    (call.name == "workspace" &&
                        runCatching { Json.parseToJsonElement(call.argumentsJson).jsonObject["op"] }.getOrNull() == JsonPrimitive("records"))
            )
        ) {
            record(event.sequence)
        }
        if (call.binding != ToolBinding.DEVICE_BOUND || call.effect != ToolEffect.STATE_CHANGING) return
        if (result.executionStatus != ToolExecutionStatus.NOT_EXECUTED) {
            callsSinceUpdate++
            if (frame.isNotEmpty() && frame != lastActionFrame) {
                departures[frame] = (departures[frame] ?: 0) + 1
                lastActionFrame = frame
            }
        }
        val operation = if (call.name == DeviceToolNames.SCREEN_ACT) {
            val actions = runCatching { Json.parseToJsonElement(call.argumentsJson).jsonObject["actions"] as? JsonArray }
                .getOrNull().orEmpty()
            actions.take(4).mapNotNull { ((it as? JsonObject)?.get("op") as? JsonPrimitive)?.content?.take(32) }
                .joinToString("+").ifBlank { call.name }
        } else call.name
        val delivery = result.actionEvidence?.delivery
        unresolved = delivery == ActionDeliveryEvidence.UNKNOWN || result.evidenceStatus == ToolEvidenceStatus.UNKNOWN &&
            result.executionStatus != ToolExecutionStatus.SUCCEEDED && result.executionStatus != ToolExecutionStatus.NOT_EXECUTED
        outcomes.addLast(buildJsonObject {
            put("seq", event.sequence)
            put("op", operation)
            put("status", result.executionStatus.name)
            result.diagnosticCode?.let { put("code", it) }
            result.actionEvidence?.let {
                put("delivery", it.delivery.name)
                put("transition", it.transition.name)
            }
        })
        if (outcomes.size > 3) outcomes.removeFirst()
    }

    internal fun record(sequence: Long) {
        if (sequence <= lastRecordSequence) return
        lastRecordSequence = sequence
        callsSinceUpdate = 0
        departures.clear()
        lastActionFrame = ""
    }

    /** Fires only on interval boundaries (N, 2N, ...) so advisories do not spam every subsequent round. */
    fun reviewDue(policy: TaskExecutionPolicy): Boolean =
        callsSinceUpdate >= policy.reviewAfterCalls && callsSinceUpdate % policy.reviewAfterCalls == 0

    fun hasActionableState(hash: String): Boolean = unresolved || visits(hash) > 1

    fun visits(hash: String): Int = if (hash.isEmpty()) 0 else
        (departures[hash] ?: 0) + if (lastActionFrame == hash) 0 else 1

    fun snapshot(hash: String = ""): JsonObject = buildJsonObject {
        if (outcomes.isNotEmpty()) {
            put("recent_receipts", JsonArray(outcomes.toList()))
            put("actions_since_update", callsSinceUpdate)
        }
        if (lastRecordSequence > 0) put("last_record_seq", lastRecordSequence)
        if (unresolved) put("last_effect_unknown", true)
        if (visits(hash) > 1) put("same_frame_visits_since_record", visits(hash))
    }
}
