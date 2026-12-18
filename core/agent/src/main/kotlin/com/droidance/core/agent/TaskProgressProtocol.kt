// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.agent

import com.droidance.core.agent.tools.DeviceToolNames
import com.droidance.core.agent.tools.ToolCatalog
import com.droidance.core.model.llm.models.ToolCall
import com.droidance.core.model.llm.models.ToolDefinition
import com.droidance.core.model.llm.models.ToolParameter
import kotlinx.serialization.json.*

/** Private decision metadata. A note describes the state BEFORE the accompanying action. */
internal object TaskProgressProtocol {
    const val KEY = "task_progress"
    private val carriers = ToolCatalog.screenEvidenceToolNames + DeviceToolNames.ANDROID_ACT
    private val fields = listOf("stage", "completed", "remaining", "next", "avoid")
    private const val FIELD_LIMIT = 180

    fun add(tools: List<ToolDefinition>, description: String): List<ToolDefinition> {
        val parameter = ToolParameter("object", description, required = false,
            properties = fields.associateWith { ToolParameter("string", "", required = false) },
            additionalProperties = false)
        return tools.map { tool ->
            if (tool.name !in carriers) tool else tool.copy(parameters = tool.parameters + (KEY to parameter))
        }
    }

    data class Parsed(val calls: List<ToolCall>, val metadata: Map<String, String>)

    fun extract(calls: List<ToolCall>): Parsed {
        val delta = linkedMapOf<String, JsonElement>()
        val clean = calls.map { call ->
            if (call.name !in carriers || KEY !in call.arguments) return@map call
            val args = runCatching { Json.parseToJsonElement(call.arguments) as? JsonObject }.getOrNull()
                ?: return@map call
            if (KEY !in args) return@map call
            // Drop malformed optional data without altering device argument validation.
            (args[KEY] as? JsonObject)?.forEach { (key, value) ->
                val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                if (key in fields && !text.isNullOrEmpty() && text.length <= FIELD_LIMIT &&
                    text.none(Char::isISOControl)) delta[key] = JsonPrimitive(text)
            }
            call.copy(arguments = JsonObject(args - KEY).toString())
        }
        return Parsed(clean, if (delta.isEmpty()) emptyMap() else mapOf(KEY to JsonObject(delta).toString()))
    }
}
