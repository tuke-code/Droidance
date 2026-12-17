// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.agent.context

import com.droidance.core.agent.event.ToolExecutionResult
import com.droidance.core.agent.event.ToolExecutionStatus
import com.droidance.core.agent.tools.BATCH_COMPLETION_PREFIX
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A finite request view of a retained receipt, not a replacement for its durable bytes. */
object ToolResultContextRenderer {
    // Keep existing bounded step reads and escaped 12K artifact pages directly readable.
    const val MAX_INLINE_CHARS = 32_000

    fun render(item: ToolResultAgentItem): String {
        val full = fullText(item)
        if (full.length <= MAX_INLINE_CHARS) return inlineReceipt(item.result, full)
        // AgentItems do not carry sensitive-field declarations. Never invent a safe preview;
        // the original event's scoped artifact reader remains responsible for redaction.
        return buildJsonObject {
            put("kind", "retained_tool_result")
            put("event_ref", item.itemId)
            put("call_ref", item.callId)
            put("execution_status", item.result.executionStatus.name)
            put("evidence_status", item.result.evidenceStatus.name)
            item.result.diagnosticCode?.takeIf { SAFE_DIAGNOSTIC_CODE.matches(it) }
                ?.let { put("diagnostic_code", it) }
            put("original_text_chars", full.length)
            put("context_text_omitted", true)
            put("retained_source_unchanged", true)
            put("read_tool", "session_read")
            put("read_arguments", buildJsonObject {
                put("mode", "artifact")
                put("ref", item.itemId)
                put("offset", 0)
            })
        }.toString()
    }

    /** Compact only older, confirmed navigation receipts. Keep collection, input,
     * unknown delivery, diagnostic and structured evidence in the full projection. */
    internal fun renderPastNavigation(item: ToolResultAgentItem): String {
        val result = item.result
        val evidence = result.actionEvidence ?: return render(item)
        val count = result.metrics["batch_completed_actions"]
        if (!result.isVerifiedSuccess || count == null || count <= 0 ||
            count != result.metrics["batch_requested_actions"] || result.diagnosticCode != null ||
            evidence.delivery != com.droidance.core.agent.event.ActionDeliveryEvidence.ACTION_DELIVERED ||
            evidence.transition !in setOf(com.droidance.core.agent.event.StateTransitionEvidence.STATE_CHANGED,
                com.droidance.core.agent.event.StateTransitionEvidence.RAW_CHANGED) ||
            result.tapCoordinates.size.toLong() != count || result.batchScreenshots.isNotEmpty() ||
            result.data != null || result.dataRef != null || result.coverage != null ||
            result.historicalAttachment != null || result.sourceRef != null ||
            result.validation?.noProgressCount?.let { it > 0 } == true) return render(item)
        return "[completed=$count delivery=${evidence.delivery} transition=${evidence.transition} " +
            "progress=${evidence.goalProgress} physical_px=" + result.tapCoordinates.joinToString(";") {
                "${it.injectedPhysicalX},${it.injectedPhysicalY}"
            } + " event_ref=${item.itemId}]"
    }

    /** Only shorten a confirmed batch header. Preserve every action, evidence line and diagnostic. */
    internal fun inlineReceipt(result: ToolExecutionResult, text: String): String {
        if (result.executionStatus != ToolExecutionStatus.SUCCEEDED || !text.startsWith(BATCH_COMPLETION_PREFIX)) return text
        val count = result.metrics["batch_requested_actions"] ?: return text
        if (result.metrics["batch_completed_actions"] != count) return text
        val header = "$BATCH_COMPLETION_PREFIX$count/$count\n"
        return if (text.startsWith(header)) "[completed=$count]\n" + text.substring(header.length) else text
    }

    /** Compaction summarizes the retained source, with its own full-text chunk budget. */
    fun fullText(item: ToolResultAgentItem): String = item.result.asReceiptText()

    private val SAFE_DIAGNOSTIC_CODE = Regex("[A-Z][A-Z0-9_]{0,95}")
}
