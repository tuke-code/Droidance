// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.agent.tools

import com.droidance.core.model.llm.models.ToolDefinition
import com.droidance.core.model.llm.models.ToolParameter

/**
 * Presentation-only schema compaction for continued visual interaction, modeled after
 * OpenAI/Anthropic computer-use minimal tool surfaces. Executable contracts stay unchanged.
 */
object VisualToolSchema {
    private val turnOpeningMetadata = setOf("task_title", "conversation_title", "task_deadline")
    private val visualNotesReplaced = setOf("screen_evidence", "record_repair_ref")
    private val persistentGoalFields = setOf("checkpoint", "next_check_seconds", "goal_complete", "notify_user")
    private val androidActKeepDocs = setOf("op", "package_name", "app_name", "action_title", "next_reasoning_effort")
    private val androidReadKeepDocs = setOf("op", "source_ref", "left", "top", "right", "bottom", "zoom", "action_title", "next_reasoning_effort")

    private fun stripDocs(parameter: ToolParameter): ToolParameter = parameter.copy(
        description = "",
        items = parameter.items?.let(::stripDocs),
        properties = parameter.properties?.mapValues { stripDocs(it.value) },
        additionalPropertySchema = parameter.additionalPropertySchema?.let(::stripDocs)
    )

    fun compact(
        tools: List<ToolDefinition>,
        takeoverManaged: Boolean,
        hasTaskMemo: Boolean,
        hasEffectKey: Boolean
    ): List<ToolDefinition> = tools.map { tool ->
        val filtered = tool.parameters.filterKeys { key ->
            when {
                key in turnOpeningMetadata -> false
                key in visualNotesReplaced -> false
                key == "effect_key" && !hasEffectKey -> false
                tool.name == "done" && !takeoverManaged && key in persistentGoalFields -> false
                tool.name == "done" && key == "experience_updates" -> false
                tool.name == "done" && !hasTaskMemo && key == "requirement_checks" -> false
                else -> true
            }
        }
        val compactedParams = when (tool.name) {
            DeviceToolNames.ANDROID_ACT -> filtered.mapValues { (k, p) ->
                if (k in androidActKeepDocs) p else stripDocs(p)
            }
            DeviceToolNames.ANDROID_READ -> filtered.mapValues { (k, p) ->
                if (k in androidReadKeepDocs) p else stripDocs(p)
            }
            else -> filtered
        }
        tool.copy(parameters = compactedParams)
    }
}
