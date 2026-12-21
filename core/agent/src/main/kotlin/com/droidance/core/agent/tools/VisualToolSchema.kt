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
    private val screenActionKeepDocs = setOf("op", "coordinate_ref", "clear", "method", "direction", "amount", "key", "region")

    private fun stripDocs(parameter: ToolParameter): ToolParameter = parameter.copy(
        description = "",
        items = parameter.items?.let(::stripDocs),
        properties = parameter.properties?.mapValues { stripDocs(it.value) },
        additionalPropertySchema = parameter.additionalPropertySchema?.let(::stripDocs)
    )

    private fun compactScreenAction(parameter: ToolParameter): ToolParameter {
        val item = parameter.items ?: return parameter
        val itemProps = item.properties?.mapValues { (k, v) ->
            when {
                k == "op" -> v.copy(description = "Screen op.")
                k == "region" -> v.copy(description = "0..1000 bounds.", properties = v.properties?.mapValues { stripDocs(it.value) })
                k == "clear" -> v.copy(description = "true=replace, false=insert.")
                k == "coordinate_ref" -> v.copy(description = "crop_ref for local 0..1000.")
                k == "direction" -> v.copy(description = "down reveals lower.")
                k == "amount" -> v.copy(description = "Scroll size.")
                k == "method" -> v.copy(description = "shortcut or paste_key.")
                k == "key" -> v.copy(description = "KeyEvent name.")
                k in screenActionKeepDocs -> v
                else -> stripDocs(v)
            }
        }
        return parameter.copy(
            description = "Ordered grounded actions (0..1000).",
            items = item.copy(description = "", properties = itemProps)
        )
    }

    private fun compactDoneParam(name: String, parameter: ToolParameter): ToolParameter = when (name) {
        "status" -> parameter.copy(description = "done|failed|need_more_info.")
        "results" -> parameter.copy(
            description = "Public answer entries.",
            items = parameter.items?.copy(
                description = "",
                properties = parameter.items?.properties?.mapValues { (k, v) ->
                    if (k == "text") v.copy(description = "Compact Markdown answer.") else stripDocs(v)
                }
            )
        )
        "unresolved_requirements" -> parameter.copy(
            description = "Unavailable requested items ([] if none).",
            items = parameter.items?.let(::stripDocs)
        )
        else -> stripDocs(parameter)
    }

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
            DeviceToolNames.SCREEN_ACT -> filtered.mapValues { (k, p) ->
                when (k) {
                    "actions" -> compactScreenAction(p)
                    "wait_for_frame_ms" -> p.copy(description = "Extra wait ms (0..5000).")
                    else -> p
                }
            }
            DeviceToolNames.ANDROID_ACT -> filtered.mapValues { (k, p) ->
                if (k in androidActKeepDocs) p else stripDocs(p)
            }
            DeviceToolNames.ANDROID_READ -> filtered.mapValues { (k, p) ->
                if (k in androidReadKeepDocs) p else stripDocs(p)
            }
            "done" -> filtered.mapValues { (k, p) -> compactDoneParam(k, p) }
            NotesTool.NAME -> filtered.mapValues { (k, p) ->
                when (k) {
                    "plan" -> p.copy(
                        description = "1-12 steps (<=1 in_progress).",
                        items = p.items?.copy(description = "", properties = p.items?.properties?.mapValues { stripDocs(it.value) })
                    )
                    "text" -> p.copy(description = "Private Markdown findings.")
                    "mode" -> p.copy(description = "append or replace.")
                    else -> p
                }
            }
            "report_result" -> filtered.mapValues { (k, p) ->
                if (k == "text") p.copy(description = "Partial public Markdown.") else stripDocs(p)
            }
            else -> filtered
        }
        val compactDescription = when (tool.name) {
            DeviceToolNames.SCREEN_ACT -> "Run grounded screen actions in 0..1000 coords; batch independent steps."
            DeviceToolNames.ANDROID_ACT -> "Open app/route/Intent or mutate Provider; verify outcome."
            DeviceToolNames.ANDROID_READ -> "Read device, apps, capabilities, network, system, content, clipboard, screen or crop."
            "done" -> "Finish with status, results, and unresolved_requirements."
            "notes" -> "Update public plan steps and/or private notes.md alongside actions."
            "report_result" -> "Deliver useful partial findings before continuing."
            else -> tool.description
        }
        tool.copy(description = compactDescription, parameters = compactedParams)
    }
}
