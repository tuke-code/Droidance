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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * Lightweight persistent Markdown scratchpad (notes.md) for long-horizon tasks.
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

    override suspend fun execute(arguments: String): ToolExecutionResult {
        val obj = runCatching { Json.parseToJsonElement(arguments).jsonObject }.getOrNull()
            ?: return ToolProtocolResult.invalidArgument("arguments", "JSON object required")
        val mode = (obj["mode"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()
            ?.takeIf(String::isNotEmpty) ?: "append"
        if (mode != "append" && mode != "replace") {
            return ToolProtocolResult.invalidArgument("mode", "Use append or replace")
        }
        val rawText = (obj["text"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?: return ToolProtocolResult.missingArgument("text")
        if (rawText.isBlank()) {
            return ToolProtocolResult.invalidArgument("text", "Non-empty note text required")
        }
        return try {
            val owner = scope()
            val limits = policy()
            val existing = workspace.list(owner).firstOrNull { it.path == PATH }
            val append = mode == "append" && existing != null
            val content = if (append && !rawText.startsWith("\n")) "\n$rawText" else rawText
            val callId = currentCoroutineContext()[ToolInvocation]?.callId ?: "notes-${System.nanoTime()}"
            val saved = workspace.write(
                scope = owner,
                path = PATH,
                text = content,
                append = append,
                expectedRef = existing?.contentRef,
                writeId = callId,
                policy = limits,
                activate = true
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

        val definition = ToolDefinition(
            name = NAME,
            description = "Update your persistent Markdown scratchpad (notes.md) with progress, collected items, or controls to avoid. Kept across turns and recovery.",
            parameters = linkedMapOf(
                "text" to ToolParameter("string", "Markdown lines to append or save."),
                "mode" to ToolParameter(
                    type = "string",
                    description = "append (default) adds lines; replace rewrites notes.md.",
                    required = false,
                    enumValues = listOf("append", "replace")
                )
            )
        )
    }
}
