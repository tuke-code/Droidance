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
    private val androidActCoreParams = setOf(
        "op", "app_name", "package_name", "uri", "route_action", "route_params", "route_keyword",
        "launch_mode", "visible", "action_title", "next_reasoning_effort"
    )
    private val androidReadCoreParams = setOf(
        "op", "package_name", "query", "offset", "service",
        "source_ref", "left", "top", "right", "bottom", "zoom", "action_title", "next_reasoning_effort"
    )

    private fun stripDocs(parameter: ToolParameter): ToolParameter = parameter.copy(
        description = "",
        requiredWhen = emptyMap(),
        allowedWhen = emptyMap(),
        items = parameter.items?.let(::stripDocs),
        properties = parameter.properties?.mapValues { stripDocs(it.value) },
        additionalPropertySchema = parameter.additionalPropertySchema?.let(::stripDocs)
    )

    private fun compactScreenAction(parameter: ToolParameter): ToolParameter {
        val item = parameter.items ?: return parameter
        val itemProps = item.properties?.mapValues { (k, v) ->
            when (k) {
                "op" -> v.copy(description = "", requiredWhen = emptyMap(), allowedWhen = emptyMap())
                "region" -> stripDocs(v).copy(description = "0..1000")
                "clear" -> stripDocs(v).copy(description = "replace?")
                "coordinate_ref" -> stripDocs(v).copy(description = "crop_ref")
                else -> stripDocs(v)
            }
        }
        return parameter.copy(
            description = "0..1000 ops: click(x,y[,coordinate_ref]); type_text(text,clear[,x,y,method]); press_key(key); scroll(direction[,amount,speed,region]); swipe/drag(startX,startY,endX,endY[,duration,repeat,region]); path(points[,duration]); wait(ms[,until]); until=change must be a standalone wait. screenshot(); visit(x,y); collect(direction[,amount,region,pages]).",
            items = item.copy(description = "", requiredWhen = emptyMap(), allowedWhen = emptyMap(), properties = itemProps)
        )
    }

    private fun compactDoneParam(name: String, parameter: ToolParameter): ToolParameter = when (name) {
        "status" -> stripDocs(parameter).copy(description = "done|failed|need_more_info")
        "results" -> parameter.copy(
            description = "Answers.",
            requiredWhen = emptyMap(),
            allowedWhen = emptyMap(),
            items = parameter.items?.copy(
                description = "",
                requiredWhen = emptyMap(),
                allowedWhen = emptyMap(),
                properties = parameter.items?.properties?.mapValues { (k, v) ->
                    if (k == "text") stripDocs(v).copy(description = "Markdown") else stripDocs(v)
                }
            )
        )
        "unresolved_requirements" -> stripDocs(parameter).copy(description = "Gaps ([]=none)")
        else -> stripDocs(parameter)
    }

    fun compact(
        tools: List<ToolDefinition>,
        takeoverManaged: Boolean,
        hasTaskMemo: Boolean,
        hasEffectKey: Boolean,
        slimOptionalOps: Boolean = false
    ): List<ToolDefinition> = tools.map { tool ->
        val filtered = tool.parameters.filterKeys { key ->
            when {
                key in turnOpeningMetadata -> false
                key in visualNotesReplaced -> false
                key == "effect_key" && !hasEffectKey -> false
                tool.name == "done" && !takeoverManaged && key in persistentGoalFields -> false
                tool.name == "done" && key == "experience_updates" -> false
                tool.name == "done" && !hasTaskMemo && key == "requirement_checks" -> false
                slimOptionalOps && tool.name == DeviceToolNames.ANDROID_ACT && key !in androidActCoreParams -> false
                slimOptionalOps && tool.name == DeviceToolNames.ANDROID_READ && key !in androidReadCoreParams -> false
                else -> true
            }
        }
        val compactedParams = when (tool.name) {
            DeviceToolNames.SCREEN_ACT -> filtered.mapValues { (k, p) ->
                when (k) {
                    "actions" -> compactScreenAction(p)
                    "wait_for_frame_ms" -> stripDocs(p).copy(description = "Extra ms")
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
                    "plan" -> stripDocs(p).copy(
                        description = "1-12 stages (max one in_progress). Send on stage changes.",
                        items = p.items?.copy(description = "", properties = p.items?.properties?.mapValues { stripDocs(it.value) })
                    )
                    "text" -> stripDocs(p).copy(description = "Findings.")
                    "mode" -> stripDocs(p).copy(description = "append|replace")
                    else -> p
                }
            }
            "ask_human" -> filtered.mapValues { (k, p) ->
                when (k) {
                    "reason" -> stripDocs(p).copy(description = "Why user input is needed.")
                    "instruction" -> stripDocs(p).copy(description = "Action/question for user.")
                    "boundary_type" -> stripDocs(p).copy(description = "Boundary kind.")
                    else -> stripDocs(p)
                }
            }
            "report_result" -> filtered.mapValues { (k, p) ->
                if (k == "text") stripDocs(p).copy(description = "Partial Markdown.") else stripDocs(p)
            }
            else -> filtered
        }
        val extraHint = if (slimOptionalOps) " (more params: load_tools)" else ""
        val compactDescription = when (tool.name) {
            DeviceToolNames.SCREEN_ACT -> "Run grounded 0..1000 screen actions; batch independent steps."
            DeviceToolNames.ANDROID_ACT -> "Open app/route/URI or hide keyboard.$extraHint"
            DeviceToolNames.ANDROID_READ -> "Read device, apps, capabilities, network, system, clipboard, screen or crop.$extraHint"
            "done" -> "Finish with status, results, unresolved_requirements."
            "notes" -> "Update public plan and/or private notes.md alongside actions."
            "report_result" -> "Deliver partial findings before continuing."
            "ask_human" -> "Pause for user login/CAPTCHA/payment/consent/judgment."
            else -> tool.description
        }
        tool.copy(description = compactDescription, parameters = compactedParams)
    }
}
