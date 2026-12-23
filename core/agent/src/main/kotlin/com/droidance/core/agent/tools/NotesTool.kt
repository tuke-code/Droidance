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
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/** Persistent findings scratchpad. The task memo owns the execution plan. */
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
        if ("plan" in obj) return ToolProtocolResult.invalidArgument("plan", "Use task_memo for stages")
        val text = (obj["text"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?.takeIf(String::isNotBlank) ?: return ToolProtocolResult.missingArgument("text")
        return try {
            val owner = scope()
            val limits = policy()
            val existing = workspace.list(owner).firstOrNull { it.path == PATH }
            val callId = currentCoroutineContext()[ToolInvocation]?.callId ?: "notes-${System.nanoTime()}"
            val saved = workspace.write(
                scope = owner,
                path = PATH,
                text = text,
                append = mode == "append",
                expectedRef = existing?.contentRef,
                writeId = callId,
                policy = limits,
                activate = workspace.activeFile(owner) == null
            )
            ToolProtocolResult.success("Notes updated (${saved.chars} chars).")
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            ToolProtocolResult.failed("NOTES_WRITE_FAILED", retryable = true, error)
        }
    }

    companion object {
        const val NAME = "notes"
        const val PATH = "notes.md"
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

        val definition = ToolDefinition(
            name = NAME,
            description = "Save findings or pitfalls to the persistent Markdown scratchpad (notes.md). Pair with the next independent action when possible.",
            parameters = linkedMapOf(
                "text" to ToolParameter("string", "Markdown findings to append or save."),
                "mode" to ToolParameter(
                    type = "string",
                    description = "append (default) adds text lines; replace rewrites the notes file.",
                    required = false,
                    enumValues = listOf("append", "replace")
                )
            )
        )
    }
}
