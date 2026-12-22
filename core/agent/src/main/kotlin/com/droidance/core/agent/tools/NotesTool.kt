// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.agent.tools

import com.droidance.core.agent.event.ToolExecutionResult
import com.droidance.core.agent.event.TurnEventScope
import com.droidance.core.agent.workspace.TaskWorkspace
import com.droidance.core.agent.workspace.WorkspacePolicy
import com.droidance.core.model.llm.models.ToolDefinition
import com.droidance.core.model.llm.models.ToolParameter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Lightweight persistent Markdown scratchpad and live step plan (notes.md) for long-horizon tasks.
 * Resolves the latest file revision internally so updates never fail with expected_ref conflicts.
 */
class NotesTool(
    private val workspace: TaskWorkspace,
    private val scope: () -> TurnEventScope,
    private val policy: () -> WorkspacePolicy
) : Tool {
    override val name = NAME
    override val tier = ToolTier.CORE
    override val category = ToolCategory.META
    override val definition: ToolDefinition = Companion.definition

    @kotlinx.serialization.Serializable
    data class PlanStep(val step: String, val status: String)

    override suspend fun execute(arguments: String): ToolExecutionResult {
        val obj = runCatching { Json.parseToJsonElement(arguments).jsonObject }.getOrNull()
            ?: return ToolProtocolResult.invalidArgument("arguments", "JSON object required")
        val mode = (obj["mode"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()
            ?.takeIf(String::isNotEmpty) ?: "append"
        if (mode != "append" && mode != "replace") {
            return ToolProtocolResult.invalidArgument("mode", "Use append or replace")
        }
        val planSteps = if ("plan" in obj) {
            parsePlan(obj["plan"])
                ?: return ToolProtocolResult.invalidArgument(
                    "plan",
                    "Use 1-12 single-line steps (max 160 chars), each pending, in_progress (at most one), done or failed"
                )
        } else null
        val rawText = if ("text" in obj) {
            (obj["text"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                ?: return ToolProtocolResult.invalidArgument("text", "String required")
        } else null
        if (planSteps == null && rawText.isNullOrBlank()) {
            return ToolProtocolResult.missingArgument("text")
        }
        return try {
            val owner = scope()
            val limits = policy()
            val existing = workspace.list(owner).firstOrNull { it.path == PATH }
            val callId = currentCoroutineContext()[ToolInvocation]?.callId ?: "notes-${System.nanoTime()}"
            val (oldPlan, body) = existing?.let { splitPlanAndBody(workspace.readVersion(it)) } ?: (null to "")
            val plan = planSteps?.let(::renderPlanBlock) ?: oldPlan
            // A plan-only update never discards findings, even when sent with mode=replace.
            val notes = when {
                rawText.isNullOrBlank() -> body
                mode == "replace" || body.isEmpty() -> rawText
                else -> body + "\n" + rawText.trimStart('\n')
            }
            val content = listOfNotNull(plan, notes.takeIf(String::isNotBlank)).joinToString("\n\n")
            val saved = workspace.write(
                scope = owner,
                path = PATH,
                text = content,
                append = false,
                expectedRef = existing?.contentRef,
                writeId = callId,
                policy = limits,
                activate = workspace.activeFile(owner) == null
            )
            val summary = if (planSteps != null) {
                val doneCount = planSteps.count { it.status == "done" }
                "Plan updated ($doneCount/${planSteps.size} done, ${saved.chars} chars)."
            } else {
                "Notes updated (${saved.chars} chars)."
            }
            val structuredData = planSteps?.let { steps ->
                buildJsonObject {
                    put("plan", JsonArray(steps.map { step ->
                        buildJsonObject {
                            put("step", step.step)
                            put("status", step.status)
                        }
                    }))
                }
            }
            ToolProtocolResult.success(summary).copy(data = structuredData)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            ToolProtocolResult.failed("NOTES_WRITE_FAILED", retryable = true, error)
        }
    }

    companion object {
        const val NAME = "notes"
        const val PATH = "notes.md"
        private const val PLAN_HEADER = "## Plan"
        private const val MAX_PLAN_STEPS = 12
        val VALID_PLAN_STATUSES = listOf("pending", "in_progress", "done", "failed")

        fun parsePlan(element: kotlinx.serialization.json.JsonElement?): List<PlanStep>? {
            val array = element as? JsonArray ?: return null
            if (array.isEmpty() || array.size > MAX_PLAN_STEPS) return null
            val parsed = mutableListOf<PlanStep>()
            for (item in array) {
                val obj = item as? JsonObject ?: return null
                val step = (obj["step"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                    ?.trim()?.takeIf { it.length in 1..160 && it.none(Char::isISOControl) } ?: return null
                val status = (obj["status"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                    ?.trim()?.lowercase()?.takeIf { it in VALID_PLAN_STATUSES } ?: return null
                if (status == "in_progress" && parsed.any { it.status == status }) return null
                parsed += PlanStep(step, status)
            }
            return parsed
        }

        internal fun renderPlanBlock(steps: List<PlanStep>): String = buildString {
            appendLine(PLAN_HEADER)
            steps.forEach { item ->
                val marker = when (item.status) {
                    "done" -> "[x]"
                    "in_progress" -> "[>]"
                    "failed" -> "[!]"
                    else -> "[ ]"
                }
                append("- ").append(marker).append(' ').appendLine(item.step)
            }
        }.trimEnd()

        internal fun splitPlanAndBody(content: String): Pair<String?, String> {
            val normalized = content.replace("\r\n", "\n")
            if (!normalized.startsWith("$PLAN_HEADER\n")) return null to content
            val lines = normalized.lines()
            var index = 1
            while (index < lines.size && lines[index].startsWith("- [")) {
                index++
            }
            if (index == 1) return null to content
            val planBlock = lines.subList(0, index).joinToString("\n")
            val body = lines.drop(index).dropWhile { it.isBlank() }.joinToString("\n")
            return planBlock to body
        }

        val definition = ToolDefinition(
            name = NAME,
            description = "Update your live task plan and persistent Markdown scratchpad (notes.md). Supply plan to show/update step progress to the user, and/or text to record findings or controls to avoid. Call alongside screen_act or android_act in the same response.",
            parameters = linkedMapOf(
                "plan" to ToolParameter(
                    type = "array",
                    description = "Public stages in the user's language. Send the full list (1-12 steps, at most one in_progress).",
                    required = false,
                    items = ToolParameter(
                        type = "object",
                        description = "One plan step.",
                        properties = linkedMapOf(
                            "step" to ToolParameter("string", "Single-line public step title, up to 160 characters."),
                            "status" to ToolParameter(
                                type = "string",
                                description = "Current step status.",
                                enumValues = VALID_PLAN_STATUSES
                            )
                        ),
                        additionalProperties = false
                    ),
                    minItems = 1
                ),
                "text" to ToolParameter("string", "Optional Markdown notes or collected findings to append or save.", required = false),
                "mode" to ToolParameter(
                    type = "string",
                    description = "append (default) adds text lines; replace rewrites the notes body.",
                    required = false,
                    enumValues = listOf("append", "replace")
                )
            )
        )
    }
}
