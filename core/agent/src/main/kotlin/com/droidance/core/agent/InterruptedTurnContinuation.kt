// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.agent

import com.droidance.core.agent.device.ExecutionSpace
import com.droidance.core.agent.event.*
import com.droidance.core.agent.tools.NotesTool
import com.droidance.core.agent.workspace.TaskExecutionPlan
import com.droidance.core.agent.workspace.TaskExecutionProgress
import com.droidance.core.agent.workspace.TaskWorkspace
import java.util.UUID
import javax.inject.Inject
import kotlinx.serialization.json.*

/** Rebuilds a restart checkpoint after an explicit user request. Device state is never restored by this read. */
class InterruptedTurnContinuation @Inject constructor(private val events: AgentEventStore) {
    data class Prepared(
        val request: TurnRequest,
        val originalSpace: ExecutionSpace?,
        val checkpoint: JsonObject,
        val publicStages: List<NotesTool.PlanStep>
    )

    /** Call inside the resident submission lane, before starting the derived turn. */
    suspend fun prepare(threadId: String, interruptedTurnId: String): Prepared? {
        if (threadId.isBlank() || interruptedTurnId.isBlank()) return null
        val thread = events.threadReadModel(threadId) ?: return null
        val prior = thread.turns.singleOrNull { it.turnId == interruptedTurnId } ?: return null
        if (thread.metadata.tombstoned || prior.terminalStatus != "interrupted" ||
            prior.state != TurnReadModelState.TERMINAL ||
            prior.terminalDiagnosticCode != AgentRecoveryDiagnosticCode.PROCESS_RECOVERY
        ) return null
        val requestId = requestId(threadId, interruptedTurnId)
        if (events.eventsForTurn("turn:$requestId").isNotEmpty()) return null
        val scope = TurnEventScope(threadId, interruptedTurnId)
        val history = events.eventsForTurn(interruptedTurnId)
            .filter { it.threadId == threadId && it.turnId == interruptedTurnId }
            .sortedBy(AgentEventEnvelope::sequence)
        val initial = history.firstOrNull { it.eventKind == AgentEventKind.USER_MESSAGE }
            ?.let { Json.decodeFromString<UserTextEventPayload>(it.payloadJson) } ?: return null
        val predecessors = thread.turns.asSequence().filter {
            it.terminalStatus == "interrupted" && it.terminalDiagnosticCode == AgentRecoveryDiagnosticCode.PROCESS_RECOVERY
        }.associateBy { "turn:${requestId(threadId, it.turnId)}" }
        val ancestors = generateSequence(interruptedTurnId) { predecessors[it]?.turnId }
            .distinct().drop(1).take(8).toList().asReversed()
        val ancestry = ancestors.flatMap { turnId ->
            events.eventsForTurn(turnId).filter { it.threadId == threadId && it.turnId == turnId }
        }
        val corrections = (ancestry + history).filter { it.eventKind == AgentEventKind.USER_STEER }
            .sortedBy(AgentEventEnvelope::sequence)
            .map { Json.decodeFromString<UserTextEventPayload>(it.payloadJson) }
        val attempt = history.lastOrNull { it.eventKind == AgentEventKind.EXECUTION_ATTEMPT_CREATED }
            ?.let { Json.decodeFromString<ExecutionAttemptCreatedEventPayload>(it.payloadJson) }
        val originalSpace = attempt?.context?.executionSpace
        val steps = SessionEvidenceProjector.steps(history, threadId, interruptedTurnId)
        val plan = TaskExecutionProgress.project(history, scope).plan
        val protectedValues = steps.asSequence()
            .filter { it.call.name == "task_memo" && it.result.isVerifiedSuccess }
            .mapNotNull { TaskExecutionPlan.parse(it.call.argumentsJson).plan }
            .flatMap { it.protected_values.asSequence() }
            .map { it.value }
            .filter(String::isNotBlank).distinct().sortedByDescending(String::length)
            .toList()
        val sources = sourceInventory(steps)
        val retainedPlan = plan?.copy(steps = plan.steps
            .filter { it.status != "superseded" }
            .take(MAX_PLAN_STEPS)
            .map { step ->
                val refs = step.evidence_refs.filter(sources::containsKey).distinct().take(4)
                step.copy(
                    id = redact(step.id, protectedValues).take(120),
                    objective = redact(step.objective, protectedValues).take(160),
                    acceptance = redact(step.acceptance, protectedValues).take(200),
                    status = if (step.status == "complete" && refs.isEmpty()) "pending" else step.status,
                    evidence_refs = refs
                )
            })
        val records = ModelObjectRecords.project(history, threadId, interruptedTurnId)
        val findings = boundedFindings(records, sources, protectedValues)
        val effects = steps.filter { it.call.binding == ToolBinding.DEVICE_BOUND &&
            it.call.effect == ToolEffect.STATE_CHANGING && it.result.executionStatus != ToolExecutionStatus.NOT_EXECUTED }
        val unknownEffects = effects.filter { step ->
            step.result.executionStatus == ToolExecutionStatus.INTERRUPTED ||
                (!step.result.isVerifiedSuccess && step.result.stateChanged != false)
        }
        var correctionBudget = 6_400
        val includedCorrections = corrections.takeLast(8).asReversed().map { update ->
            val text = redact(update.text, protectedValues)
            val included = text.take(correctionBudget)
                .let { if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it }
            correctionBudget -= included.length
            buildJsonObject { put("text", included); put("truncated", included.length < text.length) }
        }.filter { it["text"]?.jsonPrimitive?.content?.isNotEmpty() == true }.asReversed()
        val checkpoint = buildJsonObject {
            put("source_turn_id", interruptedTurnId)
            if (ancestors.isNotEmpty()) put("earlier_interrupted_turn_ids", Json.encodeToJsonElement(ancestors))
            put("source_through_sequence", history.last().sequence)
            originalSpace?.let { put("prior_execution_space", it.name) }
            put("user_corrections_oldest_first", Json.encodeToJsonElement(includedCorrections))
            put("omitted_user_corrections", corrections.size - includedCorrections.size)
            put("prior_user_images", initial.attachments.size + corrections.sumOf { it.attachments.size })
            put("prior_plan_steps", Json.encodeToJsonElement(retainedPlan?.steps.orEmpty()))
            put("model_record_excerpts", JsonArray(findings))
            put("model_record_count", records.objects.size)
            put("prior_workspace_files", JsonArray(TaskWorkspace.current(history, scope).asReversed()
                .filter { it.chars > 0 && !containsAny(it.path, protectedValues) }
                .take(8).map {
                    buildJsonObject { put("path", it.path); put("content_ref", it.contentRef); put("chars", it.chars) }
                }))
            put("settled_device_receipts", JsonArray(effects.filterNot { it in unknownEffects }
                .takeLast(6).map(::effectReference)))
            put("unknown_device_effects", JsonArray(unknownEffects.takeLast(8).map(::effectReference)))
            put("unknown_device_effect_count", unknownEffects.size)
        }
        val request = TurnRequest.create(MessageSource.DIRECT, redact(initial.text, protectedValues),
            conversationId = threadId).copy(requestId = requestId, continuedFromTurnId = interruptedTurnId)
        return Prepared(request, originalSpace, checkpoint, retainedPlan?.publicStages().orEmpty())
    }

