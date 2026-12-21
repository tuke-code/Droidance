// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.agent.tools

import com.droidance.core.agent.event.ToolExecutionResult
import com.droidance.core.model.llm.models.ToolDefinition
import com.droidance.core.model.llm.models.ToolParameter
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Progressive-disclosure helper: unlocks deferred tool schemas on demand without sending
 * every rarely-used tool schema on routine or Live rounds.
 */
class LoadToolsTool(
    private val toolHelp: (String) -> ToolDefinition?,
    private val toolGuidance: (String) -> String = { "" }
) : Tool {
    override val name = NAME
    override val tier = ToolTier.CORE
    override val category = ToolCategory.META
    override val definition: ToolDefinition = Companion.definition

    override suspend fun execute(arguments: String): ToolExecutionResult {
        val obj = runCatching { Json.parseToJsonElement(arguments).jsonObject }.getOrNull()
            ?: return ToolProtocolResult.invalidArgument("arguments", "JSON object required")
        val namesArray = obj["names"] as? JsonArray
            ?: return ToolProtocolResult.missingArgument("names")
        val requested = namesArray.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull?.trim() }
            .filter(String::isNotBlank)
            .distinct()
        if (requested.isEmpty()) {
            return ToolProtocolResult.invalidArgument("names", "expected_nonempty_string_array")
        }
        val unlocked = mutableListOf<String>()
        val missing = mutableListOf<String>()
        val guidance = linkedMapOf<String, String>()
        val schemas = linkedMapOf<String, JsonObject>()
        for (toolName in requested) {
            val def = toolHelp(toolName)
            if (def == null) {
                missing += toolName
            } else {
                unlocked += toolName
                schemas[toolName] = Json.encodeToJsonElement(def).jsonObject
                toolGuidance(toolName).takeIf(String::isNotBlank)?.let { guidance[toolName] = it }
            }
        }
        if (unlocked.isEmpty()) {
            return ToolProtocolResult.invalidArgument("names", "unknown_tools", missing.joinToString(","))
        }
        val data = buildJsonObject {
            put("unlocked", JsonArray(unlocked.map(::JsonPrimitive)))
            if (missing.isNotEmpty()) put("missing", JsonArray(missing.map(::JsonPrimitive)))
            put("tools", JsonObject(schemas))
            if (guidance.isNotEmpty()) {
                put("guidance", buildJsonObject { guidance.forEach { (k, v) -> put(k, v) } })
            }
        }
        val summary = buildString {
            append("Unlocked tools for next round: ").append(unlocked.joinToString(", "))
            if (missing.isNotEmpty()) append(". Unknown: ").append(missing.joinToString(", "))
        }
        return ToolProtocolResult.success(summary).copy(data = data)
    }

    companion object {
        const val NAME = "load_tools"

        val definition = ToolDefinition(
            name = NAME,
            description = "Unlock deferred tool schemas for the next round (memory, history, skills, shell, workspace, automation, etc.).",
            parameters = linkedMapOf(
                "names" to ToolParameter(
                    type = "array",
                    description = "Deferred tool names to enable.",
                    required = true,
                    items = ToolParameter("string", ""),
                    minItems = 1
                )
            )
        )
    }
}
