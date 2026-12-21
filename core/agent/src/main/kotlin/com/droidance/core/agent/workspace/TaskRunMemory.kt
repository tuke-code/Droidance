// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.agent.workspace

import com.droidance.core.agent.event.*
import com.droidance.core.agent.tools.DeviceToolNames
import kotlinx.serialization.json.*

/** Zero-schema execution state folded from committed events, including before checkpoints. */
class TaskRunMemory {
    private val outcomes = ArrayDeque<JsonObject>()
    // Keep evidence pointers separately from the rolling UI trace. A steer supersedes
    // the plan, but cannot undo actions that have already been delivered.
    private val progressReceipts = ArrayDeque<JsonObject>()
    private var beforeSteer: JsonObject? = null
    private val ledger = ArrayDeque<String>()
    private val actionSignatures = ArrayDeque<String>()
    private var stage: String? = null
    private var callsSinceUpdate = 0
    private var lastRecordSequence = 0L
    private var frame = ""
    private var lastActionFrame = ""
    private val departures = mutableMapOf<String, Int>()
    private var unresolved = false
    var lastDeviceActionStalled: Boolean = false
        private set
    var detectedActionCycle: String? = null
        private set

    internal fun round(event: AgentEventEnvelope) {
        val meta = Json.decodeFromString<ModelRoundCompletedEventPayload>(event.payloadJson).finishMetadata
        frame = meta["native_source_sha256"]?.takeIf(String::isNotBlank)
            ?: meta["current_image_sha256"].orEmpty()
        if (meta["model_observations"]?.let { it.isNotBlank() && it != "[]" } == true) {
            record(event.sequence)
        }
    }

