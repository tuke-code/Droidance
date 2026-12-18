// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.agent

import com.droidance.core.agent.context.*
import com.droidance.core.agent.event.*
import com.droidance.core.agent.tools.DeviceToolNames
import com.droidance.core.model.llm.models.ChatMessage
import com.droidance.core.model.llm.models.Role
import kotlinx.serialization.json.*

/**
 * Request-only projection. Keep the original assistant calls, result IDs and ordering so that
 * every provider can still reconstruct complete tool exchanges. Only the receipt body changes.
 * A fixed event boundary keeps the compacted portion stable as the next block is collected.
 */
internal object CompactExecutionHistory {
    fun project(
        rebuilt: List<ChatMessage>,
        projection: DurableContextProjection,
        olderThrough: Long?
    ): List<ChatMessage> {
        if (olderThrough == null) return rebuilt
        // Align by round and position. A provider may reuse the same call ID in later rounds.
        val outbound = rebuilt.withIndex().filter { it.value.role == Role.TOOL }
        var cursor = 0
        val result = rebuilt.toMutableList()
        for (unit in projection.units) {
            val calls = unit.items.filterIsInstance<ToolCallAgentItem>()
            val receipts = unit.items.filterIsInstance<ToolResultAgentItem>().sortedBy { it.sequence }
            val start = cursor
            cursor += receipts.size
            if (calls.size != 1 || receipts.size != 1) continue
            val item = receipts.single()
            if (item.sequence > olderThrough) continue
            val call = calls.single().call
            if (call.callId != item.callId ||
                call.providerCall.name !in setOf(DeviceToolNames.SCREEN_ACT, DeviceToolNames.ANDROID_READ)
            ) continue
            val (index, message) = outbound.getOrNull(start) ?: return rebuilt
            val assistant = rebuilt.getOrNull(index - 1) ?: return rebuilt
            val sent = assistant.toolCalls?.singleOrNull() ?: return rebuilt
            if (assistant.role != Role.ASSISTANT || sent.id != message.toolCallId ||
                sent.id != (call.providerCall.providerCallId ?: call.callId) ||
                sent.name != call.providerCall.name || sent.arguments != call.providerCall.argumentsJson
            ) return rebuilt
            if (message.imageBase64 != null || message.imageBase64List.isNotEmpty() || message.historicalImage) continue
            val sources = unit.items.filterIsInstance<ObservationRefAgentItem>().filter { it.callId == item.callId }
            if (sources.any { it.content !is ScreenshotObservationContentRef }) continue
            val compact = receipt(item, sent.arguments, sources) ?: continue
            if (compact.length < message.content.length) result[index] = message.copy(content = compact)
        }
        return if (cursor == outbound.size) result else rebuilt
    }

    private fun receipt(item: ToolResultAgentItem, arguments: String, sources: List<ObservationRefAgentItem>): String? {
        val r = item.result
        if (r.batchScreenshots.isNotEmpty() || r.historicalAttachment != null || r.sourceRef != null ||
            r.data != null || r.dataRef != null || r.coverage != null || r.schema != null || r.preview != null ||
            r.stateChanged != null || r.validation?.goalProgress == true || r.platformContractAccepted
        ) return null
        if (item.result.executionStatus == ToolExecutionStatus.SUCCEEDED &&
            arguments.contains("\"op\":\"screen\"") && sources.isNotEmpty()
        ) {
            return buildString {
                append("[screen_captured event_ref=${item.itemId}]")
                for (source in sources) append("\n[observation evidence_ref=${source.observationId}]")
            }
        }
        val args = try { Json.parseToJsonElement(arguments) as? JsonObject } catch (_: IllegalArgumentException) { null }
            ?: return null
        if (args.keys.any { it !in setOf("actions", "wait_for_frame_ms", "next_reasoning_effort", "action_title",
                "task_title", "conversation_title", "task_deadline") }) return null
        val actions = args["actions"] as? JsonArray ?: return null
        if (actions.isEmpty() || actions.any {
                val op = ((it as? JsonObject)?.get("op") as? JsonPrimitive)?.content
                op !in setOf("click", "scroll", "swipe", "wait", "press_key")
            }) return null
        val evidence = r.actionEvidence
        val summary = when {
            r.executionStatus == ToolExecutionStatus.NOT_EXECUTED &&
                r.diagnosticCode in setOf("OBSERVATION_RECOVERY_REQUIRED", "EXACT_ACTION_REPEATED",
                    "PRE_ACTION_OBSERVATION_CHANGED", "STALE_OBSERVATION") &&
                r.tapCoordinates.isEmpty() && r.actionFeedback.isEmpty() &&
                (evidence == null || evidence.delivery == ActionDeliveryEvidence.NOT_DELIVERED) ->
                "NOT_EXECUTED ${r.diagnosticCode}"
            r.executionStatus == ToolExecutionStatus.SUCCEEDED &&
                (r.isVerifiedSuccess || (r.evidenceStatus == ToolEvidenceStatus.UNKNOWN &&
                    r.diagnosticCode == "ACTION_DELIVERED")) &&
                r.diagnosticCode in setOf(null, "ACTION_DELIVERED") &&
                evidence?.delivery == ActionDeliveryEvidence.ACTION_DELIVERED &&
                evidence.goalProgress == GoalProgressEvidence.NOT_PROVEN &&
                evidence.transition != StateTransitionEvidence.UNKNOWN &&
                r.metrics["batch_completed_actions"] == actions.size.toLong() &&
                r.metrics["batch_requested_actions"] == actions.size.toLong() ->
                buildString {
                    append("ok n=${actions.size} ${evidence.transition}")
                    append(" evidence=${r.evidenceStatus} progress=${evidence.goalProgress}")
                    r.validation?.noProgressCount?.takeIf { it > 0 }?.let { append(" noProgress=$it") }
                    if (r.tapCoordinates.isNotEmpty()) append(" taps=" + r.tapCoordinates.joinToString(";") { it.receiptPoint() })
                }
            else -> return null
        }
        return buildString {
            append("[$summary event_ref=${item.itemId}]")
            for (source in sources) append("\n[observation evidence_ref=${source.observationId}]")
        }
    }
}