    companion object {
        /** One explicit successor per source turn. Subsequent interrupted successors can themselves be continued. */
        fun requestId(threadId: String, interruptedTurnId: String): String =
            UUID.nameUUIDFromBytes("droidance:continue:${threadId.length}:$threadId$interruptedTurnId"
                .toByteArray(Charsets.UTF_8)).toString()

        private const val MAX_PLAN_STEPS = 12

        private fun sourceInventory(steps: List<SessionEvidenceProjector.Step>): Map<String, Boolean> {
            val sources = linkedMapOf<String, Boolean>()
            steps.forEach { step ->
                if (step.call.binding != ToolBinding.DEVICE_BOUND && step.attachments.isEmpty()) return@forEach
                if (!step.result.isVerifiedSuccess && step.attachments.isEmpty()) return@forEach
                val allowsValues = !SessionEvidenceProjector.hasSensitiveArguments(step.call)
                val refs = listOfNotNull(step.event.eventId, step.event.callId, step.result.observationId,
                    step.result.sourceRef, step.result.dataRef) + step.attachments.flatMap {
                    listOfNotNull(it.observationId, it.attachmentId, it.contentRef, it.modelContentRef)
                }
                // Multiple receipts may reference a single source. A sensitive owner always wins.
                refs.forEach { ref -> sources[ref] = sources[ref] != false && allowsValues }
            }
            return sources
        }

        private fun boundedFindings(
            records: ModelObjectRecords.Snapshot,
            sources: Map<String, Boolean>,
            protectedValues: List<String>
        ): List<JsonObject> {
            var charsLeft = 5_000
            return buildList {
                records.objects.entries.toList().asReversed().forEach { (id, record) ->
                    if (id.length > 160 || containsAny(id, protectedValues)) return@forEach
                    val fields = (record["fields"] as? JsonObject).orEmpty().mapNotNull { (name, item) ->
                        val field = item as? JsonObject ?: return@mapNotNull null
                        val source = (field["source_ref"] as? JsonPrimitive)?.content ?: return@mapNotNull null
                        if (sources[source] != true || containsAny(name + field, protectedValues)) return@mapNotNull null
                        name to field
                    }.toMap()
                    if (fields.isEmpty()) return@forEach
                    val excerpt = buildJsonObject {
                        put("record_id", id)
                        put("fields", JsonObject(fields))
                        put("omitted_fields", (record["fields"] as JsonObject).size - fields.size)
                    }
                    val size = excerpt.toString().length
                    if (size <= charsLeft) {
                        add(excerpt)
                        charsLeft -= size + 1
                    }
                }
            }
        }

        private fun effectReference(step: SessionEvidenceProjector.Step): JsonObject = buildJsonObject {
            put("tool", step.call.name)
            put("receipt_ref", step.event.eventId)
            put("execution_status", step.result.executionStatus.name)
            put("evidence_status", step.result.evidenceStatus.name)
            step.result.stateChanged?.let { put("target_state_changed", it) }
            step.result.actionEvidence?.let { put("delivery", it.delivery.name) }
        }

        private fun containsAny(text: String, values: List<String>): Boolean = values.any(text::contains)

        private fun redact(text: String, values: List<String>): String =
            values.fold(text) { current, value -> current.replace(value, "[redacted]") }
    }
}