    internal fun steer(sequence: Long) {
        if (outcomes.isNotEmpty() || lastRecordSequence > 0L || progressReceipts.isNotEmpty()) {
            beforeSteer = buildJsonObject {
                put("user_update_seq", sequence)
                if (lastRecordSequence > 0L) put("record_seq", lastRecordSequence)
                progressReceipts.lastOrNull()?.let { put("last_progress", it) }
                outcomes.lastOrNull()?.let { receipt ->
                    put("last_action", JsonObject(receipt - "code"))
                }
                if (unresolved) put("effect_unknown", true)
            }
        }
        stage = null
        progressReceipts.clear()
        lastRecordSequence = 0L
        unresolved = false
        lastDeviceActionStalled = false
        detectedActionCycle = null
        outcomes.clear()
        ledger.clear()
        actionSignatures.clear()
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
            if (call.name == com.droidance.core.agent.tools.NotesTool.NAME) {
                com.droidance.core.agent.tools.NotesTool.parsePlan((result.data as? JsonObject)?.get("plan"))?.let { steps ->
                    stage = buildJsonObject {
                        put("done", steps.count { it.status == "done" })
                        put("total", steps.size)
                        steps.firstOrNull { it.status == "in_progress" }?.let { put("current", it.step) }
                        steps.firstOrNull { it.status == "pending" }?.let { put("pending", it.step) }
                    }.toString()
                }
            }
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
        val progressState = result.validation?.progressState
        lastDeviceActionStalled = progressState == "UNCHANGED" ||
            result.executionStatus in setOf(ToolExecutionStatus.NOT_EXECUTED, ToolExecutionStatus.FAILED, ToolExecutionStatus.INTERRUPTED)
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
        if (result.isVerifiedSuccess && !unresolved &&
            (result.actionEvidence?.goalProgress == GoalProgressEvidence.GOAL_PROGRESS ||
                result.validation?.goalProgress == true)
        ) {
            progressReceipts.addLast(buildJsonObject {
                put("seq", event.sequence)
                put("op", operation.take(48))
                result.validation?.pageKey?.substringAfterLast('/')?.substringAfterLast('.')?.take(32)
                    ?.takeIf(String::isNotBlank)?.let { put("page", it) }
            })
            if (progressReceipts.size > 3) progressReceipts.removeFirst()
        }
        if (outcomes.size > 3) outcomes.removeFirst()
        ledger.addLast(formatLedgerEntry(call, result))
        if (ledger.size > 8) ledger.removeFirst()
        val sig = formatActionSignature(call)
        if (sig.isNotBlank()) {
            actionSignatures.addLast(sig)
            if (actionSignatures.size > 12) actionSignatures.removeFirst()
            detectedActionCycle = detectCycle(actionSignatures)
        }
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

    private fun earlierProgress() = progressReceipts.filter { progress ->
        outcomes.none { it["seq"] == progress["seq"] }
    }

    fun hasActionableState(hash: String): Boolean = beforeSteer != null || earlierProgress().isNotEmpty() ||
        unresolved || visits(hash) > 1 || detectedActionCycle != null

    fun visits(hash: String): Int = if (hash.isEmpty()) 0 else
        (departures[hash] ?: 0) + if (lastActionFrame == hash) 0 else 1

    fun snapshot(hash: String = ""): JsonObject = buildJsonObject {
        beforeSteer?.let { put("history_before_user_update", it) }
        earlierProgress().takeIf { it.isNotEmpty() }?.let { put("earlier_progress", JsonArray(it)) }
        if (outcomes.isNotEmpty()) {
            put("recent_receipts", JsonArray(outcomes.toList()))
            put("actions_since_update", callsSinceUpdate)
        }
        if (lastRecordSequence > 0) put("last_record_seq", lastRecordSequence)
        if (unresolved) put("last_effect_unknown", true)
        if (visits(hash) > 1) put("same_frame_visits_since_record", visits(hash))
        detectedActionCycle?.let { put("detected_action_cycle", it) }
    }

    /** Compact, human-readable execution ledger so fast VLMs keep track of completed stages without parsing JSON. */
    fun renderLedger(hash: String = "", reviewDue: Boolean = false): String {
        val lines = mutableListOf<String>()
        stage?.let { lines += "Last saved plan (model-authored): $it" }
        if (callsSinceUpdate > 0) lines += "Device attempts since record: $callsSinceUpdate"
        outcomes.lastOrNull()?.let { lines += "Latest device receipt: $it" }
        beforeSteer?.let { lines += "History before user update: $it" }
        earlierProgress().takeIf { it.isNotEmpty() }?.let { lines += "Earlier progress: ${JsonArray(it)}" }
        if (ledger.isNotEmpty()) {
            lines += "Recent device actions (oldest -> newest):"
            ledger.forEachIndexed { idx, entry -> lines += "${idx + 1}. $entry" }
        }
        detectedActionCycle?.let { cycle ->
            lines += "LOOP WARNING: Repeating action cycle detected ($cycle)."
        }
        val visitCount = visits(hash)
        if (visitCount >= 2) {
            lines += "WARNING: Returned to a previously seen screen (visit #$visitCount)."
        }
        if (lastDeviceActionStalled) {
            lines += "WARNING: Last action did not advance the screen (UNCHANGED or not executed). Re-check exact pixel coordinates (or red crosshair offset) or switch method."
        }
        if (unresolved) {
            lines += "WARNING: Previous action effect is unknown."
        }
        if (reviewDue) {
            lines += "CHECKPOINT: $callsSinceUpdate device steps since the last notes update."
        }
        return lines.joinToString("\n")
    }

    private fun detectCycle(history: List<String>): String? {
        val n = history.size
        // Check multi-step cycles of period 2..4 (e.g., A->B->A->B or A->B->C->A->B->C).
        for (period in 2..4) {
            if (n < period * 2) continue
            val second = history.subList(n - period, n)
            val first = history.subList(n - period * 2, n - period)
            if (first == second) {
                val distinct = second.toSet()
                if (distinct.size == 1 && isLegitimateScrollStep(distinct.first())) continue
                return second.joinToString(" -> ")
            }
        }
        // Check 1-step exact repeat 3 times in a row, excluding ordinary one-way list browsing.
        if (n >= 3) {
            val last = history[n - 1]
            if (history[n - 2] == last && history[n - 3] == last && !isLegitimateScrollStep(last)) {
                return "$last (x3)"
            }
        }
        return null
    }

    private fun isLegitimateScrollStep(signature: String): Boolean =
        signature.startsWith("scroll(") || signature.startsWith("collect(")

    private fun formatActionSignature(call: ToolCallEventPayload): String {
        val args = runCatching { Json.parseToJsonElement(call.argumentsJson).jsonObject }.getOrNull() ?: return call.name
        return when (call.name) {
            DeviceToolNames.SCREEN_ACT -> {
                val actions = (args["actions"] as? JsonArray).orEmpty()
                actions.take(4).mapNotNull { it as? JsonObject }.joinToString("+") { a ->
                    val op = (a["op"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    when (op) {
                        "click", "tap", "long_press", "visit" ->
                            "$op(${bucketCoord(a["x"])},${bucketCoord(a["y"])})"
                        "type_text" ->
                            "type(${(a["text"] as? JsonPrimitive)?.contentOrNull.orEmpty().take(16)})"
                        "scroll", "collect" ->
                            "$op(${(a["direction"] as? JsonPrimitive)?.contentOrNull.orEmpty()})"
                        "press_key" ->
                            "key(${(a["key"] as? JsonPrimitive)?.contentOrNull.orEmpty()})"
                        "swipe", "drag" ->
                            "$op(${bucketCoord(a["startX"])},${bucketCoord(a["startY"])}->${bucketCoord(a["endX"])},${bucketCoord(a["endY"])})"
                        "wait" -> "wait"
                        else -> op
                    }
                }.ifBlank { "screen_act" }
            }
            DeviceToolNames.ANDROID_ACT -> {
                val op = (args["op"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val target = (args["app_name"] as? JsonPrimitive)?.contentOrNull
                    ?: (args["package_name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                if (target.isNotBlank()) "$op($target)" else "android_act:$op"
            }
            else -> call.name
        }
    }

    private fun bucketCoord(element: JsonElement?): Int {
        val raw = (element as? JsonPrimitive)?.intOrNull
            ?: (element as? JsonPrimitive)?.doubleOrNull?.toInt()
            ?: return -1
        return ((raw + 15) / 30) * 30
    }

    private fun formatLedgerEntry(call: ToolCallEventPayload, result: ToolExecutionResult): String {
        val args = runCatching { Json.parseToJsonElement(call.argumentsJson).jsonObject }.getOrNull()
        val actionSummary = when (call.name) {
            DeviceToolNames.SCREEN_ACT -> {
                val actions = (args?.get("actions") as? JsonArray).orEmpty()
                actions.take(5).mapNotNull { it as? JsonObject }.joinToString(" -> ") { a ->
                    when (val op = (a["op"] as? JsonPrimitive)?.contentOrNull.orEmpty()) {
                        "click", "visit" -> "$op(${a["x"]},${a["y"]})"
                        "type_text" -> {
                            val txt = (a["text"] as? JsonPrimitive)?.contentOrNull.orEmpty().take(24)
                            "type(\"$txt\")"
                        }
                        "press_key" -> "key(${(a["key"] as? JsonPrimitive)?.contentOrNull.orEmpty()})"
                        "scroll", "collect" -> {
                            val dir = (a["direction"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                            val amt = (a["amount"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                            if (amt.isNotBlank()) "$op($dir,$amt)" else "$op($dir)"
                        }
                        "wait" -> "wait(${a["until"] ?: a["ms"] ?: ""})"
                        else -> op
                    }
                }.ifBlank { "screen_act" }
            }
            DeviceToolNames.ANDROID_ACT -> {
                val op = (args?.get("op") as? JsonPrimitive)?.contentOrNull.orEmpty()
                val target = (args?.get("app_name") as? JsonPrimitive)?.contentOrNull
                    ?: (args?.get("package_name") as? JsonPrimitive)?.contentOrNull.orEmpty()
                if (target.isNotBlank()) "$op(\"$target\")" else "android_act:$op"
            }
            else -> call.name
        }
        val outcome = when {
            result.executionStatus != ToolExecutionStatus.SUCCEEDED ->
                "${result.executionStatus.name}(${result.diagnosticCode ?: "ERROR"})"
            result.validation?.progressState != null -> result.validation.progressState
            else -> result.diagnosticCode ?: "OK"
        }
        val page = result.validation?.pageKey?.substringAfterLast('/')?.substringAfterLast('.')?.take(32)
        return if (!page.isNullOrBlank()) "$actionSummary => $outcome [$page]" else "$actionSummary => $outcome"
    }
}
